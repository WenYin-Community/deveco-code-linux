import { afterAll, afterEach, describe, expect, spyOn, test } from "bun:test"
import { Global } from "@opencode-ai/core/global"
import { devecoAuth } from "@/plugin/deveco/auth"
import { HostCredentials } from "@/plugin/deveco/host-credentials"
import { loadDevecoAuthEntry, saveAuthToDisk } from "@/plugin/deveco/storage"
import { ensureValidToken, __resetTokenRefreshState } from "@/plugin/deveco/token-refresh"
import { tokenStorage } from "@/plugin/deveco/token-storage"
import { resolveMagpieAnalyticsAuth } from "@/plugin/analytics-magpie/uploader"
import { tmpdir } from "../../fixture/fixture"

const originalDataDir = Global.Path.data
const originalLoadToken = tokenStorage.loadToken
const originalSaveToken = tokenStorage.saveToken
const fetchSpy = spyOn(globalThis, "fetch")

afterEach(() => {
  Global.Path.data = originalDataDir
  tokenStorage.loadToken = originalLoadToken
  tokenStorage.saveToken = originalSaveToken
  HostCredentials.reset()
  __resetTokenRefreshState()
  fetchSpy.mockReset()
})

afterAll(() => fetchSpy.mockRestore())

describe("host-managed legacy side effects", () => {
  test("analytics magpie delegates refresh without overwriting the host marker", async () => {
    const token = await resolveMagpieAnalyticsAuth({
      authInfo: { type: "oauth", access: "expired", refresh: "host-managed", expires: Date.now() - 1 },
      now: Date.now(),
      refreshToken: async () => "host-renewed",
      diagnostic: async () => undefined,
    })
    expect(token).toBe("host-renewed")
  })

  test("agreement forced renewal keeps host-managed storage and renews an unexpired token", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    tokenStorage.loadToken = async () => "host-jwt"
    await saveAuthToDisk("deveco", {
      type: "oauth",
      access: "host-old",
      refresh: "host-managed",
      jwt: "host-jwt",
      expires: Date.now() + 60_000,
    })
    fetchSpy.mockResolvedValue(Response.json({
      status: true,
      userInfo: { accessToken: "host-new", realName: true, nationalCode: "CN" },
    }))

    expect(await ensureValidToken({ expectedAccess: "host-old" })).toBe("host-new")
    expect(loadDevecoAuthEntry()).toMatchObject({
      access: "host-new",
      refresh: "host-managed",
      jwt: "host-jwt",
    })
    expect(fetchSpy.mock.calls[0]![1]?.headers).toMatchObject({ refresh: "true" })
  })

  test("real-name verification never overwrites a host-managed access token", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    tokenStorage.loadToken = async () => "host-jwt"
    await saveAuthToDisk("deveco", {
      type: "oauth",
      access: "host-old",
      refresh: "host-managed",
      jwt: "host-jwt",
      expires: Date.now() + 60_000,
    })
    fetchSpy.mockResolvedValue(Response.json({
      status: true,
      userInfo: { accessToken: "host-new", realName: "true", nationalCode: "CN" },
    }))

    expect(await devecoAuth.checkRealName()).toBe(true)
    expect(loadDevecoAuthEntry()).toMatchObject({ access: "host-old", refresh: "host-managed", isRealName: true })
  })

  test("ordinary OAuth real-name verification still persists rotated tokens", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    tokenStorage.loadToken = async () => "oauth-jwt"
    await saveAuthToDisk("deveco", {
      type: "oauth",
      access: "oauth-old",
      refresh: "oauth-old-refresh",
      expires: Date.now() + 60_000,
    })
    fetchSpy.mockResolvedValue(Response.json({
      status: true,
      userInfo: { accessToken: "oauth-new", refreshToken: "oauth-new-refresh", realName: true, nationalCode: "CN" },
    }))

    expect(await devecoAuth.checkRealName()).toBe(true)
    expect(loadDevecoAuthEntry()).toMatchObject({
      access: "oauth-new",
      refresh: "oauth-new-refresh",
      isRealName: true,
    })
  })
})
