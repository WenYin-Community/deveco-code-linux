import { ACCESS_TOKEN_EXPIRES_MS } from "./types"
import { loginService } from "./login-service"
import { loadDevecoAuthEntry, withAuthWriteLock, writeAuthToDisk } from "./storage"
import { tokenStorage } from "./token-storage"

export namespace HostCredentials {
  export type Input = { access: string; jwt: string }
  type StoredInput = Input & { isRealName: boolean }
  export function configured(input: Record<string, unknown>) {
    return input.refresh === "host-managed"
  }

  export function matches(input: Input) {
    const stored = current()
    return sameCredentials(stored, input)
  }

  function current(input = loadDevecoAuthEntry()): (Input & { expires: number }) | undefined {
    return configured(input ?? {}) && typeof input?.access === "string" && typeof input.jwt === "string"
      ? { access: input.access, jwt: input.jwt, expires: typeof input.expires === "number" ? input.expires : 0 }
      : undefined
  }

  type Stored = NonNullable<ReturnType<typeof current>>

  /** Same JWT and access token, still within its validity window. */
  function sameCredentials(stored: Stored | undefined, input: Input) {
    return stored?.jwt === input.jwt && stored.access === input.access && stored.expires > Date.now()
  }

  /** Same JWT but a different, unexpired access token: the shared engine already replaced the host's value. */
  function freshShare(stored: Stored | undefined, input: Input) {
    return stored?.jwt === input.jwt && stored.access !== input.access && stored.expires > Date.now()
  }

  let pending: { access: string; jwt: string; value: Promise<string | undefined> } | undefined
  let syncing: Promise<boolean> | undefined
  let attempts = new Map<string, number>()

  export async function synchronize(input: Input) {
    const stored = current()
    if (sameCredentials(stored, input)) return true
    if (syncing && await syncing) {
      const latest = current()
      if (sameCredentials(latest, input)) return true
    }
    const value = synchronizeLocked(input)
    syncing = value
    const result = await value.finally(() => {
      if (syncing === value) syncing = undefined
    })
    if (!result) return false
    attempts.delete(input.jwt)
    return true
  }

  async function synchronizeLocked(input: Input) {
    // Before any cloud validation, a fresh shared-engine value wins over an old host snapshot.
    const stored = current()
    if (freshShare(stored, input)) return true
    const result = await loginService.checkJwtToken(input.jwt).catch(() => undefined)
    if (!result?.status || result.userInfo?.accessToken !== input.access) return false
    return persist({ ...input, isRealName: String(result.userInfo.realName) === "true" })
  }

  async function persist(input: StoredInput, expected?: Input) {
    return withAuthWriteLock(() => persistLocked(input, expected))
  }

  async function persistLocked(input: StoredInput, expected?: Input) {
    const stored = current()
    if (expected && (stored?.jwt !== expected.jwt || stored.access !== expected.access)) return false
    // A restarted or newly opened project may still see the host's old AT.
    // Keep the newer shared-engine value and let the Plugin refresh/write-back path reconcile the host.
    if (!expected && freshShare(stored, input)) return true
    const previousJwt = await tokenStorage.loadToken()
    try {
      if (previousJwt !== input.jwt) await tokenStorage.saveToken(input.jwt)
      await writeAuthToDisk("deveco", {
        type: "oauth",
        access: input.access,
        refresh: "host-managed",
        jwt: input.jwt,
        isRealName: input.isRealName,
        expires: Date.now() + ACCESS_TOKEN_EXPIRES_MS,
      }, expected?.access)
      attempts.delete(input.jwt)
      return true
    } catch {
      await restoreToken(previousJwt, input.jwt)
      return false
    }
  }

  async function restoreToken(previousJwt: string | null | undefined, rejected: string) {
    if (previousJwt === rejected) return
    await (previousJwt ? tokenStorage.saveToken(previousJwt) : tokenStorage.clearToken()).catch(() => undefined)
  }

  export async function valid(request?: { jwt: string; expectedAccess: string }) {
    const stored = current()
    if (!stored) return undefined
    if (request && request.jwt !== stored.jwt) return undefined
    const unexpired = stored.expires > Date.now()
    if (unexpired && (!request || request.expectedAccess !== stored.access)) return stored.access
    const failedAt = attempts.get(stored.jwt)
    if (failedAt !== undefined && Date.now() - failedAt < 30_000) return undefined
    const inflight = pending?.access === stored.access && pending.jwt === stored.jwt ? pending : undefined
    if (inflight) return inflight.value
    // Only await when a synchronize() is actually running: an unconditional
    // await would yield before `pending` is published below and let a concurrent
    // caller start a second validation.
    if (syncing) {
      const shared = await settledShare(stored, request !== undefined)
      if (shared) return shared
    }
    const value = refresh(stored, request !== undefined).finally(() => {
      if (pending?.value === value) pending = undefined
    })
    pending = { ...stored, value }
    return value
  }

  /** Wait for an in-progress synchronize() and reuse its result when it landed on the same credentials. */
  async function settledShare(stored: Stored, explicit: boolean): Promise<string | undefined> {
    const synchronized = await syncing
    const latest = current()
    if (!synchronized || latest?.jwt !== stored.jwt || latest.access !== stored.access) return undefined
    return !explicit && latest.expires > Date.now() ? latest.access : undefined
  }

  async function refresh(stored: NonNullable<ReturnType<typeof current>>, explicit: boolean) {
    const refreshed = await loginService.checkJwtToken(stored.jwt, true).then(
      (result) => result.status && result.userInfo?.accessToken
        ? { access: result.userInfo.accessToken, isRealName: String(result.userInfo.realName) === "true" }
        : undefined,
      () => undefined,
    )
    if (!refreshed) {
      attempts.set(stored.jwt, Date.now())
      return undefined
    }
    if (await persist({ jwt: stored.jwt, ...refreshed }, stored)) return refreshed.access
    const replaced = current()
    return !explicit && replaced?.jwt === stored.jwt && replaced.access !== stored.access && replaced.expires > Date.now()
      ? replaced.access
      : undefined
  }

  export function reset() {
    pending = undefined
    syncing = undefined
    attempts = new Map()
  }
}
