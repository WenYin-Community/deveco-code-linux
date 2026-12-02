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
    return stored?.jwt === input.jwt && stored.access === input.access && stored.expires > Date.now()
  }

  function current(input = loadDevecoAuthEntry()): (Input & { expires: number }) | undefined {
    return configured(input ?? {}) && typeof input?.access === "string" && typeof input.jwt === "string"
      ? { access: input.access, jwt: input.jwt, expires: typeof input.expires === "number" ? input.expires : 0 }
      : undefined
  }

  let pending: { access: string; jwt: string; value: Promise<string | undefined> } | undefined
  let syncing: Promise<boolean> | undefined
  let attempts = new Map<string, number>()

  export async function synchronize(input: Input) {
    const stored = current()
    if (stored?.jwt === input.jwt && stored.access === input.access && stored.expires > Date.now()) return true
    if (syncing && await syncing) {
      const latest = current()
      if (latest?.jwt === input.jwt && latest.access === input.access && latest.expires > Date.now()) return true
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
    if (stored?.jwt === input.jwt && stored.access !== input.access && stored.expires > Date.now()) return true
    const result = await loginService.checkJwtToken(input.jwt).catch(() => undefined)
    if (!result?.status || result.userInfo?.accessToken !== input.access) return false
    return persist({ ...input, isRealName: String(result.userInfo.realName) === "true" })
  }

  async function persist(input: StoredInput, expected?: Input) {
    return withAuthWriteLock(async () => {
      const stored = current()
      if (expected && (stored?.jwt !== expected.jwt || stored.access !== expected.access)) return false
      // A restarted or newly opened project may still see the host's old AT.
      // Keep the newer shared-engine value and let the Plugin refresh/write-back path reconcile the host.
      if (!expected && stored?.jwt === input.jwt && stored.access !== input.access && stored.expires > Date.now()) return true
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
        if (previousJwt !== input.jwt) {
          await (previousJwt ? tokenStorage.saveToken(previousJwt) : tokenStorage.clearToken()).catch(() => undefined)
        }
        return false
      }
    })
  }

  export async function valid(request?: { jwt: string; expectedAccess: string }) {
    const stored = current()
    if (!stored) return undefined
    if (request && request.jwt !== stored.jwt) return undefined
    if (request && request.expectedAccess !== stored.access && stored.expires > Date.now()) return stored.access
    if (!request && stored.expires > Date.now()) return stored.access
    const failedAt = attempts.get(stored.jwt)
    if (failedAt !== undefined && Date.now() - failedAt < 30_000) return undefined
    const inflight = pending?.access === stored.access && pending.jwt === stored.jwt ? pending : undefined
    if (inflight) return inflight.value
    if (syncing) {
      const synchronized = await syncing
      const latest = current()
      if (!synchronized || latest?.jwt !== stored.jwt || latest.access !== stored.access) return undefined
      if (!request && latest.expires > Date.now()) return latest.access
    }
    const value = refresh(stored, request !== undefined).finally(() => {
      if (pending?.value === value) pending = undefined
    })
    pending = { ...stored, value }
    return value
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
