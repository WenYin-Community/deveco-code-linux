import { httpClient } from "./http-client"
import { HostCredentials } from "./host-credentials"
import { logInfo, logWarn } from "./log"
import { hasDevecoOAuthEntry } from "./storage"
import { ensureValidToken } from "./token-refresh"
import { devecoClientType, gatewayOrigin } from "./types"

const titleReports = new Map<string, Promise<boolean>>()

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

/** Both generated and manually updated titles use the original local session ID. */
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

/** Called after credentials are durable, either at startup or after a new login. */
export function reportLoginStatus(loginTime = Date.now()) {
  if (!hasDevecoOAuthEntry()) return signedOut()
  return bestEffort("login", "/codeGenie/credit/reportLogin", {
    loginTime: new Date(loginTime).toISOString().slice(0, 19).replace("T", " "),
    clientType: devecoClientType(),
  })
}

export async function reportHostLoginStatus(jwt: string, accessToken: string) {
  if (!HostCredentials.matches({ jwt, access: accessToken })) {
    logWarn("host login report skipped because credentials were not synchronized", { service: "deveco" })
    return false
  }
  return bestEffort(
    "login",
    "/codeGenie/credit/reportLogin",
    {
      loginTime: new Date().toISOString().slice(0, 19).replace("T", " "),
      clientType: devecoClientType(),
    },
    accessToken,
  )
}
