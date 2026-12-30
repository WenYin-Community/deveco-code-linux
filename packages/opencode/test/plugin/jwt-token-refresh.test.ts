import { afterEach, beforeEach, describe, expect, mock, setSystemTime, spyOn, test } from "bun:test"
import { Global } from "@opencode-ai/core/global"
import { LocalCrypto } from "@/security/local-crypto"
import {
  __resetTokenRefreshState,
  DevEcoAuthPlugin,
  devecoAuth,
  ensureValidToken,
  startAuthWatcher,
  stopAuthWatcher,
} from "@/plugin/deveco"
import { loginService } from "@/plugin/deveco/login-service"
import { pendingAccessToken } from "@/plugin/deveco/token-refresh"
import * as usageReport from "@/plugin/deveco/usage-report"
import { tokenStorage } from "@/plugin/deveco/token-storage"
import { tmpdir } from "../fixture/fixture"

const originalDataDir = Global.Path.data
const originalDevecoRefresh = devecoAuth.refreshToken
const originalLoginRefresh = loginService.refreshToken
const originalLoadToken = tokenStorage.loadToken
const originalUserInfo = (loginService as any).userInfo
const originalFetch = globalThis.fetch
let reportLoginStatusSpy: ReturnType<typeof spyOn> | undefined

type RefreshResult = { accessToken: string; refreshToken: string; isRealName: boolean } | null
type AuthState = { type: string; access: string; refresh: string; expires: number }

function makeJwt(payload: Record<string, unknown>): string {
  const header = Buffer.from(JSON.stringify({ alg: "HS256", typ: "JWT" })).toString("base64url")
  const body = Buffer.from(JSON.stringify(payload)).toString("base64url")
  return `${header}.${body}.fake-signature`
}

function authPath() {
  return `${Global.Path.data}/auth.json`
}

async function seedAuth(deveco: Record<string, unknown>) {
  const encrypted = LocalCrypto.encryptAuthData({ deveco })
  await Bun.write(authPath(), JSON.stringify(encrypted, null, 2))
}

async function readAuth(): Promise<AuthState> {
  const raw = JSON.parse(await Bun.file(authPath()).text())
  const data = LocalCrypto.decryptAuthData(raw) as Record<string, unknown>
  return data.deveco as AuthState
}

/** Mock devecoAuth.refreshToken (used by ensureValidToken → doRefreshToken). */
function mockDevecoRefresh(impl: () => Promise<RefreshResult>) {
  const fn = mock(impl)
  devecoAuth.refreshToken = fn as typeof originalDevecoRefresh
  return fn
}

/** Mock loginService.refreshToken(jwtToken) — the actual HTTP refresh call. */
function mockLoginRefresh(impl: (jwtToken: string) => Promise<RefreshResult>) {
  const fn = mock(impl)
  loginService.refreshToken = fn as typeof originalLoginRefresh
  return fn
}

/** Mock tokenStorage.loadToken() — reads jwtToken from token.enc on disk. */
function mockLoadToken(impl: () => Promise<string | null>) {
  const fn = mock(impl)
  tokenStorage.loadToken = fn as typeof originalLoadToken
  return fn
}

afterEach(() => {
  Global.Path.data = originalDataDir
  devecoAuth.refreshToken = originalDevecoRefresh
  loginService.refreshToken = originalLoginRefresh
  tokenStorage.loadToken = originalLoadToken
  ;(loginService as any).userInfo = originalUserInfo
  __resetTokenRefreshState()
  stopAuthWatcher()
  mock.restore()
  reportLoginStatusSpy?.mockRestore()
  reportLoginStatusSpy = undefined
  globalThis.fetch = originalFetch
  setSystemTime()
})

describe("DevEcoAuth.refreshToken — 使用 jwtToken 刷新 accessToken", () => {
  test("持久凭证与内存身份一致时成功刷新", async () => {
    mockLoadToken(async () => "jwt-from-memory")
    const spy = mockLoginRefresh(async (_jwt) => ({
      accessToken: "new-access",
      refreshToken: "new-refresh",
      isRealName: true,
    }))
    ;(loginService as any).userInfo = {
      userId: "u1",
      userName: "test",
      accessToken: "old-access",
      refreshToken: "old-refresh",
      jwtToken: "jwt-from-memory",
      countryCode: "CN",
      language: "zh_CN",
      isRealName: false,
    }

    const result = await devecoAuth.refreshToken()

    expect(result).toEqual({ accessToken: "new-access", refreshToken: "new-refresh", isRealName: true })
    expect(spy.mock.calls).toHaveLength(1)
    expect(spy.mock.calls[0][0]).toBe("jwt-from-memory")
    expect((loginService as any).userInfo.accessToken).toBe("new-access")
    expect((loginService as any).userInfo.refreshToken).toBe("new-refresh")
    expect((loginService as any).userInfo.isRealName).toBe(true)
    ;(loginService as any).userInfo = null
  })

  test("内存无 userInfo 时从磁盘 token.enc 加载 jwtToken 并刷新", async () => {
    mockLoadToken(async () => "jwt-from-disk")
    const spy = mockLoginRefresh(async (_jwt) => ({
      accessToken: "disk-refreshed",
      refreshToken: "disk-refresh-new",
      isRealName: true,
    }))
    ;(loginService as any).userInfo = null

    const result = await devecoAuth.refreshToken()

    expect(result).toEqual({ accessToken: "disk-refreshed", refreshToken: "disk-refresh-new", isRealName: true })
    expect(spy.mock.calls[0][0]).toBe("jwt-from-disk")
  })

  test("内存和磁盘均无 jwtToken 时返回 null", async () => {
    mockLoadToken(async () => null)
    const spy = mockLoginRefresh(async () => ({ accessToken: "x", refreshToken: "y", isRealName: true }))
    ;(loginService as any).userInfo = null

    const result = await devecoAuth.refreshToken()

    expect(result).toBeNull()
    expect(spy.mock.calls).toHaveLength(0)
  })

  test("loginService.refreshToken 返回 null 时整体返回 null", async () => {
    mockLoadToken(async () => "valid-jwt")
    mockLoginRefresh(async () => null)
    ;(loginService as any).userInfo = null

    const result = await devecoAuth.refreshToken()

    expect(result).toBeNull()
  })

  test("刷新成功后更新内存中 userInfo 的 accessToken 和 refreshToken", async () => {
    mockLoadToken(async () => "jwt")
    mockLoginRefresh(async () => ({ accessToken: "updated-access", refreshToken: "updated-refresh", isRealName: true }))
    ;(loginService as any).userInfo = {
      userId: "u1",
      userName: "test",
      accessToken: "old",
      refreshToken: "old-r",
      jwtToken: "jwt",
      countryCode: "CN",
      language: "zh_CN",
      isRealName: false,
    }

    await devecoAuth.refreshToken()

    expect((loginService as any).userInfo.accessToken).toBe("updated-access")
    expect((loginService as any).userInfo.refreshToken).toBe("updated-refresh")
    expect((loginService as any).userInfo.isRealName).toBe(true)
    ;(loginService as any).userInfo = null
  })

  test("磁盘有 jwtToken 但刷新 API 失败时返回 null，userInfo 不变", async () => {
    mockLoadToken(async () => "valid-jwt")
    mockLoginRefresh(async () => null)
    ;(loginService as any).userInfo = null

    const result = await devecoAuth.refreshToken()

    expect(result).toBeNull()
  })

  test("JWT 已过期时跳过 refresh 请求，直接返回 null", async () => {
    const expiredJwt = makeJwt({ userId: "u1", userName: "test", exp: Math.floor(Date.now() / 1000) - 86400 })
    mockLoadToken(async () => expiredJwt)
    const spy = mockLoginRefresh(async () => ({ accessToken: "should-not-reach", refreshToken: "x", isRealName: true }))
    ;(loginService as any).userInfo = null

    const result = await devecoAuth.refreshToken()

    expect(result).toBeNull()
    expect(spy.mock.calls).toHaveLength(0)
  })

  test("JWT 未过期时正常发起 refresh 请求", async () => {
    const validJwt = makeJwt({ userId: "u1", userName: "test", exp: Math.floor(Date.now() / 1000) + 3600 })
    mockLoadToken(async () => validJwt)
    const spy = mockLoginRefresh(async () => ({ accessToken: "new-access", refreshToken: "new-refresh", isRealName: true }))
    ;(loginService as any).userInfo = null

    const result = await devecoAuth.refreshToken()

    expect(result).toEqual({ accessToken: "new-access", refreshToken: "new-refresh", isRealName: true })
    expect(spy.mock.calls).toHaveLength(1)
  })

  test("JWT 无 exp 字段时不拦截，正常发起 refresh 请求", async () => {
    const noExpJwt = makeJwt({ userId: "u1", userName: "test" })
    mockLoadToken(async () => noExpJwt)
    const spy = mockLoginRefresh(async () => ({ accessToken: "new-access", refreshToken: "new-refresh", isRealName: true }))
    ;(loginService as any).userInfo = null

    const result = await devecoAuth.refreshToken()

    expect(result).toEqual({ accessToken: "new-access", refreshToken: "new-refresh", isRealName: true })
    expect(spy.mock.calls).toHaveLength(1)
  })
})

describe("ensureValidToken — accessToken 过期时通过 jwtToken 刷新", () => {
  test("未过期直接返回，不调用 refresh", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    const spy = mockDevecoRefresh(async () => null)

    await seedAuth({ type: "oauth", access: "valid-token", refresh: "r", expires: Date.now() + 60_000 })

    expect(await ensureValidToken()).toBe("valid-token")
    expect(spy.mock.calls).toHaveLength(0)
  })

  test("过期后调用 jwtToken 刷新，返回新 token 并持久化到磁盘", async () => {
    setSystemTime(1_000_000)
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    mockDevecoRefresh(async () => ({ accessToken: "refreshed-access", refreshToken: "refreshed-token", isRealName: true }))

    await seedAuth({ type: "oauth", access: "expired", refresh: "r", expires: 1 })

    expect(await ensureValidToken()).toBe("refreshed-access")

    const deveco = await readAuth()
    expect(deveco.access).toBe("refreshed-access")
    expect(deveco.refresh).toBe("refreshed-token")
    expect(deveco.expires).toBeGreaterThan(1_000_000)
  })

  test("刷新失败返回 null，仅调用一次 refresh", async () => {
    setSystemTime(1_000_000)
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    const spy = mockDevecoRefresh(async () => null)

    await seedAuth({ type: "oauth", access: "old", refresh: "r", expires: 1 })

    expect(await ensureValidToken()).toBeNull()
    expect(spy.mock.calls).toHaveLength(1)
  })

  test("jwtToken 不可用导致 refresh 返回 null", async () => {
    setSystemTime(1_000_000)
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    const spy = mockDevecoRefresh(async () => null)

    await seedAuth({ type: "oauth", access: "old", refresh: "r", expires: 1 })

    expect(await ensureValidToken()).toBeNull()
    expect(spy.mock.calls).toHaveLength(1)
  })

  test("refresh 返回空 accessToken 时视为失败，不持久化到磁盘", async () => {
    setSystemTime(1_000_000)
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    mockDevecoRefresh(async () => ({ accessToken: "", refreshToken: "new-refresh", isRealName: true }))

    await seedAuth({ type: "oauth", access: "old", refresh: "r", expires: 1 })

    expect(await ensureValidToken()).toBeNull()

    // 空 accessToken 不应被写入 auth.json，磁盘上应保持原样
    const deveco = await readAuth()
    expect(deveco.access).toBe("old")
    expect(deveco.expires).toBe(1)
  })

  test("并发调用共享同一次 refresh 请求（dedup）", async () => {
    setSystemTime(1_000_000)
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    const spy = mockDevecoRefresh(
      () =>
        new Promise<RefreshResult>((resolve) => {
          setTimeout(() => resolve({ accessToken: "new", refreshToken: "new-r", isRealName: true }), 50)
        }),
    )

    await seedAuth({ type: "oauth", access: "old", refresh: "r", expires: 1 })

    const [a, b, c] = await Promise.all([ensureValidToken(), ensureValidToken(), ensureValidToken()])

    expect(a).toBe("new")
    expect(b).toBe("new")
    expect(c).toBe("new")
    expect(spy.mock.calls).toHaveLength(1)
  })

  test("并发刷新已写入新凭据时复用磁盘 token", async () => {
    setSystemTime(1_000_000)
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    await tokenStorage.saveToken(makeJwt({ userId: "same-user" }))
    await seedAuth({ type: "oauth", access: "old", refresh: "r", expires: 1 })
    mockDevecoRefresh(async () => {
      await seedAuth({ type: "oauth", access: "winner", refresh: "winner-r", expires: 2_000_000 })
      return { accessToken: "loser", refreshToken: "loser-r", isRealName: true }
    })

    expect(await ensureValidToken()).toBe("winner")
    expect((await readAuth()).access).toBe("winner")
  })

  test("失败后 cooldown 期内跳过 refresh，cooldown 后重试", async () => {
    setSystemTime(1_000_000)
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    const spy = mockDevecoRefresh(async () => null)

    await seedAuth({ type: "oauth", access: "old", refresh: "r", expires: 1 })

    // 第一次：触发 refresh，失败
    expect(await ensureValidToken()).toBeNull()
    expect(spy.mock.calls).toHaveLength(1)

    // cooldown 期内（29s < 30s）：跳过 refresh
    setSystemTime(1_000_000 + 29_000)
    expect(await ensureValidToken()).toBeNull()
    expect(spy.mock.calls).toHaveLength(1)

    // cooldown 后（31s > 30s）：重新尝试 refresh
    setSystemTime(1_000_000 + 31_000)
    expect(await ensureValidToken()).toBeNull()
    expect(spy.mock.calls).toHaveLength(2)
  })

  test("auth.json 不存在时直接返回 null", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    const spy = mockDevecoRefresh(async () => ({ accessToken: "x", refreshToken: "y", isRealName: true }))

    expect(await ensureValidToken()).toBeNull()
    expect(spy.mock.calls).toHaveLength(0)
  })

  test("模型加载在登录观察期间也能加入同一凭证的续期", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    await seedAuth({ type: "oauth", access: "expired", refresh: "refresh", expires: 1 })
    const observation = Promise.withResolvers<string | null>()
    mockLoadToken(() => observation.promise)
    const refresh = mockDevecoRefresh(async () => ({
      accessToken: "renewed",
      refreshToken: "refresh",
      isRealName: true,
    }))

    const login = ensureValidToken()
    const catalog = pendingAccessToken("expired")
    observation.resolve(null)
    expect(await Promise.all([login, catalog])).toEqual(["renewed", "renewed"])
    expect(refresh).toHaveBeenCalledTimes(1)
  })

  test("协议 session 超时会强制续期并保留普通 OAuth 持久化", async () => {
    setSystemTime(1_000_000)
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    const spy = mockDevecoRefresh(async () => ({
      accessToken: "agreement-new",
      refreshToken: "agreement-refresh",
      isRealName: true,
    }))
    mockLoadToken(async () => "agreement-jwt")

    await seedAuth({ type: "oauth", access: "agreement-old", refresh: "old-refresh", expires: 2_000_000 })

    expect(await ensureValidToken({ expectedAccess: "agreement-old" })).toBe("agreement-new")
    expect(spy).toHaveBeenCalledTimes(1)
    expect(await readAuth()).toMatchObject({
      access: "agreement-new",
      refresh: "agreement-refresh",
      expires: 1_000_000 + 30 * 60 * 1000,
    })
  })
})

describe("auth-plugin fetch interceptor — jwtToken 刷新后请求处理", () => {
  test("token 过期 → 刷新成功 → 使用新 Bearer token 发送请求", async () => {
    setSystemTime(1_000_000)
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    mockDevecoRefresh(async () => ({ accessToken: "new-access-token", refreshToken: "new-refresh", isRealName: true }))

    await seedAuth({ type: "oauth", access: "expired", refresh: "r", expires: 1 })

    const authState = { type: "oauth" as const, access: "expired", refresh: "r", expires: 1 }
    const plugin = await DevEcoAuthPlugin({} as any)
    const authLoader = plugin.auth!
    const { fetch: fetchFn } = await authLoader.loader!(async () => authState, {} as any)

    const captured = new Promise<RequestInit>((resolve) => {
      globalThis.fetch = mock(async (_url: any, init: any) => {
        resolve(init)
        return new Response("ok")
      }) as any
    })

    await fetchFn!("https://api.example.com/v1/chat", {
      method: "POST",
      headers: { authorization: "Bearer expired", "content-type": "application/json" },
      body: JSON.stringify({ stream: true }),
    })

    const init = await captured
    const headers = init!.headers as Headers
    expect(headers.get("authorization")).toBe("Bearer new-access-token")
  })

  test("token 过期 → 刷新失败 → 返回 401 Response，不发送请求", async () => {
    setSystemTime(1_000_000)
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    mockDevecoRefresh(async () => null)

    await seedAuth({ type: "oauth", access: "expired", refresh: "r", expires: 1 })

    const authState = { type: "oauth" as const, access: "expired", refresh: "r", expires: 1 }
    const plugin = await DevEcoAuthPlugin({} as any)
    const authLoader = plugin.auth!
    const { fetch: fetchFn } = await authLoader.loader!(async () => authState, {} as any)

    const fetchMock = mock(async () => new Response("should not be called"))
    globalThis.fetch = fetchMock as any

    const response = await fetchFn!("https://api.example.com/v1/chat", {
      method: "POST",
      headers: { authorization: "Bearer expired" },
      body: JSON.stringify({ stream: true }),
    })

    expect(response.status).toBe(401)
    expect(fetchMock.mock.calls).toHaveLength(0)

    const body = await response.json()
    expect(body.error).toContain("Token refresh failed")
  })

  test("token 未过期 → 直接使用现有 Bearer token", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    const refreshSpy = mockDevecoRefresh(async () => ({ accessToken: "should-not-use", refreshToken: "x", isRealName: true }))

    await seedAuth({ type: "oauth", access: "still-valid", refresh: "r", expires: Date.now() + 60_000 })

    const authState = { type: "oauth" as const, access: "still-valid", refresh: "r", expires: Date.now() + 60_000 }
    const plugin = await DevEcoAuthPlugin({} as any)
    const authLoader = plugin.auth!
    const { fetch: fetchFn } = await authLoader.loader!(async () => authState, {} as any)

    const captured = new Promise<RequestInit>((resolve) => {
      globalThis.fetch = mock(async (_url: any, init: any) => {
        resolve(init)
        return new Response("ok")
      }) as any
    })

    await fetchFn!("https://api.example.com/v1/chat", {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ stream: true }),
    })

    const init = await captured
    const headers = init!.headers as Headers
    expect(headers.get("authorization")).toBe("Bearer still-valid")
    expect(refreshSpy.mock.calls).toHaveLength(0)
  })

  test("刷新成功后同时设置 lang 和 Chat-Id 等必要 headers", async () => {
    setSystemTime(1_000_000)
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    mockDevecoRefresh(async () => ({ accessToken: "refreshed", refreshToken: "r", isRealName: true }))

    await seedAuth({ type: "oauth", access: "expired", refresh: "r", expires: 1 })

    const authState = { type: "oauth" as const, access: "expired", refresh: "r", expires: 1 }
    const plugin = await DevEcoAuthPlugin({} as any)
    const authLoader = plugin.auth!
    const { fetch: fetchFn } = await authLoader.loader!(async () => authState, {} as any)

    const captured = new Promise<RequestInit>((resolve) => {
      globalThis.fetch = mock(async (_url: any, init: any) => {
        resolve(init)
        return new Response("ok")
      }) as any
    })

    await fetchFn!("https://api.example.com/v1/chat", {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ stream: true }),
    })

    const init = await captured
    const headers = init!.headers as Headers
    expect(headers.get("authorization")).toBe("Bearer refreshed")
    expect(headers.get("lang")).toBe("en")
    expect(headers.get("Chat-Id")).toBeTruthy()
  })

  describe("ensureValidToken — auth.json edge cases", () => {
    test("returns null when auth.json exists but has no deveco key", async () => {
      await using tmp = await tmpdir()
      Global.Path.data = tmp.path

      // Seed auth.json with a different provider only
      const encrypted = LocalCrypto.encryptAuthData({ "other-provider": { type: "api_key", key: "k" } })
      await Bun.write(authPath(), JSON.stringify(encrypted, null, 2))

      const result = await ensureValidToken()
      expect(result).toBeNull()
    })

    test("returns null when auth.json has deveco key with non-oauth type", async () => {
      await using tmp = await tmpdir()
      Global.Path.data = tmp.path

      const encrypted = LocalCrypto.encryptAuthData({ deveco: { type: "api_key", key: "some-key" } })
      await Bun.write(authPath(), JSON.stringify(encrypted, null, 2))

      const result = await ensureValidToken()
      expect(result).toBeNull()
    })

    test("post-refresh expires is in the future", async () => {
      setSystemTime(1_000_000)
      await using tmp = await tmpdir()
      Global.Path.data = tmp.path

      // Seed expired token
      await seedAuth({ type: "oauth", access: "old", refresh: "old-r", expires: Date.now() - 1000 })

      const spy = mockDevecoRefresh(async () => ({
        accessToken: "new-access",
        refreshToken: "new-refresh",
        isRealName: true,
      }))

      const result = await ensureValidToken()
      expect(result).toBe("new-access")
      expect(spy.mock.calls).toHaveLength(1)

      // Read back persisted auth.json and verify expires is in the future
      const deveco = await readAuth()
      expect(deveco.expires).toBeGreaterThan(Date.now())
      expect(deveco.access).toBe("new-access")
    })
  })
})

describe("login reporting on a changed JWT", () => {
  test("reports on the first observation and again when the JWT changes", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    await seedAuth({ type: "oauth", access: "at-1", refresh: "r1", expires: Date.now() + 60_000 })
    mockLoadToken(async () => "jwt-a")
    const report = (reportLoginStatusSpy = spyOn(usageReport, "reportLoginStatus")).mockResolvedValue(true)

    expect(await ensureValidToken()).toBe("at-1")
    expect(report).toHaveBeenCalledTimes(1)

    mockLoadToken(async () => "jwt-b")
    expect(await ensureValidToken()).toBe("at-1")
    expect(report).toHaveBeenCalledTimes(2)
  })

  test("an access-token rotation keeps the JWT and never reports a login", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    await seedAuth({ type: "oauth", access: "at-1", refresh: "r1", expires: Date.now() + 60_000 })
    mockLoadToken(async () => "jwt-a")
    mockDevecoRefresh(async () => ({ accessToken: "at-2", refreshToken: "r2", isRealName: true }))

    // Establish the baseline JWT; a refresh rotates only the access token.
    expect(await ensureValidToken()).toBe("at-1")
    const report = (reportLoginStatusSpy = spyOn(usageReport, "reportLoginStatus")).mockResolvedValue(true)
    await seedAuth({ type: "oauth", access: "expired", refresh: "r1", expires: Date.now() - 1 })

    expect(await ensureValidToken()).toBe("at-2")
    expect(await ensureValidToken()).toBe("at-2")
    expect(report).not.toHaveBeenCalled()
  })

  test("a host login after a signed-out startup reports on the first observation", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    const report = (reportLoginStatusSpy = spyOn(usageReport, "reportLoginStatus")).mockResolvedValue(true)

    expect(await ensureValidToken()).toBeNull()
    expect(report).not.toHaveBeenCalled()

    await seedAuth({ type: "oauth", access: "at-1", refresh: "r1", expires: Date.now() + 60_000 })
    mockLoadToken(async () => "jwt-a")
    expect(await ensureValidToken()).toBe("at-1")
    expect(report).toHaveBeenCalledTimes(1)
  })
})



describe("auth watcher", () => {
  // The unit-test workflow disables file watchers globally; these tests own the
  // watcher and must opt back in.
  let savedWatchFlag: string | undefined

  beforeEach(() => {
    savedWatchFlag = process.env.OPENCODE_EXPERIMENTAL_DISABLE_FILEWATCHER
    delete process.env.OPENCODE_EXPERIMENTAL_DISABLE_FILEWATCHER
  })

  afterEach(() => {
    if (savedWatchFlag === undefined) delete process.env.OPENCODE_EXPERIMENTAL_DISABLE_FILEWATCHER
    else process.env.OPENCODE_EXPERIMENTAL_DISABLE_FILEWATCHER = savedWatchFlag
  })

  test("a credential write is reported once, not once per emitted event", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    await seedAuth({ type: "oauth", access: "at-1", refresh: "r1", expires: Date.now() + 60_000 })
    mockLoadToken(async () => "jwt-a")

    // Prime the observation so the next write counts as a change.
    expect(await ensureValidToken()).toBe("at-1")
    const report = (reportLoginStatusSpy = spyOn(usageReport, "reportLoginStatus")).mockResolvedValue(true)
    startAuthWatcher()

    // One atomic write emits several events; only one report may survive.
    mockLoadToken(async () => "jwt-b")
    for (let i = 0; i < 3; i++) {
      await seedAuth({ type: "oauth", access: "at-2", refresh: "r1", expires: Date.now() + 60_000 })
    }
    await Bun.sleep(600)

    expect(report).toHaveBeenCalledTimes(1)
  })

  test("an engine-side token refresh keeps the JWT and is never reported", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    await seedAuth({ type: "oauth", access: "at-1", refresh: "r1", expires: Date.now() + 60_000 })
    mockLoadToken(async () => "jwt-a")
    expect(await ensureValidToken()).toBe("at-1")
    const report = (reportLoginStatusSpy = spyOn(usageReport, "reportLoginStatus")).mockResolvedValue(true)
    startAuthWatcher()

    await seedAuth({ type: "oauth", access: "at-2", refresh: "r1", expires: Date.now() + 60_000 })
    await Bun.sleep(600)

    expect(report).not.toHaveBeenCalled()
  })

  test("concurrent observations of the same new JWT report exactly once", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    await seedAuth({ type: "oauth", access: "at-1", refresh: "r1", expires: Date.now() + 60_000 })
    mockLoadToken(async () => "jwt-a")
    expect(await ensureValidToken()).toBe("at-1")
    const report = (reportLoginStatusSpy = spyOn(usageReport, "reportLoginStatus")).mockResolvedValue(true)

    mockLoadToken(async () => "jwt-b")
    await Promise.all([ensureValidToken(), ensureValidToken(), ensureValidToken()])

    expect(report).toHaveBeenCalledTimes(1)
  })

  test("an expired credential write is observed without refreshing the token", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    mockLoadToken(async () => "jwt-a")
    const refresh = mockDevecoRefresh(async () => null)
    const fetchMock = mock(
      async () =>
        new Response(JSON.stringify({ code: 200, message: "success" }), {
          status: 200,
          headers: { "content-type": "application/json" },
        }),
    )
    globalThis.fetch = fetchMock as unknown as typeof globalThis.fetch
    usageReport.__resetLoginReports()

    // watcher 的职责只是观察 JWT 是否变化。access token 已过期时，
    // 观察动作不能顺便访问刷新接口，否则第三方模型的启动路径也会被牵连。
    // 上报请求应直接携带观察到的 access token，失败也只会静默告警。
    startAuthWatcher()
    await seedAuth({ type: "oauth", access: "expired", refresh: "r1", expires: 1 })
    await Bun.sleep(600)

    expect(refresh).not.toHaveBeenCalled()
    expect(fetchMock).toHaveBeenCalledTimes(1)
    const [url, init] = fetchMock.mock.calls[0] as unknown as [string, { headers: Record<string, string> }]
    expect(url).toContain("/codeGenie/credit/reportLogin")
    expect(init.headers.Authorization).toBe("Bearer expired")
  })
})
