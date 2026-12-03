import { afterAll, afterEach, describe, expect, spyOn, test } from "bun:test"
import { Global } from "@opencode-ai/core/global"
import { devecoAuth } from "@/plugin/deveco/auth"
import { loadDevecoAuthEntry, saveAuthToDisk } from "@/plugin/deveco/storage"
import { __resetTokenRefreshState } from "@/plugin/deveco/token-refresh"
import { tokenStorage } from "@/plugin/deveco/token-storage"
import { tmpdir } from "../../fixture/fixture"

const originalDataDir = Global.Path.data
const originalLoadToken = tokenStorage.loadToken
const originalSaveToken = tokenStorage.saveToken
const fetchSpy = spyOn(globalThis, "fetch")

afterEach(() => {
  Global.Path.data = originalDataDir
  tokenStorage.loadToken = originalLoadToken
  tokenStorage.saveToken = originalSaveToken
  __resetTokenRefreshState()
  fetchSpy.mockReset()
})

afterAll(() => fetchSpy.mockRestore())

describe("deveco auth side effects", () => {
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
