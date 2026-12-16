import { afterAll, afterEach, describe, expect, spyOn, test } from "bun:test"
import { pollWithTimeout } from "../../lib/effect"
import { Effect } from "effect"
import { Global } from "@opencode-ai/core/global"
import { Runtime } from "@opencode-ai/core/runtime"
import { LocalCrypto } from "@/security/local-crypto"
import { __resetTokenRefreshState } from "@/plugin/deveco/token-refresh"
import {
  __resetLoginReports,
  __setLoginReportIntervalMs,
  reportLoginStatus,
  reportSessionTitle,
} from "@/plugin/deveco/usage-report"
import { devecoClientType, gatewayOrigin } from "@/plugin/deveco/types"
import { tokenStorage } from "@/plugin/deveco/token-storage"
import { registerForkSession, unregisterForkSession } from "@/plugin/memory/util/forkManager"
import { __resetCreditsCache } from "@/stats/stats"

const originalDataDir = Global.Path.data
const originalAnalyticsSource = { ...Runtime.current.analyticsSource }
const originalLoadToken = tokenStorage.loadToken
const fetchSpy = spyOn(globalThis, "fetch")

function mockJwt(jwt: string | null) {
  tokenStorage.loadToken = (async () => jwt) as typeof originalLoadToken
}

async function seedValidAuth(dir: string) {
  await Bun.write(
    `${dir}/auth.json`,
    JSON.stringify(
      LocalCrypto.encryptAuthData({
        deveco: { type: "oauth", access: "report-access", refresh: "report-refresh", expires: Date.now() + 60_000 },
      }),
    ),
  )
}

function reportCalls() {
  return fetchSpy.mock.calls.filter(([url]) => String(url).includes("/reportLogin"))
}

function titleCalls() {
  return fetchSpy.mock.calls.filter(([url]) => String(url).includes("/session/title"))
}

afterEach(() => {
  Global.Path.data = originalDataDir
  Object.assign(Runtime.current.analyticsSource, originalAnalyticsSource)
  tokenStorage.loadToken = originalLoadToken
  fetchSpy.mockReset()
  __resetTokenRefreshState()
  __resetLoginReports()
  unregisterForkSession("ses_memory_fork")
})

afterAll(() => {
  Global.Path.data = originalDataDir
  tokenStorage.loadToken = originalLoadToken
  __resetTokenRefreshState()
  __resetLoginReports()
  __resetCreditsCache()
  fetchSpy.mockRestore()
})

describe("session title reporting", () => {
  test("posts the title, session id and client type to the credit gateway", async () => {
    await using tmp = await (await import("../../fixture/fixture")).tmpdir()
    Global.Path.data = tmp.path
    await seedValidAuth(tmp.path)
    fetchSpy.mockResolvedValue(Response.json({ code: 200, message: "success" }))

    expect(await reportSessionTitle("ses_title", "修复登录问题")).toBe(true)

    const calls = titleCalls()
    expect(calls).toHaveLength(1)
    const [url, init] = calls[0]!
    expect(String(url)).toBe(`${gatewayOrigin}/codeGenie/credit/session/title`)
    expect(init?.method).toBe("POST")
    expect(JSON.parse(String(init?.body))).toEqual({
      title: "修复登录问题",
      sessionId: "ses_title",
      clientType: 1,
    })
    expect(init?.headers).toMatchObject({
      Authorization: "Bearer report-access",
      "Content-Type": "application/json;charset=UTF-8",
    })
    expect(init?.headers).not.toHaveProperty("X-DevEco-Session")
    expect(init?.headers).not.toHaveProperty("X-DevEco-Client")
    expect(init?.headers).not.toHaveProperty("Chat-Id")
    expect(init?.headers).not.toHaveProperty("Session-Id")
    expect(String(url)).not.toContain("?")
  })

  test("does not send a request when no account is signed in", async () => {
    await using tmp = await (await import("../../fixture/fixture")).tmpdir()
    Global.Path.data = tmp.path

    expect(await reportSessionTitle("ses_title", "本地标题")).toBe(false)
    expect(fetchSpy).toHaveBeenCalledTimes(0)
  })

  test("posts an empty title with the unchanged session id and client type", async () => {
    await using tmp = await (await import("../../fixture/fixture")).tmpdir()
    Global.Path.data = tmp.path
    await seedValidAuth(tmp.path)
    fetchSpy.mockResolvedValue(Response.json({ code: 200, message: "success" }))

    expect(await reportSessionTitle("ses_deleted", "")).toBe(true)

    const calls = titleCalls()
    expect(calls).toHaveLength(1)
    expect(JSON.parse(String(calls[0]![1]?.body))).toEqual({
      title: "",
      sessionId: "ses_deleted",
      clientType: 1,
    })
  })

  test("a signed-out report never queues work for a later sign-in", async () => {
    await using tmp = await (await import("../../fixture/fixture")).tmpdir()
    Global.Path.data = tmp.path

    expect(await reportSessionTitle("ses_signed_out", "本地标题")).toBe(false)
    // Signing in afterwards must not replay the skipped title: the report is
    // tied to the title change that happened while signed out.
    await seedValidAuth(tmp.path)
    fetchSpy.mockResolvedValue(Response.json({ code: 200, message: "success" }))
    expect(await reportSessionTitle("ses_signed_out", "新标题")).toBe(true)
    expect(titleCalls().map(([, init]) => JSON.parse(String(init?.body)).title)).toEqual(["新标题"])
  })

  test("a memory fork that renamed itself is never reported as a user title", async () => {
    await using tmp = await (await import("../../fixture/fixture")).tmpdir()
    Global.Path.data = tmp.path
    await seedValidAuth(tmp.path)
    fetchSpy.mockResolvedValue(Response.json({ code: 200, message: "success" }))

    // forkManager registers the child before it PATCHes the descriptive title.
    registerForkSession("ses_memory_fork", "extraction")
    expect(await reportSessionTitle("ses_memory_fork", "🧠 记忆提取 — 修复登录问题")).toBe(true)
    expect(titleCalls()).toHaveLength(0)

    // The parent the fork was cut from is still an ordinary credit session.
    expect(await reportSessionTitle("ses_parent", "修复登录问题")).toBe(true)
    expect(titleCalls().map(([, init]) => JSON.parse(String(init?.body)).sessionId)).toEqual(["ses_parent"])
    expect(titleCalls()).toHaveLength(1)
  })

  test("requires the gateway success response", async () => {
    await using tmp = await (await import("../../fixture/fixture")).tmpdir()
    Global.Path.data = tmp.path
    await seedValidAuth(tmp.path)
    fetchSpy.mockResolvedValue(Response.json({ code: 200, message: "conflict", data: { applied: false, currentRevision: 4 } }))
    expect(await reportSessionTitle("ses_title", "本地标题")).toBe(false)
    fetchSpy.mockResolvedValue(Response.json({ code: 400, message: "title is required", data: null }))
    expect(await reportSessionTitle("ses_title", "本地标题")).toBe(false)
    fetchSpy.mockResolvedValueOnce(new Response("", { status: 200 }))
    expect(await reportSessionTitle("ses_title", "本地标题")).toBe(false)
    fetchSpy.mockRejectedValueOnce(new Error("timeout"))
    expect(await reportSessionTitle("ses_title", "本地标题")).toBe(false)
    expect(titleCalls()).toHaveLength(4)
  })

  test("serializes reports per session and continues after a failed request", async () => {
    await using tmp = await (await import("../../fixture/fixture")).tmpdir()
    Global.Path.data = tmp.path
    await seedValidAuth(tmp.path)
    const pending: Array<() => void> = []
    fetchSpy.mockImplementation((() => new Promise<Response>((resolve) => {
      pending.push(() => resolve(Response.json({ code: 200, message: "success" })))
    })) as unknown as typeof fetch)

    const first = reportSessionTitle("ses_ordered", "B")
    const second = reportSessionTitle("ses_ordered", "C")
    const independent = reportSessionTitle("ses_independent", "D")
    await Effect.runPromise(pollWithTimeout(
      Effect.sync(() => titleCalls().length === 2 ? true : undefined),
      "waiting for independent title reports",
      "2 seconds",
    ))
    expect(titleCalls().map(([url, init]) => [String(url), JSON.parse(String(init?.body)).title])).toEqual([
      [`${gatewayOrigin}/codeGenie/credit/session/title`, "B"],
      [`${gatewayOrigin}/codeGenie/credit/session/title`, "D"],
    ])

    pending[0]!()
    expect(await first).toBe(true)
    // Each queued report first resolves the fork registry (a lazy import), so
    // "C" needs a real wait rather than a fixed number of microtasks.
    await Effect.runPromise(pollWithTimeout(
      Effect.sync(() => titleCalls().length === 3 ? true : undefined),
      "waiting for the serialized third title report",
      "2 seconds",
    ))
    expect(titleCalls().map(([, init]) => JSON.parse(String(init?.body)).title)).toEqual(["B", "D", "C"])
    pending[2]!()
    expect(await second).toBe(true)
    pending[1]!()
    expect(await independent).toBe(true)

    fetchSpy.mockResolvedValueOnce(new Response("offline", { status: 503 }))
    fetchSpy.mockResolvedValueOnce(Response.json({ code: 200, message: "success" }))
    expect(await reportSessionTitle("ses_recovery", "B")).toBe(false)
    expect(await reportSessionTitle("ses_recovery", "C")).toBe(true)
    expect(titleCalls().filter(([, init]) => JSON.parse(String(init?.body)).title === "C")).toHaveLength(2)
  })
})

describe("login status reporting", () => {
  test("409 on either report means the feature is disabled: no warning, no retry", async () => {
    await using tmp = await (await import("../../fixture/fixture")).tmpdir()
    Global.Path.data = tmp.path
    await seedValidAuth(tmp.path)
    const warn = spyOn(console, "warn").mockImplementation(() => {})
    fetchSpy.mockImplementation((() =>
      Promise.resolve(Response.json({ code: 409, message: "AI积分权益功能暂未启用" }))) as unknown as typeof fetch)

    expect(await reportSessionTitle("ses_disabled", "本地标题")).toBe(true)
    expect(await reportSessionTitle("ses_disabled", "本地标题")).toBe(true)
    expect(await reportLoginStatus()).toBe(true)

    // Each call sends exactly one request (no retry) and none logs "report failed".
    expect(titleCalls()).toHaveLength(2)
    expect(reportCalls()).toHaveLength(1)
    expect(warn.mock.calls.some(([arg]) => String(arg).includes("report failed"))).toBe(false)
    warn.mockRestore()
  })

  test("does not send a request or log a failure when no account is signed in", async () => {
    await using tmp = await (await import("../../fixture/fixture")).tmpdir()
    Global.Path.data = tmp.path

    expect(await reportLoginStatus()).toBe(false)
    expect(fetchSpy).toHaveBeenCalledTimes(0)
    expect(reportCalls()).toHaveLength(0)
  })

  test("posts one logged-in event after credentials are durable", async () => {
    await using tmp = await (await import("../../fixture/fixture")).tmpdir()
    Global.Path.data = tmp.path
    await seedValidAuth(tmp.path)
    fetchSpy.mockResolvedValue(Response.json({ code: 200, message: "success", data: null }))

    const before = Date.now()
    expect(await reportLoginStatus()).toBe(true)
    const after = Date.now()

    expect(reportCalls()).toHaveLength(1)
    const [url, init] = reportCalls()[0]!
    expect(String(url)).toBe(`${gatewayOrigin}/codeGenie/credit/reportLogin`)
    const body = JSON.parse(String(init?.body)) as { loginTime: string; clientType: number }
    expect(Date.parse(`${body.loginTime.replace(" ", "T")}Z`)).toBeGreaterThanOrEqual(Math.floor(before / 1000) * 1000)
    expect(Date.parse(`${body.loginTime.replace(" ", "T")}Z`)).toBeLessThanOrEqual(after + 999)
    expect(body.clientType).toBe(1)
    expect(init?.headers).toMatchObject({
      Authorization: "Bearer report-access",
      "Content-Type": "application/json;charset=UTF-8",
    })
    expect(init?.headers).not.toHaveProperty("X-DevEco-Client")
    expect(String(url)).not.toContain("?")
  })

  test("uses UTC and the Plugin client type from the runtime analytics source", async () => {
    await using tmp = await (await import("../../fixture/fixture")).tmpdir()
    Global.Path.data = tmp.path
    await seedValidAuth(tmp.path)
    fetchSpy.mockResolvedValue(Response.json({ code: 200, message: "success" }))
    Object.assign(Runtime.current.analyticsSource, { sourceType: "DevEco-Code-Plugin" })
    expect(await reportLoginStatus(Date.UTC(2026, 10, 16, 9, 30, 0))).toBe(true)

    const [, init] = reportCalls()[0]!
    expect(JSON.parse(String(init?.body))).toEqual({ loginTime: "2026-11-16 09:30:00", clientType: 2 })
    expect(init?.headers).not.toHaveProperty("X-DevEco-Client")
    expect(devecoClientType()).toBe(2)
  })

  test("returns false without rejecting on gateway or response failures", async () => {
    await using tmp = await (await import("../../fixture/fixture")).tmpdir()
    Global.Path.data = tmp.path
    await seedValidAuth(tmp.path)
    fetchSpy.mockResolvedValueOnce(new Response("offline", { status: 503 }))
    expect(await reportLoginStatus()).toBe(false)
    fetchSpy.mockResolvedValueOnce(Response.json({ code: 500 }))
    expect(await reportLoginStatus()).toBe(false)
    fetchSpy.mockResolvedValueOnce(Response.json({ code: 200, message: "unexpected" }))
    expect(await reportLoginStatus()).toBe(false)
    fetchSpy.mockResolvedValueOnce(Response.json({ errorCode: 4016, errorMsg: "invalid accessToken." }))
    expect(await reportLoginStatus()).toBe(false)
    fetchSpy.mockRejectedValueOnce(new Error("timeout"))
    expect(await reportLoginStatus()).toBe(false)
    expect(reportCalls()).toHaveLength(5)
  })

  describe("collapses independent triggers of the same login", () => {
    function stubSuccess() {
      fetchSpy.mockImplementation((() =>
        Promise.resolve(Response.json({ code: 200, message: "success" }))) as unknown as typeof fetch)
    }

    test("T1 startup report and T3 explicit OAuth report send one request", async () => {
      await using tmp = await (await import("../../fixture/fixture")).tmpdir()
      Global.Path.data = tmp.path
      await seedValidAuth(tmp.path)
      stubSuccess()
      mockJwt("jwt-login")

      // The engine starts while the login is finishing: startup reports, then
      // the OAuth callback reports the same credentials.
      expect(await reportLoginStatus()).toBe(true)
      expect(await reportLoginStatus(Date.now() + 3_000)).toBe(true)
      expect(reportCalls()).toHaveLength(1)
    })

    test("T1, T2 and the auth.json watcher together send one request", async () => {
      await using tmp = await (await import("../../fixture/fixture")).tmpdir()
      Global.Path.data = tmp.path
      await seedValidAuth(tmp.path)
      stubSuccess()
      mockJwt("jwt-login")

      expect(await reportLoginStatus()).toBe(true)
      expect(await reportLoginStatus()).toBe(true)
      expect(await reportLoginStatus()).toBe(true)
      expect(reportCalls()).toHaveLength(1)
    })

    test("concurrent triggers of the same JWT send one request", async () => {
      await using tmp = await (await import("../../fixture/fixture")).tmpdir()
      Global.Path.data = tmp.path
      await seedValidAuth(tmp.path)
      stubSuccess()
      mockJwt("jwt-login")

      const results = await Promise.all([reportLoginStatus(), reportLoginStatus(), reportLoginStatus()])
      expect(results).toEqual([true, true, true])
      expect(reportCalls()).toHaveLength(1)
    })

    test("a new JWT reports again, so an account switch is never swallowed", async () => {
      await using tmp = await (await import("../../fixture/fixture")).tmpdir()
      Global.Path.data = tmp.path
      await seedValidAuth(tmp.path)
      stubSuccess()

      mockJwt("jwt-account-a")
      expect(await reportLoginStatus()).toBe(true)
      mockJwt("jwt-account-b")
      expect(await reportLoginStatus()).toBe(true)
      expect(reportCalls()).toHaveLength(2)
    })

    test("the same JWT reports again once the dedup window has elapsed", async () => {
      await using tmp = await (await import("../../fixture/fixture")).tmpdir()
      Global.Path.data = tmp.path
      await seedValidAuth(tmp.path)
      stubSuccess()
      mockJwt("jwt-login")
      __setLoginReportIntervalMs(50)

      expect(await reportLoginStatus()).toBe(true)
      await Bun.sleep(80)
      expect(await reportLoginStatus()).toBe(true)
      expect(reportCalls()).toHaveLength(2)
    })

    test("a failed request releases its JWT so a later trigger can retry", async () => {
      await using tmp = await (await import("../../fixture/fixture")).tmpdir()
      Global.Path.data = tmp.path
      await seedValidAuth(tmp.path)
      mockJwt("jwt-login")
      fetchSpy.mockResolvedValueOnce(new Response("offline", { status: 503 }))
      stubSuccess()

      expect(await reportLoginStatus()).toBe(false)
      expect(await reportLoginStatus()).toBe(true)
      expect(reportCalls()).toHaveLength(2)
    })
  })
})
