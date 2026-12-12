import { afterAll, afterEach, describe, expect, spyOn, test } from "bun:test"
import { Global } from "@opencode-ai/core/global"
import { LocalCrypto } from "@/security/local-crypto"
import { __resetCreditsCache, fetchCredits, fetchQuota, parseCredits } from "@/stats/stats"
import { gatewayOrigin } from "@/plugin/deveco/types"
import { __resetClientLanguage, reportClientLanguage } from "@/plugin/deveco/client-language"

const originalDataDir = Global.Path.data
const fetchSpy = spyOn(globalThis, "fetch")

const GATEWAY_CREDITS_URL = `${gatewayOrigin}/codeGenie/credit/query`

function jsonResponse(body: unknown, init?: ResponseInit) {
  return new Response(JSON.stringify(body), { status: 200, headers: { "content-type": "application/json" }, ...init })
}

/** Seed a non-expired deveco OAuth entry so ensureValidToken() returns a token. */
async function seedValidAuth(dir: string, access = "test-access") {
  const encrypted = LocalCrypto.encryptAuthData({
    deveco: { type: "oauth", access, refresh: "test-refresh", expires: Date.now() + 3_600_000 },
  })
  await Bun.write(`${dir}/auth.json`, JSON.stringify(encrypted, null, 2))
}

function gatewayCalls() {
  return fetchSpy.mock.calls.filter(([url]) => String(url) === GATEWAY_CREDITS_URL)
}

function lastGatewayCall() {
  const call = gatewayCalls().at(-1)
  if (!call) throw new Error("gateway fetch was not called")
  return { url: String(call[0]), init: (call[1] ?? {}) as { headers?: Record<string, string>; body?: string } }
}

function creditsBody(balance = "12.30", used = "5.66", total = "18.00") {
  return {
    code: 200,
    message: "success",
    data: {
      availableCredit: balance,
      totalUsedCredit: used,
      totalGrantedCredit: total,
      accountType: "INDIVIDUAL",
      asOf: "2026-11-16 09:30:00",
    },
  }
}

afterEach(() => {
  Global.Path.data = originalDataDir
  fetchSpy.mockReset()
  __resetCreditsCache()
  __resetClientLanguage()
})

afterAll(() => {
  fetchSpy.mockRestore()
})

describe("parseCredits — 网关响应到积分状态机", () => {
  const okBody = (balance = "12.30", used = "5.66", total = "18.00") => creditsBody(balance, used, total)

  test("成功响应映射为 ok：字符串数值转换、asOf 大写/小写兼容、可选字段缺失不伪造", () => {
    expect(parseCredits(200, okBody())).toEqual({
      status: "ok",
      balance: 12.3,
      used: 5.66,
      total: 18,
      precision: 2,
      updatedAt: "2026-11-16 09:30:00",
    })
    // 旧版小写 asof 仍兼容，不再静默丢失时间戳
    const legacy = okBody()
    const data = legacy.data as { asOf?: string; asof?: string }
    data.asof = data.asOf
    delete data.asOf
    expect(parseCredits(200, legacy).updatedAt).toBe("2026-11-16 09:30:00")
    // 可选用量字段缺失或非法时忽略，不伪造、不回退 Token；余额允许透支为负
    const noUsage = okBody()
    delete (noUsage.data as { totalUsedCredit?: string }).totalUsedCredit
    delete (noUsage.data as { totalGrantedCredit?: string }).totalGrantedCredit
    expect(parseCredits(200, noUsage)).toEqual({ status: "ok", balance: 12.3, precision: 2, updatedAt: "2026-11-16 09:30:00" })
    expect(parseCredits(200, okBody("3", "invalid", "-2"))).toEqual({ status: "ok", balance: 3, precision: 2, updatedAt: "2026-11-16 09:30:00" })
    expect(parseCredits(200, okBody("-1"))).toMatchObject({ status: "ok", balance: -1 })
  })

  test("余额缺失或非有限数字时拒绝渲染；asOf 非字符串时不携带 updatedAt", () => {
    expect(parseCredits(200, { ...okBody(), data: null })).toEqual({ status: "unavailable" })
    expect(parseCredits(200, okBody("NaN"))).toEqual({ status: "unavailable" })
    expect(parseCredits(200, okBody("Infinity"))).toEqual({ status: "unavailable" })
    const badAsOf = okBody()
    ;(badAsOf.data as { asOf: unknown }).asOf = 1763088600000
    expect(parseCredits(200, badAsOf).updatedAt).toBeUndefined()
  })

  test("HTTP 200 下的业务状态：403 按零余额展示，409 关闭、401/网关鉴权、其余失败透传 message", () => {
    expect(parseCredits(200, { code: 409, message: "AI积分权益功能暂未启用" })).toEqual({ status: "disabled" })
    for (const body of [
      { code: 401, message: "登录失效，请重新登录" },
      { errorCode: 4016, errorMsg: "invalid accessToken." },
      { errorCode: 5002, errorMsg: "Request parameter error. authorization is null." },
    ]) {
      expect(parseCredits(200, body)).toEqual({ status: "unauthenticated" })
    }
    // 403 准入失败（余额不足 / 未开通 / 黑名单）统一按积分耗尽处理，不再展示云端报错
    for (const message of [
      "当前账号尚未开通AI积分权益或已注销，请先领取积分或联系管理员",
      "当前账号的AI积分权益不可用，请联系管理员处理",
      "您的AI积分余额不足，请领取积分或联系管理员后再试",
    ]) {
      expect(parseCredits(200, { code: 403, message, data: null })).toEqual({
        status: "ok",
        balance: 0,
        precision: 2,
      })
    }
    // 503 稍后重试 / 其他业务码：原样保留 message，不压成无信息的 unavailable
    for (const [code, message] of [
      [503, "AI积分权益服务暂不可用，请稍后重试"],
      [88900217, "account locked"],
      [0, ""],
    ] as const) {
      expect(parseCredits(200, { code, message, data: null })).toEqual(
        message ? { status: "unavailable", message } : { status: "unavailable" },
      )
    }
  })

  test("message 非字符串或为空时不携带，避免渲染空白", () => {
    for (const message of [123, "   ", undefined]) {
      expect(parseCredits(200, { code: 500, message })).toEqual({ status: "unavailable" })
    }
  })

  test("非 200 先读 body 再按状态兜底：鉴权体映射登录态，业务体透传 message，非 JSON 才是纯 unavailable", () => {
    // 网关鉴权失败走网关自己的 HTTP 状态（通常 401），body 是 errorCode 契约
    expect(parseCredits(401, { errorCode: 4016, errorMsg: "invalid accessToken." })).toEqual({ status: "unauthenticated" })
    expect(parseCredits(401, { errorCode: 5002 })).toEqual({ status: "unauthenticated" })
    expect(parseCredits(401, { code: 401 })).toEqual({ status: "unauthenticated" })
    // HTTP 401 不等于登录失效：只有 body 里的鉴权契约才算；其他业务码保持 unavailable 并透传文案
    expect(parseCredits(401, { code: 500, message: "rate limited" })).toEqual({ status: "unavailable", message: "rate limited" })
    expect(parseCredits(401, { code: 500 })).toEqual({ status: "unavailable" })
    // 当前环境实测：积分路由不可达时网关在边缘以 HTTP 401 + code=124002 拒绝（旧额度路由对同一 token 返回 errorCode 4016），
    // 按"接口未部署"处理，让 /usage 回退旧 Token 窗口而不是显示空额度区
    expect(parseCredits(401, { code: 124002, message: "用户修改的审核状态非法" })).toEqual({ status: "not_deployed" })
    expect(parseCredits(200, { code: 124002, message: "用户修改的审核状态非法" })).toEqual({
      status: "unavailable",
      message: "用户修改的审核状态非法",
    })
    // 中控业务错误理论上 HTTP 200，但网关可能透传非 200；403 仍按零余额展示
    expect(parseCredits(403, { code: 403, message: "当前账号尚未开通AI积分权益" })).toEqual({
      status: "ok",
      balance: 0,
      precision: 2,
    })
    expect(parseCredits(503, { code: 503, message: "AI积分权益服务暂不可用，请稍后重试" })).toEqual({
      status: "unavailable",
      message: "AI积分权益服务暂不可用，请稍后重试",
    })
    // 契约：CreditDisabled 的 HTTP 状态仍为 200；非 200 + 409 视为普通失败，不回退旧窗口
    expect(parseCredits(500, { code: 409, message: "AI积分权益功能暂未启用" })).toEqual({
      status: "unavailable",
      message: "AI积分权益功能暂未启用",
    })
    // HTML 错误页、空 body、纯文本、空白 message 都是无信息的 unavailable
    for (const body of ["<html>gateway</html>", null, undefined, "html", { message: "   " }]) {
      expect(parseCredits(500, body)).toEqual({ status: "unavailable" })
    }
  })

  test("404/501 视为云侧未部署", () => {
    expect(parseCredits(404, undefined)).toEqual({ status: "not_deployed" })
    expect(parseCredits(501, undefined)).toEqual({ status: "not_deployed" })
  })
})

describe("fetchCredits — 鉴权、缓存与降级", () => {
  async function withAuth(access = "test-access") {
    const tmp = await (await import("../fixture/fixture")).tmpdir()
    Global.Path.data = tmp.path
    await seedValidAuth(tmp.path, access)
    return tmp
  }

  test("未登录时返回 unauthenticated 且不发请求", async () => {
    await using tmp = await (await import("../fixture/fixture")).tmpdir()
    Global.Path.data = tmp.path

    const credits = await fetchCredits()

    expect(credits).toEqual({ status: "unauthenticated" })
    expect(gatewayCalls()).toHaveLength(0)
  })

  test("正常响应返回 ok，请求带鉴权与 lang 头、不带请求体和自定义客户端头；切换语言无需重启", async () => {
    await using tmp = await withAuth()
    fetchSpy.mockResolvedValue(jsonResponse(creditsBody()))

    expect(await fetchCredits()).toEqual({ status: "ok", balance: 12.3, used: 5.66, total: 18, precision: 2, updatedAt: "2026-11-16 09:30:00" })
    const { url, init } = lastGatewayCall()
    expect(url).toBe(GATEWAY_CREDITS_URL)
    expect(init.headers?.Authorization).toBe("Bearer test-access")
    expect(init.headers?.["User-Agent"]).toBeTruthy()
    expect(init.body).toBeUndefined()
    expect(init.headers).not.toHaveProperty("X-DevEco-Client")
    expect(init.headers?.["Content-Type"]).toBe("application/json;charset=UTF-8")
    expect(init.headers?.lang).toBe("en")
    expect(url).not.toContain("?")

    reportClientLanguage("zh-CN")
    __resetCreditsCache()
    await fetchCredits()
    expect(lastGatewayCall().init.headers?.lang).toBe("cn")
  })

  test("TTL 内走缓存；ok 与 not_deployed 都进缓存，旧云侧不重复探测", async () => {
    await using tmp = await withAuth()
    fetchSpy.mockResolvedValue(jsonResponse(creditsBody("42", "0", "42")))
    expect((await fetchCredits()).balance).toBe(42)
    expect((await fetchCredits()).balance).toBe(42)
    expect(gatewayCalls()).toHaveLength(1)

    __resetCreditsCache()
    fetchSpy.mockResolvedValue(new Response("not found", { status: 404 }))
    expect(await fetchCredits()).toEqual({ status: "not_deployed" })
    expect(await fetchCredits()).toEqual({ status: "not_deployed" })
    expect(gatewayCalls()).toHaveLength(2)
  })

  test("缓存与在途请求都按 token 隔离：换号后不显示前一账号余额，在途窗口内换号会发起自己的请求", async () => {
    await using tmp = await withAuth("account-a-token")
    fetchSpy.mockResolvedValue(jsonResponse(creditsBody("100", "0", "100")))
    expect((await fetchCredits()).balance).toBe(100)

    await seedValidAuth(tmp.path, "account-b-token")
    fetchSpy.mockResolvedValue(jsonResponse(creditsBody("200", "0", "200")))
    expect((await fetchCredits()).balance).toBe(200)
    expect(gatewayCalls()).toHaveLength(2)
    expect((gatewayCalls()[1]![1] as { headers?: Record<string, string> }).headers?.Authorization).toBe("Bearer account-b-token")

    __resetCreditsCache()
    const pending: Array<(body: unknown) => void> = []
    fetchSpy.mockImplementation((() => new Promise<Response>((resolve) => pending.push((body) => resolve(jsonResponse(body))))) as unknown as typeof fetch)
    const accountA = fetchCredits()
    await Bun.sleep(1)
    await seedValidAuth(tmp.path, "account-c-token")
    const accountB = fetchCredits()
    await Bun.sleep(1)
    pending[0]!(creditsBody("111", "0", "111"))
    pending[1]!(creditsBody("222", "0", "222"))
    expect((await accountA).balance).toBe(111)
    expect((await accountB).balance).toBe(222)
    const authHeaders = gatewayCalls().slice(2).map((call) => (call[1] as { headers?: Record<string, string> }).headers?.Authorization)
    // 第一个在途请求用的是上一步换到的 account-b-token，第二个是 account-c-token
    expect(authHeaders).toEqual(["Bearer account-b-token", "Bearer account-c-token"])
  })

  test("并发调用共享同一个在途请求", async () => {
    await using tmp = await withAuth()
    let resolveFetch!: (body: unknown) => void
    let signalStarted!: () => void
    const started = new Promise<void>((resolve) => (signalStarted = resolve))
    fetchSpy.mockImplementation((() => {
      signalStarted()
      return new Promise<Response>((resolve) => {
        resolveFetch = (body) => resolve(jsonResponse(body))
      })
    }) as unknown as typeof fetch)

    const first = fetchCredits()
    const second = fetchCredits()
    // Wait for the request to actually start (both callers finish their async
    // token read first), then release the response.
    await started
    await Bun.sleep(1)
    resolveFetch(creditsBody("5", "0", "5"))

    expect((await first).balance).toBe(5)
    expect((await second).balance).toBe(5)
    expect(gatewayCalls()).toHaveLength(1)
  })

  test("非 200 / HTML / 网络异常都降级为 unavailable 且不进缓存，下次调用会重试", async () => {
    await using tmp = await withAuth()
    fetchSpy
      .mockResolvedValueOnce(new Response("boom", { status: 503 }))
      .mockResolvedValueOnce(new Response("<html>blocked</html>", { status: 200, headers: { "content-type": "text/html" } }))
      .mockRejectedValueOnce(new Error("Request timeout"))
      .mockResolvedValueOnce(jsonResponse(creditsBody("9", "0", "9")))

    expect(await fetchCredits()).toEqual({ status: "unavailable" })
    expect(await fetchCredits()).toEqual({ status: "unavailable" })
    expect(await fetchCredits()).toEqual({ status: "unavailable" })
    expect((await fetchCredits()).balance).toBe(9)
    expect(gatewayCalls()).toHaveLength(4)
  })
})

describe("fetchQuota — 积分优先，409 时回退旧额度窗口", () => {
  const legacyWindows = {
    code: 0,
    data: {
      userHourly: { enabled: true, periodHours: 1, nextResetTime: "2026-11-30 10:00:00", usage: { x: { total: 10, used: 4, remaining: 6 } } },
      userMonthly: { enabled: true, nextResetTime: "2026-12-01 00:00:00", usage: { x: { total: 100, used: 50, remaining: 50 } } },
    },
  }

  test("已登录时只请求积分接口，不请求已下线的 queryUsageQuota", async () => {
    await using tmp = await (await import("../fixture/fixture")).tmpdir()
    Global.Path.data = tmp.path
    await seedValidAuth(tmp.path)
    fetchSpy.mockImplementation((async (input: RequestInfo | URL) => {
      if (String(input).endsWith("/codeGenie/credit/query")) return jsonResponse(creditsBody())
      throw new Error(`unexpected request: ${String(input)}`)
    }) as unknown as typeof fetch)

    const quota = await fetchQuota()

    expect(quota).toEqual({
      credits: expect.objectContaining({ status: "ok", balance: 12.3, used: 5.66, total: 18 }),
    })
    const urls = fetchSpy.mock.calls.map(([url]) => String(url))
    expect(urls.filter((url) => url.includes("/codeGenie/credit/query"))).toHaveLength(1)
    expect(urls.some((url) => url.includes("queryUsageQuota"))).toBe(false)
  })

  test("409 表示权益开关关闭：回退请求旧额度窗口并返回 token 用量", async () => {
    await using tmp = await (await import("../fixture/fixture")).tmpdir()
    Global.Path.data = tmp.path
    await seedValidAuth(tmp.path)
    fetchSpy.mockImplementation((async (input: RequestInfo | URL) => {
      if (String(input).endsWith("/codeGenie/credit/query")) return jsonResponse({ code: 409, message: "AI积分权益功能暂未启用" })
      if (String(input).endsWith("/sse/codeGenie/queryUsageQuota")) return jsonResponse(legacyWindows)
      throw new Error(`unexpected request: ${String(input)}`)
    }) as unknown as typeof fetch)

    const quota = await fetchQuota()

    expect(quota.credits).toEqual({ status: "disabled" })
    expect(quota.hourly).toEqual({ enabled: true, periodHours: 1, nextResetTime: "2026-11-30 10:00:00", total: 10, used: 4, remaining: 6 })
    expect(quota.monthly).toEqual({ enabled: true, periodHours: undefined, nextResetTime: "2026-12-01 00:00:00", total: 100, used: 50, remaining: 50 })
    // Exactly one legacy call, and only after the credit answer.
    const urls = fetchSpy.mock.calls.map(([url]) => String(url))
    expect(urls.filter((url) => url.includes("queryUsageQuota"))).toHaveLength(1)
    expect(urls.indexOf(urls.find((url) => url.includes("/codeGenie/credit/query"))!)).toBeLessThan(
      urls.indexOf(urls.find((url) => url.includes("queryUsageQuota"))!),
    )
  })

  test("409 回退的旧额度窗口请求也跟随客户端语言", async () => {
    await using tmp = await (await import("../fixture/fixture")).tmpdir()
    Global.Path.data = tmp.path
    await seedValidAuth(tmp.path)
    fetchSpy.mockImplementation((async (input: RequestInfo | URL) => {
      if (String(input).endsWith("/codeGenie/credit/query")) return jsonResponse({ code: 409, message: "AI积分权益功能暂未启用" })
      if (String(input).endsWith("/sse/codeGenie/queryUsageQuota")) return jsonResponse(legacyWindows)
      throw new Error(`unexpected request: ${String(input)}`)
    }) as unknown as typeof fetch)
    reportClientLanguage("zh")

    await fetchQuota()

    const legacy = fetchSpy.mock.calls.find(([url]) => String(url).includes("queryUsageQuota"))
    const init = (legacy![1] ?? {}) as { headers?: Record<string, string> }
    expect(init.headers?.lang).toBe("cn")
  })

  test("409 结果进缓存，TTL 内不重复请求积分和旧窗口", async () => {
    await using tmp = await (await import("../fixture/fixture")).tmpdir()
    Global.Path.data = tmp.path
    await seedValidAuth(tmp.path)
    fetchSpy.mockImplementation((async (input: RequestInfo | URL) => {
      if (String(input).endsWith("/codeGenie/credit/query")) return jsonResponse({ code: 409, message: "disabled" })
      if (String(input).endsWith("/sse/codeGenie/queryUsageQuota")) return jsonResponse(legacyWindows)
      throw new Error(`unexpected request: ${String(input)}`)
    }) as unknown as typeof fetch)

    await fetchQuota()
    await fetchQuota()

    const urls = fetchSpy.mock.calls.map(([url]) => String(url))
    expect(urls.filter((url) => url.includes("/codeGenie/credit/query"))).toHaveLength(1)
    expect(urls.filter((url) => url.includes("queryUsageQuota"))).toHaveLength(2)
  })

  test("409 但旧窗口请求失败时只返回 disabled，不抛错", async () => {
    await using tmp = await (await import("../fixture/fixture")).tmpdir()
    Global.Path.data = tmp.path
    await seedValidAuth(tmp.path)
    fetchSpy.mockImplementation((async (input: RequestInfo | URL) => {
      if (String(input).endsWith("/codeGenie/credit/query")) return jsonResponse({ code: 409, message: "disabled" })
      throw new Error("legacy quota endpoint is gone")
    }) as unknown as typeof fetch)

    const quota = await fetchQuota()

    expect(quota).toEqual({ credits: { status: "disabled" } })
  })

  test("未登录时不发任何请求", async () => {
    await using tmp = await (await import("../fixture/fixture")).tmpdir()
    Global.Path.data = tmp.path

    const quota = await fetchQuota()

    expect(quota).toEqual({ credits: { status: "unauthenticated" } })
    expect(fetchSpy).not.toHaveBeenCalled()
  })

  test("积分不可用时不附带任何额度窗口，也不请求旧接口", async () => {
    await using tmp = await (await import("../fixture/fixture")).tmpdir()
    Global.Path.data = tmp.path
    await seedValidAuth(tmp.path)
    fetchSpy.mockImplementation((async (input: RequestInfo | URL) => {
      if (String(input).endsWith("/codeGenie/credit/query")) {
        return new Response(JSON.stringify({ code: 500 }), { status: 500, headers: { "content-type": "application/json" } })
      }
      throw new Error(`unexpected request: ${String(input)}`)
    }) as unknown as typeof fetch)
    __resetCreditsCache()

    const quota = await fetchQuota()

    expect(quota).toEqual({ credits: { status: "unavailable" } })
    expect(fetchSpy.mock.calls.some(([url]) => String(url).includes("queryUsageQuota"))).toBe(false)
  })

  test("积分路由未部署（404/501，或当前环境的 401+124002）时回退旧额度窗口，与 409 行为一致", async () => {
    for (const [status, body] of [
      [404, undefined],
      [501, undefined],
      [401, { code: 124002, message: "用户修改的审核状态非法" }],
    ] as const) {
      await using tmp = await (await import("../fixture/fixture")).tmpdir()
      Global.Path.data = tmp.path
      await seedValidAuth(tmp.path)
      fetchSpy.mockReset()
      fetchSpy.mockImplementation((async (input: RequestInfo | URL) => {
        const url = String(input)
        if (url.endsWith("/codeGenie/credit/query")) {
          return new Response(body ? JSON.stringify(body) : "not found", { status, headers: { "content-type": "application/json" } })
        }
        if (url.includes("/sse/codeGenie/queryUsageQuota")) {
          return Response.json({ data: { userMonthly: { enabled: true, usage: { default: { total: 100, used: 50, remaining: 50 } } } } })
        }
        throw new Error(`unexpected request: ${url}`)
      }) as unknown as typeof fetch)
      __resetCreditsCache()

      const quota = await fetchQuota()

      expect(quota.credits).toEqual({ status: "not_deployed" })
      expect(quota.monthly).toMatchObject({ enabled: true, total: 100, used: 50 })
      expect(fetchSpy.mock.calls.filter(([url]) => String(url).includes("queryUsageQuota"))).toHaveLength(1)
    }
  })

  test("非 200 网关错误体的 message 透传到 /stats/quota", async () => {
    await using tmp = await (await import("../fixture/fixture")).tmpdir()
    Global.Path.data = tmp.path
    await seedValidAuth(tmp.path)
    fetchSpy.mockImplementation((async (input: RequestInfo | URL) => {
      if (String(input).endsWith("/codeGenie/credit/query")) {
        return new Response(JSON.stringify({ errorCode: 4016, errorMsg: "invalid accessToken." }), {
          status: 401,
          headers: { "content-type": "application/json" },
        })
      }
      throw new Error(`unexpected request: ${String(input)}`)
    }) as unknown as typeof fetch)
    __resetCreditsCache()

    const quota = await fetchQuota()

    expect(quota).toEqual({ credits: { status: "unauthenticated" } })
    expect(fetchSpy.mock.calls.some(([url]) => String(url).includes("queryUsageQuota"))).toBe(false)
  })
})
