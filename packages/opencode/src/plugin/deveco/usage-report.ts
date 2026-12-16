import { httpClient } from "./http-client"
import { logInfo, logWarn } from "./log"
import { hasDevecoOAuthEntry } from "./storage"
import { tokenStorage } from "./token-storage"
import { ensureValidToken } from "./token-refresh"
import { devecoClientType, gatewayOrigin } from "./types"

const titleReports = new Map<string, Promise<boolean>>()

/**
 * Several independent triggers can observe the same login: startup reporting,
 * the TUI / engine OAuth explicit report, the auth.json watcher and the lazy
 * JWT comparison. They share one outcome, so the reporter itself collapses
 * them by JWT. A fresh JWT (new login or account switch) always reports.
 */
const reportedJwts = new Map<string, number>()
let reportSameJwtIntervalMs = 60_000

/** Test-only: forget reported JWTs so unit tests can isolate the dedup window. */
export function __resetLoginReports() {
  reportedJwts.clear()
  reportSameJwtIntervalMs = 60_000
}

/** Test-only: shorten the dedup window so a unit test can observe its expiry. */
export function __setLoginReportIntervalMs(ms: number) {
  reportSameJwtIntervalMs = ms
}

// A signed-out user has no OAuth entry at all. Returning early keeps the
// best-effort reporters from reading/decrypting credentials, building Promise
// queues and logging a failure for a request that could never be sent. An
// expired-but-refreshable access token still counts as signed in, so this must
// never become an expiry check.
const signedOut = () => Promise.resolve(false)

/**
 * "sent" means the cloud accepted the report, "disabled" means the entitlement
 * switch is off (code 409) and the report was correctly dropped. Both are
 * non-failures; only "failed" deserves a warning.
 */
type ReportOutcome = "sent" | "disabled" | "failed"

async function report(path: string, params: Record<string, string | number>, accessToken?: string) {
  const token = accessToken ?? (await ensureValidToken())
  if (!token) return "failed" as const
  const response = await httpClient.postJson(`${gatewayOrigin}${path}`, {
    timeout: 8_000,
    headers: {
      Authorization: `Bearer ${token}`,
      "Content-Type": "application/json;charset=UTF-8",
    },
    params,
  })
  if (response.statusCode < 200 || response.statusCode >= 300) return "failed" as const
  const body = httpClient.parseJson(response) as { code?: number; message?: string }
  // CreditDisabled: a business switch, not an error. Never warn about it and
  // never let it look like a transport failure that deserves a retry.
  if (body.code === 409) return "disabled" as const
  return body.code === 200 && body.message === "success" ? ("sent" as const) : ("failed" as const)
}

async function bestEffort(
  kind: "title" | "login",
  path: string,
  params: Record<string, string | number>,
  accessToken?: string,
) {
  const outcome = await report(path, params, accessToken).catch(() => "failed" as const)
  if (outcome === "disabled") logInfo(`${kind} report skipped: credit feature is disabled`, { service: "deveco" })
  if (outcome === "failed") logWarn(`${kind} report failed`, { service: "deveco" })
  return outcome !== "failed"
}

/**
 * A memory-extraction / skill-review / dream fork copies the parent's whole
 * transcript, so `Session.lastUsedProvider()` still reports `deveco` and the
 * PATCH that names the child would otherwise be reported as if the user had
 * renamed a credit session. The memory plugin registers the child in
 * forkManager before it patches the title, so the registry is authoritative
 * for the same engine process. Resolved lazily: usage-report must not pull the
 * memory plugin (and its logger/state) into every caller's module graph.
 */
async function isMemoryFork(sessionID: string): Promise<boolean> {
  const { isForkedSession } = await import("@/plugin/memory/util/forkManager")
  return isForkedSession(sessionID)
}

/** Generated and manually updated titles use the original local session ID; deletion clears it with an empty title. */
export function reportSessionTitle(sessionID: string, title: string) {
  if (!hasDevecoOAuthEntry()) return signedOut()
  // Forked background agents are internal bookkeeping, never user sessions.
  const previous = titleReports.get(sessionID) ?? Promise.resolve(true)
  const next = previous.then(async () => {
    if (await isMemoryFork(sessionID)) {
      logInfo("title report skipped: memory fork session", { service: "deveco" })
      return true
    }
    return bestEffort("title", "/codeGenie/credit/session/title", {
      title,
      sessionId: sessionID,
      clientType: devecoClientType(),
    })
  })
  titleReports.set(sessionID, next)
  return next.finally(() => {
    if (titleReports.get(sessionID) === next) titleReports.delete(sessionID)
  })
}

/**
 * Called after credentials are durable, either at startup or after a new login.
 * A failed request releases its JWT so a later trigger can retry; a sent or
 * disabled report keeps the JWT for the dedup window.
 *
 * Callers that already hold the on-disk access token (the auth watcher) pass
 * it in so the report never refreshes: observing a credential write must stay
 * an observation and never mutate tokens behind the caller's back.
 */
export async function reportLoginStatus(loginTime = Date.now(), accessToken?: string) {
  if (!hasDevecoOAuthEntry()) return signedOut()
  const jwt = (await tokenStorage.loadToken()) ?? undefined
  if (jwt) {
    const last = reportedJwts.get(jwt)
    if (last !== undefined && Date.now() - last < reportSameJwtIntervalMs) return true
    reportedJwts.set(jwt, Date.now())
  }
  const sent = await bestEffort(
    "login",
    "/codeGenie/credit/reportLogin",
    {
      loginTime: new Date(loginTime).toISOString().slice(0, 19).replace("T", " "),
      clientType: devecoClientType(),
    },
    accessToken,
  )
  if (!sent && jwt) reportedJwts.delete(jwt)
  return sent
}

