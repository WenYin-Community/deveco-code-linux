import { afterAll, afterEach, describe, expect, spyOn, test } from "bun:test"
import { Context } from "effect"
import { Global } from "@opencode-ai/core/global"
import { LocalCrypto } from "@/security/local-crypto"
import { __resetTokenRefreshState } from "@/plugin/deveco/token-refresh"
import { HostCredentials } from "@/plugin/deveco/host-credentials"
import { gatewayOrigin } from "@/plugin/deveco/types"
import { HttpApiApp } from "../../src/server/routes/instance/httpapi/server"
import { tmpdir } from "../fixture/fixture"

const originalDataDir = Global.Path.data
const fetchSpy = spyOn(globalThis, "fetch")
const context = Context.empty() as Context.Context<unknown>

afterEach(() => {
  Global.Path.data = originalDataDir
  fetchSpy.mockClear()
  __resetTokenRefreshState()
  HostCredentials.reset()
})

afterAll(() => fetchSpy.mockRestore())

function request(route: string, directory: string, init: RequestInit) {
  const headers = new Headers(init.headers)
  headers.set("x-deveco-directory", directory)
  return HttpApiApp.webHandler().handler(new Request(`http://localhost${route}`, { ...init, headers }), context)
}

describe("interactive host login reporting", () => {
  test("reports only through the explicit endpoint after credentials are saved", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    fetchSpy.mockImplementation(((input: RequestInfo | URL) => {
      const url = input instanceof Request ? input.url : String(input)
      if (url.includes("/jwToken/check")) {
        return Promise.resolve(Response.json({ status: true, userInfo: { accessToken: "host-access" } }))
      }
      if (!url.includes("/reportLogin")) throw new Error(`Unexpected cloud request: ${url}`)
      return Promise.resolve(Response.json({ code: 200, message: "success", data: null }))
    }) as typeof fetch)
    const hostWrite = await request("/auth/deveco/host", tmp.path, {
      method: "PUT",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ jwt: "host-jwt", accessToken: "host-access" }),
    })
    expect(hostWrite.status).toBe(200)
    expect(fetchSpy).toHaveBeenCalledTimes(1)

    const reported = await request("/auth/deveco/login", tmp.path, {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ jwt: "host-jwt", accessToken: "host-access" }),
    })
    expect(reported.status).toBe(200)
    expect(await reported.json()).toBe(true)
    expect(fetchSpy).toHaveBeenCalledTimes(2)
    const [validation, validationInit] = fetchSpy.mock.calls[0]!
    expect(String(validation)).toContain("/jwToken/check")
    expect(validationInit?.headers).toMatchObject({ jwtToken: "host-jwt", refresh: "false" })
    const [url, init] = fetchSpy.mock.calls[1]!
    expect(String(url)).toBe(`${gatewayOrigin}/codeGenie/credit/reportLogin`)
    expect(init?.headers).toMatchObject({ Authorization: "Bearer host-access" })
    expect(JSON.parse(String(init?.body))).toMatchObject({ clientType: 1 })

    const other = await request("/auth/other/login", tmp.path, {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ jwt: "host-jwt", accessToken: "host-access" }),
    })
    expect(await other.json()).toBe(false)
    expect(fetchSpy).toHaveBeenCalledTimes(2)
  })

  test("does not report credentials that were not synchronized by the host endpoint", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    fetchSpy.mockResolvedValue(Response.json({ code: 200, message: "success" }))

    await Bun.write(
      `${tmp.path}/auth.json`,
      JSON.stringify(
        LocalCrypto.encryptAuthData({
          deveco: { type: "oauth", access: "host-access", refresh: "", expires: Date.now() + 60000 },
        }),
      ),
    )
    fetchSpy.mockClear()
    const response = await request("/auth/deveco/login", tmp.path, {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ jwt: "host-jwt", accessToken: "host-access" }),
    })
    expect(response.status).toBe(200)
    expect(await response.json()).toBe(false)
    expect(fetchSpy).toHaveBeenCalledTimes(0)
  })

  test("reuses synchronization validation without requiring an engine refresh credential", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    fetchSpy.mockImplementation(((input: RequestInfo | URL) => {
      const url = String(input)
      if (url.includes("/jwToken/check")) {
        return Promise.resolve(Response.json({ status: true, userInfo: { accessToken: "host-access" } }))
      }
      if (url.includes("/reportLogin")) return Promise.resolve(Response.json({ code: 200, message: "success" }))
      throw new Error(`Unexpected refresh request: ${url}`)
    }) as typeof fetch)
    const hostWrite = await request("/auth/deveco/host", tmp.path, {
      method: "PUT",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ jwt: "host-jwt", accessToken: "host-access" }),
    })
    expect(await hostWrite.json()).toBe(true)
    expect(fetchSpy).toHaveBeenCalledTimes(1)
    // Synchronization validates the host pair without reporting a login.
    expect(fetchSpy.mock.calls[0]![1]?.headers).toMatchObject({ jwtToken: "host-jwt", refresh: "false" })
    expect(String(fetchSpy.mock.calls[0]![0])).toContain("/jwToken/check")

    const response = await request("/auth/deveco/login", tmp.path, {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ jwt: "host-jwt", accessToken: "host-access" }),
    })
    expect(await response.json()).toBe(true)
    expect(fetchSpy).toHaveBeenCalledTimes(2)
    expect(String(fetchSpy.mock.calls[0]![0])).toContain("/jwToken/check")
    expect(fetchSpy.mock.calls[1]![1]?.headers).toMatchObject({ Authorization: "Bearer host-access" })
  })

  test("does not report a different access token than the synchronized host credential", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    fetchSpy.mockResolvedValue(Response.json({ status: true, userInfo: { accessToken: "host-access" } }))
    await request("/auth/deveco/host", tmp.path, {
      method: "PUT",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ jwt: "host-jwt", accessToken: "host-access" }),
    })
    fetchSpy.mockClear()

    const response = await request("/auth/deveco/login", tmp.path, {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ jwt: "host-jwt", accessToken: "other-access" }),
    })
    expect(await response.json()).toBe(false)
    expect(fetchSpy).toHaveBeenCalledTimes(0)
  })

  test("renews a persisted host token without login reporting or the legacy engine refresh", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    await Bun.write(
      `${tmp.path}/auth.json`,
      JSON.stringify(LocalCrypto.encryptAuthData({
        deveco: { type: "oauth", access: "old-access", jwt: "host-jwt", refresh: "host-managed", expires: 0 },
      })),
    )
    fetchSpy.mockResolvedValue(Response.json({ status: true, userInfo: { accessToken: "new-access" } }))
    const response = await request("/auth/deveco/host/refresh", tmp.path, {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ jwt: "host-jwt", expectedAccess: "old-access" }),
    })
    expect(response.status).toBe(200)
    expect(await response.json()).toBe("new-access")
    expect(fetchSpy).toHaveBeenCalledTimes(1)
    expect(fetchSpy.mock.calls[0]![1]?.headers).toMatchObject({ jwtToken: "host-jwt", refresh: "true" })
    expect(fetchSpy.mock.calls.some(([url]) => String(url).includes("/reportLogin"))).toBe(false)
  })

  test("returns a JSON null body when host token renewal fails", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    await Bun.write(
      `${tmp.path}/auth.json`,
      JSON.stringify(LocalCrypto.encryptAuthData({
        deveco: { type: "oauth", access: "old-access", jwt: "host-jwt", refresh: "host-managed", expires: 0 },
      })),
    )
    fetchSpy.mockResolvedValue(Response.json({ status: false }))

    const response = await request("/auth/deveco/host/refresh", tmp.path, {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ jwt: "host-jwt", expectedAccess: "old-access" }),
    })

    expect(response.status).toBe(200)
    expect(await response.text()).toBe("null")
    expect(await request("/auth/other/host/refresh", tmp.path, {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ jwt: "host-jwt", expectedAccess: "old-access" }),
    }).then((result) => result.text())).toBe("null")
  })
})
