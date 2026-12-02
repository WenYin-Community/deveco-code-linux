import { afterAll, afterEach, beforeEach, describe, expect, spyOn, test } from "bun:test"
import { Global } from "@opencode-ai/core/global"
import { HostCredentials } from "@/plugin/deveco/host-credentials"
import { loadDevecoAuthEntry, saveAuthToDisk } from "@/plugin/deveco/storage"
import { ensureValidToken } from "@/plugin/deveco/token-refresh"
import { reportSessionTitle } from "@/plugin/deveco/usage-report"
import { loginService } from "@/plugin/deveco/login-service"
import { tokenStorage } from "@/plugin/deveco/token-storage"
import { tmpdir } from "../../fixture/fixture"

const originalDataDir = Global.Path.data
const originalTokenStorage = {
  saveToken: tokenStorage.saveToken,
  loadToken: tokenStorage.loadToken,
  clearToken: tokenStorage.clearToken,
}
const storage = await import("@/plugin/deveco/storage")
const originalWriteAuthToDisk = storage.writeAuthToDisk
const writeAuthToDiskSpy = spyOn(storage, "writeAuthToDisk")
const fetchSpy = spyOn(globalThis, "fetch")
let storedJwt: string | null
let saveTokenCalls: string[] = []
let failAuthWrite = false

beforeEach(() => {
  storedJwt = null
  saveTokenCalls = []
  failAuthWrite = false
  tokenStorage.saveToken = async (jwt) => {
    saveTokenCalls.push(jwt)
    storedJwt = jwt
  }
  tokenStorage.loadToken = async () => storedJwt
  tokenStorage.clearToken = async () => { storedJwt = null }
  writeAuthToDiskSpy.mockImplementation(async (key, info, expectedAccess) => {
    if (failAuthWrite) throw new Error("disk full")
    return originalWriteAuthToDisk(key, info, expectedAccess)
  })
})

async function seed(dir: string, jwt = "host-jwt", access = "old-access", expires = 0) {
  Global.Path.data = dir
  await saveAuthToDisk("deveco", { type: "oauth", access, refresh: "host-managed", jwt, expires })
}

afterEach(() => {
  Global.Path.data = originalDataDir
  fetchSpy.mockReset()
  HostCredentials.reset()
  Object.assign(tokenStorage, originalTokenStorage)
  writeAuthToDiskSpy.mockImplementation(originalWriteAuthToDisk)
})

afterAll(() => {
  Object.assign(tokenStorage, originalTokenStorage)
  writeAuthToDiskSpy.mockRestore()
  fetchSpy.mockRestore()
})

describe("host-owned credentials", () => {
  test("validates and stores a real JWT/access-token pair without reporting login", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    fetchSpy.mockResolvedValue(Response.json({ status: true, userInfo: { accessToken: "host-access" } }))
    expect(await HostCredentials.synchronize({ jwt: "host-jwt", access: "host-access" })).toBe(true)
    expect(String(fetchSpy.mock.calls[0]![0])).toContain("/jwToken/check")
    expect(fetchSpy.mock.calls[0]![1]?.headers).toMatchObject({ jwtToken: "host-jwt", refresh: "false" })
    expect(loadDevecoAuthEntry()).toMatchObject({ access: "host-access", jwt: "host-jwt", refresh: "host-managed" })
    expect((loadDevecoAuthEntry()?.expires as number) > Date.now()).toBe(true)
    expect(fetchSpy.mock.calls.filter(([url]) => String(url).includes("/reportLogin"))).toHaveLength(0)
  })

  test("rejected synchronization preserves existing credentials", async () => {
    await using tmp = await tmpdir()
    await seed(tmp.path, "existing-jwt", "existing-access", Date.now() + 60_000)
    fetchSpy.mockResolvedValue(Response.json({ status: false }))
    expect(await HostCredentials.synchronize({ jwt: "other-jwt", access: "other-access" })).toBe(false)
    expect(loadDevecoAuthEntry()).toMatchObject({ jwt: "existing-jwt", access: "existing-access" })
  })

  test("replaces the previous account's real-name status when switching accounts", async () => {
    await using tmp = await tmpdir()
    await seed(tmp.path, "verified-jwt", "verified-access", Date.now() + 60_000)
    await saveAuthToDisk("deveco", { isRealName: true })
    fetchSpy.mockResolvedValue(Response.json({
      status: true,
      userInfo: { accessToken: "unverified-access", realName: false },
    }))

    expect(await HostCredentials.synchronize({ jwt: "unverified-jwt", access: "unverified-access" })).toBe(true)
    expect(loadDevecoAuthEntry()).toMatchObject({
      jwt: "unverified-jwt",
      access: "unverified-access",
      isRealName: false,
    })
  })

  test("renews an expired host token once and uses it for both title reporting and the credit query", async () => {
    await using tmp = await tmpdir()
    await seed(tmp.path)
    const { fetchCredits, __resetCreditsCache } = await import("@/stats/stats")
    __resetCreditsCache()
    fetchSpy.mockImplementation(((_input: RequestInfo | URL, init?: RequestInit) => {
      const headers = init?.headers as Record<string, string>
      if (headers.jwtToken === "host-jwt") {
        return Promise.resolve(Response.json({ status: true, userInfo: { accessToken: "new-access" } }))
      }
      expect(headers.Authorization).toBe("Bearer new-access")
      return Promise.resolve(
        Response.json(
          String(_input).includes("/codeGenie/credit/query")
            ? {
                code: 200,
                message: "success",
                data: { availableCredit: "12.30", totalUsedCredit: "5.66", totalGrantedCredit: "18.00" },
              }
            : { code: 200, message: "success" },
        ),
      )
    }) as typeof fetch)

    try {
      expect(await reportSessionTitle("ses_host", "C")).toBe(true)
      expect(fetchSpy.mock.calls[0]![1]?.headers).toMatchObject({ jwtToken: "host-jwt", refresh: "true" })
      expect(loadDevecoAuthEntry()).toMatchObject({ jwt: "host-jwt", access: "new-access", isRealName: false })
      // The second consumer reuses the renewed token: one refresh in total.
      expect(await fetchCredits()).toMatchObject({ status: "ok", balance: 12.3, used: 5.66, total: 18 })
      expect(fetchSpy).toHaveBeenCalledTimes(3)
      expect(String(fetchSpy.mock.calls[1]![0])).toContain("/session/title")
      expect(String(fetchSpy.mock.calls[2]![0])).toContain("/codeGenie/credit/query")
      expect(await ensureValidToken()).toBe("new-access")
      expect(fetchSpy).toHaveBeenCalledTimes(3)
      expect(fetchSpy.mock.calls.some(([url]) => String(url).includes("/reportLogin"))).toBe(false)
    } finally {
      __resetCreditsCache()
    }
  })

  test("shares one refresh between concurrent quota and title requests", async () => {
    await using tmp = await tmpdir()
    await seed(tmp.path)
    let release!: () => void
    const gate = new Promise<void>((resolve) => { release = resolve })
    fetchSpy.mockImplementation(((_input: RequestInfo | URL, init?: RequestInit) => {
      const headers = init?.headers as Record<string, string>
      if (headers.jwtToken) return gate.then(() => Response.json({ status: true, userInfo: { accessToken: "new-access" } }))
      return Promise.resolve(Response.json({ code: 200, message: "success" }))
    }) as typeof fetch)
    const first = ensureValidToken()
    const second = ensureValidToken()
    expect(fetchSpy).toHaveBeenCalledTimes(1)
    release()
    expect(await Promise.all([first, second])).toEqual(["new-access", "new-access"])
    expect(fetchSpy).toHaveBeenCalledTimes(1)
  })

  test("keeps expired credentials when renewal fails", async () => {
    await using tmp = await tmpdir()
    await seed(tmp.path)
    fetchSpy.mockResolvedValue(Response.json({ status: false }))
    expect(await ensureValidToken()).toBeNull()
    expect(loadDevecoAuthEntry()).toMatchObject({ jwt: "host-jwt", access: "old-access" })
    expect(fetchSpy).toHaveBeenCalledTimes(1)
    expect(await ensureValidToken()).toBeNull()
    expect(fetchSpy).toHaveBeenCalledTimes(1)
  })

  test("a slow old-account refresh cannot overwrite a newer account", async () => {
    await using tmp = await tmpdir()
    await seed(tmp.path)
    let release!: () => void
    const gate = new Promise<void>((resolve) => { release = resolve })
    fetchSpy.mockImplementation(((_input: RequestInfo | URL, init?: RequestInit) => {
      const headers = init?.headers as Record<string, string>
      if (headers.jwtToken === "old-jwt") return gate.then(() => Response.json({ status: true, userInfo: { accessToken: "old-renewed" } }))
      if (headers.jwtToken === "new-jwt") return Promise.resolve(Response.json({ status: true, userInfo: { accessToken: "new-access" } }))
      throw new Error("unexpected request")
    }) as typeof fetch)
    await seed(tmp.path, "old-jwt")
    const refresh = HostCredentials.valid({ jwt: "old-jwt", expectedAccess: "old-access" })
    await Promise.resolve()
    expect(await HostCredentials.synchronize({ jwt: "new-jwt", access: "new-access" })).toBe(true)
    release()
    expect(await refresh).toBeUndefined()
    expect(loadDevecoAuthEntry()).toMatchObject({ jwt: "new-jwt", access: "new-access" })
  })

  test("an old same-account refresh result is discarded after a newer synchronization", async () => {
    await using tmp = await tmpdir()
    await seed(tmp.path, "host-jwt", "old-access")
    let release!: () => void
    let signalStarted!: () => void
    const gate = new Promise<void>((resolve) => { release = resolve })
    const started = new Promise<void>((resolve) => { signalStarted = resolve })
    fetchSpy.mockImplementation(((_input: RequestInfo | URL, init?: RequestInit) => {
      const headers = init?.headers as Record<string, string>
      if (headers.refresh === "true") {
        signalStarted()
        return gate.then(() => Response.json({ status: true, userInfo: { accessToken: "old-renewed" } }))
      }
      return Promise.resolve(Response.json({ status: true, userInfo: { accessToken: "new-access" } }))
    }) as typeof fetch)
    const refresh = HostCredentials.valid()
    await started
    expect(await HostCredentials.synchronize({ jwt: "host-jwt", access: "new-access" })).toBe(true)
    release()
    expect(await refresh).toBe("new-access")
    expect(loadDevecoAuthEntry()).toMatchObject({ jwt: "host-jwt", access: "new-access" })
  })

  test("a restarted plugin cannot replace a newer stored token with the host's old token", async () => {
    await using tmp = await tmpdir()
    await seed(tmp.path, "host-jwt", "new-access", Date.now() + 60_000)

    expect(await HostCredentials.synchronize({ jwt: "host-jwt", access: "old-access" })).toBe(true)

    expect(fetchSpy).toHaveBeenCalledTimes(0)
    expect(loadDevecoAuthEntry()).toMatchObject({ jwt: "host-jwt", access: "new-access" })
    expect(await HostCredentials.valid({ jwt: "host-jwt", expectedAccess: "old-access" })).toBe("new-access")
    expect(fetchSpy).toHaveBeenCalledTimes(0)
  })

  test("saving a new host pair restores token.enc when auth.json cannot be updated", async () => {
    await using tmp = await tmpdir()
    await seed(tmp.path, "host-jwt", "host-access", Date.now() + 60_000)
    fetchSpy.mockResolvedValue(Response.json({ status: true, userInfo: { accessToken: "new-access" } }))
    try {
      storedJwt = "old-jwt"
      failAuthWrite = true
      expect(await HostCredentials.synchronize({ jwt: "new-jwt", access: "new-access" })).toBe(false)
      expect(await tokenStorage.loadToken()).toBe("old-jwt")
      expect(saveTokenCalls).toEqual(["new-jwt", "old-jwt"])
    } finally {
      failAuthWrite = false
    }
  })

  test("a fresh synchronization wins over an expired-token failure cooldown", async () => {
    await using tmp = await tmpdir()
    await seed(tmp.path, "old-jwt")
    fetchSpy.mockImplementation(((_input: RequestInfo | URL, init?: RequestInit) => {
      const headers = init?.headers as Record<string, string>
      return Promise.resolve(Response.json({
        status: headers.jwtToken === "new-jwt",
        ...(headers.jwtToken === "new-jwt" ? { userInfo: { accessToken: "new-access" } } : {}),
      }))
    }) as typeof fetch)
    expect(await ensureValidToken()).toBeNull()
    expect(await HostCredentials.synchronize({ jwt: "new-jwt", access: "new-access" })).toBe(true)
    fetchSpy.mockResolvedValue(Response.json({ status: true, userInfo: { accessToken: "renewed-access" } }))
    expect(await HostCredentials.valid({ jwt: "new-jwt", expectedAccess: "new-access" })).toBe("renewed-access")
  })

  test("rejects a refresh request for a stale account without any cloud request", async () => {
    await using tmp = await tmpdir()
    await seed(tmp.path, "new-jwt", "new-access", Date.now() + 60_000)
    expect(await HostCredentials.valid({ jwt: "old-jwt", expectedAccess: "old-access" })).toBeUndefined()
    expect(fetchSpy).toHaveBeenCalledTimes(0)
  })
})
