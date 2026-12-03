import fs from "fs"
import path from "path"
import { LocalCrypto } from "@/security/local-crypto"
import { logInfo, logWarn } from "./log"
import { devecoAuth } from "./auth"
import { authFilePath, loadDevecoAuthEntry, saveAuthToDisk } from "./storage"
import { ACCESS_TOKEN_EXPIRES_MS } from "./types"
import { tokenStorage } from "./token-storage"

/** Module-level dedup: concurrent callers share a single in-flight refresh. */
let refreshAccess: string | undefined
let refreshPromise: Promise<string | null> | null = null
/** Timestamp of last refresh failure; cooldown prevents rapid retries when refresh token is invalid. */
let lastRefreshFailedAt = 0
const REFRESH_COOLDOWN_MS = 30_000

/**
 * JWT observed by the previous authentication. The IDE host rewrites auth.json
 * and token.enc on a fresh login without notifying this long-lived engine
 * process, so a changed JWT is the only signal that the account signed in
 * again. Access-token rotation alone never lands here: a refresh keeps the JWT.
 */
let observedJwt: string | undefined

/** Serializes login observation so concurrent callers cannot both see the old JWT. */
let observing: Promise<void> | undefined

/**
 * Reports a login once when the JWT differs from the previous observation.
 * Never throws: a failed report must not turn a working credential into a
 * null token, and the caller runs inside ensureValidToken's try/catch.
 *
 * Concurrent callers share one observation: without this, two calls that both
 * read the old `observedJwt` before either writes it would each report the same
 * login.
 */
function reportObservedLogin(): Promise<void> {
  if (observing) return observing
  observing = observe().finally(() => {
    observing = undefined
  })
  return observing
}

/**
 * Coalesces the 2-4 events one atomic credential write emits (tmp create,
 * tmp write, rename). Without a delay the same write would be read mid-flight
 * and could observe a half-written file.
 */
const WATCH_DEBOUNCE_MS = 300

let authWatcher: fs.FSWatcher | undefined
let authWatchDebounce: NodeJS.Timeout | undefined

/** The atomic credential write emits 2-4 events (tmp create, tmp write, rename). */
function isAuthWriteEvent(filename: fs.PathLike | null): boolean {
  return filename === "auth.json" || filename === "auth.json.tmp"
}

/** Debounced callback: wake the JWT comparison after the credential write settles. */
function scheduleAuthCheck(): void {
  clearTimeout(authWatchDebounce)
  authWatchDebounce = setTimeout(() => {
    // watcher 只负责观察 JWT 变化；ensureValidToken() 还会在 access token 过期时刷新，
    // 会让一次单纯的登录观察意外访问鉴权服务。刷新交给真正使用 token 的业务路径。
    void reportObservedLogin()
  }, WATCH_DEBOUNCE_MS)
  authWatchDebounce.unref?.()
}

function logWatcherUnavailable(message: string, error: unknown): void {
  logWarn(message, {
    service: "deveco",
    error: error instanceof Error ? error.message : String(error),
  })
}

/**
 * Watches the credential directory so a host login is reported while the
 * engine is otherwise idle. The watcher only wakes the existing JWT
 * comparison; it never decides on its own what counts as a login.
 *
 * The directory is watched rather than the file: writeAuthToDisk() replaces
 * auth.json by rename, and a watch bound to the old inode goes silent on
 * macOS and Linux.
 */
export function startAuthWatcher(): void {
  // Unit tests set this flag so credential writes from fixtures cannot trigger
  // ensureValidToken() behind a test's back. Dedicated watcher tests clear it.
  if (process.env.OPENCODE_EXPERIMENTAL_DISABLE_FILEWATCHER === "true") return
  if (authWatcher) return
  const file = authFilePath()
  try {
    fs.mkdirSync(path.dirname(file), { recursive: true })
    authWatcher = fs.watch(path.dirname(file), (_eventType, filename) => {
      if (isAuthWriteEvent(filename)) scheduleAuthCheck()
    })
    authWatcher.on("error", (error) => {
      logWatcherUnavailable("auth watcher failed; login reporting falls back to the next authentication", error)
      stopAuthWatcher()
    })
  } catch (error) {
    logWatcherUnavailable("auth watcher unavailable; login reporting falls back to the next authentication", error)
    authWatcher = undefined
  }
}

export function stopAuthWatcher(): void {
  clearTimeout(authWatchDebounce)
  authWatchDebounce = undefined
  authWatcher?.close()
  authWatcher = undefined
}

async function observe() {
  try {
    const jwt = (await tokenStorage.loadToken()) ?? undefined
    if (jwt && observedJwt !== undefined && observedJwt !== jwt) {
      const { reportLoginStatus } = await import("./usage-report")
      void reportLoginStatus(Date.now())
    }
    observedJwt = jwt
  } catch (error) {
    logWarn("login observation failed", {
      service: "deveco",
      error: error instanceof Error ? error.message : String(error),
    })
  }
}

// Owns the in-flight refresh so concurrent callers share it. Failure marks the
// cooldown only while this access token is still the one being refreshed.
function startRefresh(access: string): Promise<string | null> {
  return doRefreshToken(access)
    .catch((error) => {
      if (refreshAccess === access) lastRefreshFailedAt = Date.now()
      logWarn("Token refresh or persistence failed", { service: "deveco", error: error instanceof Error ? error.message : String(error) })
      return null
    })
    .finally(() => {
      if (refreshAccess === access) refreshPromise = null
    })
}

async function doRefreshToken(expectedAccess: string): Promise<string | null> {
  logInfo("ensureValidToken: token expired, refreshing", { service: "deveco" })
  const jwt = await tokenStorage.loadToken()
  const newTokens = await devecoAuth.refreshToken()
  if (!newTokens?.accessToken) {
    if (refreshAccess === expectedAccess) lastRefreshFailedAt = Date.now()
    logWarn("ensureValidToken: token refresh failed", { service: "deveco" })
    return null
  }
  lastRefreshFailedAt = 0

  try {
    await saveAuthToDisk("deveco", {
      type: "oauth",
      access: newTokens.accessToken,
      refresh: newTokens.refreshToken,
      expires: Date.now() + ACCESS_TOKEN_EXPIRES_MS,
      isRealName: newTokens.isRealName,
    }, expectedAccess)
  } catch (error) {
    const stored = loadDevecoAuthEntry()
    if (jwt && (await tokenStorage.loadToken()) === jwt && concurrentRefreshWon(stored, expectedAccess)) {
      logInfo("ensureValidToken: reused token written by a concurrent refresh", { service: "deveco" })
      return stored.access
    }
    throw error
  }

  logInfo("ensureValidToken: token refreshed successfully", { service: "deveco" })

  if (!newTokens.isRealName) {
    logWarn("ensureValidToken: real-name verification not completed", { service: "deveco" })
  }

  return newTokens.accessToken
}

/** Another caller already persisted a different, unexpired access token for this account. */
function concurrentRefreshWon(
  stored: Record<string, unknown> | undefined,
  expectedAccess: string,
): stored is Record<string, unknown> & { access: string } {
  return (
    stored?.type === "oauth" &&
    typeof stored.access === "string" &&
    stored.access !== expectedAccess &&
    typeof stored.expires === "number" &&
    stored.expires > Date.now()
  )
}

type StoredAuth = Record<string, unknown> & { access: string }

/** Read the on-disk deveco OAuth entry; undefined when there is no usable login. */
function loadOAuthEntry(): StoredAuth | undefined {
  if (!fs.existsSync(authFilePath())) return undefined
  const raw = JSON.parse(fs.readFileSync(authFilePath(), "utf-8")) as Record<string, unknown>
  const data = LocalCrypto.decryptAuthData(raw) as Record<string, unknown>
  const deveco = data.deveco as Record<string, unknown> | undefined
  if (!deveco || deveco.type !== "oauth" || typeof deveco.access !== "string") return undefined
  return deveco as StoredAuth
}

/**
 * Ensure the deveco access token is valid. If expired, refresh it and persist to disk.
 * Returns a valid access token string, or null if no auth is available or refresh fails.
 *
 * Concurrent callers share a single in-flight refresh (no duplicate API calls).
 * After a refresh failure, subsequent calls are short-circuited for REFRESH_COOLDOWN_MS.
 */
export async function ensureValidToken(options?: { expectedAccess: string }): Promise<string | null> {
  try {
    const deveco = loadOAuthEntry()
    if (!deveco) return null
    await reportObservedLogin()

    if (refreshAccess !== deveco.access) {
      refreshAccess = deveco.access
      refreshPromise = null
      lastRefreshFailedAt = 0
    }
    const expires = typeof deveco.expires === "number" ? deveco.expires : 0
    if (options === undefined && expires && Date.now() < expires) {
      return deveco.access
    }

    if (lastRefreshFailedAt && Date.now() - lastRefreshFailedAt < REFRESH_COOLDOWN_MS) {
      logWarn("ensureValidToken: refresh skipped, in cooldown after recent failure", { service: "deveco" })
      return null
    }

    if (!refreshPromise) {
      refreshPromise = startRefresh(deveco.access)
    }
    return refreshPromise
  } catch (err) {
    logWarn("ensureValidToken: unexpected error", { service: "deveco", error: err instanceof Error ? err.message : String(err) })
    return null
  }
}

/** Test-only: reset module-level refresh state so unit tests can isolate cooldown behavior. */
export function __resetTokenRefreshState() {
  refreshAccess = undefined
  refreshPromise = null
  lastRefreshFailedAt = 0
  observedJwt = undefined
}
