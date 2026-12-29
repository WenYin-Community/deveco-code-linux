import { afterAll, afterEach, beforeEach, expect, mock, spyOn, test } from "bun:test"
import { Effect } from "effect"
import fs from "fs"
import path from "path"
import { Global } from "@opencode-ai/core/global"
import { AnalyticsUploader, resolveAnalyticsAuth, toHuaweiTracePayload } from "@/plugin/analytics/uploader"
import {
  describeTraceResponse,
  parseTraceVerdict,
  retryDelayMs,
  sanitizeServerMessage,
} from "@/plugin/analytics/trace-response"
import { enqueuePendingEvent, getPendingEvents } from "@/plugin/analytics/storage"
import { readAnalyticsEnabled } from "@/plugin/analytics/enabled"
import { tmpdir } from "../../fixture/fixture"
import { pollWithTimeout } from "../../lib/effect"
import { ANALYTICS_ACTION } from "@/plugin/analytics/types"
import type { AnalyticsSubmission, QueuedAnalyticsSubmission } from "@/plugin/analytics/types"

const { devecoAuth, saveAuthToDisk } = await import("@/plugin/deveco")
const tokenRefresh = await import("@/plugin/deveco/token-refresh")

// This suite exercises real queue gates and uploads; opt out of the preload's
// worker-wide CI kill switch and restore it for subsequent suites.
const originalDisable = process.env.DEVECO_DISABLE_ANALYTICS
delete process.env.DEVECO_DISABLE_ANALYTICS

afterAll(() => {
  if (originalDisable === undefined) delete process.env.DEVECO_DISABLE_ANALYTICS
  else process.env.DEVECO_DISABLE_ANALYTICS = originalDisable
})

// flush() 的登录态守卫走 devecoAuth.isLoggedIn()，读的是 <Global.Path.config>/token.enc：TokenStorage 单例在
// 模块加载时按 Global.Path.config 定位文件，各用例把 Global.Path.data 指到临时目录隔离不了它。bun test 下
// test/preload.ts 会把 XDG_CONFIG_HOME 指到进程级临时目录，读不到开发者真实的 token.enc；这里仍然显式打桩，
// 是为了让「用例预期不依赖登录状态」由用例自己保证，而不是靠 preload 的副作用。默认按「未登录」；
// 需要已登录语义的用例改这个桩的返回值，并在 finally 里改回 false。
let isLoggedInSpy: ReturnType<typeof spyOn>

beforeEach(() => {
  isLoggedInSpy = spyOn(devecoAuth, "isLoggedIn").mockResolvedValue(false)
})

afterEach(() => {
  isLoggedInSpy.mockRestore()
})

test("Huawei trace omits the local queue uid from the request payload", () => {
  const queued: QueuedAnalyticsSubmission = {
    action: ANALYTICS_ACTION.AI_SESSION,
    uid: "record-uid",
    event: {
      sourceType: "DevEco-Code-Cli",
      sourceVersion: "1.2.3",
      pluginVersion: "",
      os_arch: "arm64",
      os_name: process.platform,
      os_version: "os-version",
      providerId: "openai",
      modelId: "model-1",
      sessionid: "session-1",
      messageId: "message-1",
      agentName: "build",
      taskType: "default",
      projectId: "550e8400-e29b-41d4-a716-446655440000",
      bundleName: "",
      modifiedFileCount: 0,
      totalAdditions: 0,
      totalDeletions: 0,
      operations: { builtinTools: [], mcpTools: [], skillTools: [], customTools: [], devecoCliCommands: [] },
      toolExecutions: [],
      totalElapsed: 10,
      firstResultElapsed: 5,
      workflow: "",
      isFirstBuildSuccess: null,
      isFinalBuildSuccess: null,
      uiVerificationModel: null,
      uiReconstructionScore: -1,
      inputTokens: 0,
      outputTokens: 0,
      cacheTokens: 0,
      firstBuildElapsed: null,
      finalBuildElapsed: null,
    },
  }

  const payload = toHuaweiTracePayload(queued, 123)
  expect(payload.action).toBe("DevEcoCodeSession")
  expect(payload.timestamp).toBe(123)
  // null values are replaced with the string "null" to survive platform-side
  // middleware that drops null-valued JSON keys
  const detail = JSON.parse(payload.detail)
  expect(detail.uiVerificationModel).toBe("null")
  expect(detail.isFirstBuildSuccess).toBe("null")
  expect(detail.firstBuildElapsed).toBe("null")
  expect(detail.providerId).toBe("openai")
  expect(detail.inputTokens).toBe(0)
  // The numeric -1 sentinel is a real value, not a null to localize: it must survive as-is.
  expect(detail.taskType).toBe("default")
  expect(detail.uiReconstructionScore).toBe(-1)
  expect(Object.keys(payload).sort()).toEqual(["action", "countryCode", "detail", "timestamp"])
  expect(payload.countryCode).toBe("CN")
})

test("code attribution sends the environment and session fields with the four final line totals", () => {
  const queued: QueuedAnalyticsSubmission = {
    action: ANALYTICS_ACTION.AI_CODE_ATTRIBUTION,
    uid: "record-uid",
    event: {
      sourceType: "DevEco-Code-Cli",
      sourceVersion: "1.2.3",
      pluginVersion: "",
      os_arch: "arm64",
      os_name: process.platform,
      os_version: "os-version",
      timestamp: 1_730_000_000_000,
      sessionid: "session-attribution",
      projectId: "550e8400-e29b-41d4-a716-446655440000",
      aiGeneratedLines: 3,
      humanGeneratedLines: 2,
      unknownGeneratedLines: 1,
      totalGeneratedLines: 6,
    },
  }

  const payload = toHuaweiTracePayload(queued, 123)
  expect(payload.action).toBe("DevEcoCodeAttribution")
  expect(JSON.parse(payload.detail)).toEqual(queued.event)
  expect(Object.keys(JSON.parse(payload.detail)).sort()).toEqual([
    "aiGeneratedLines",
    "humanGeneratedLines",
    "os_arch",
    "os_name",
    "os_version",
    "pluginVersion",
    "projectId",
    "sessionid",
    "sourceType",
    "sourceVersion",
    "timestamp",
    "totalGeneratedLines",
    "unknownGeneratedLines",
  ])
  expect(Object.keys(payload).sort()).toEqual(["action", "countryCode", "detail", "timestamp"])
  expect(payload.countryCode).toBe("CN")
})

test("expired access token uses the unified token refresh result without another disk write", async () => {
  const refreshToken = mock(async () => "new-access")
  const diagnostics: string[] = []

  const token = await resolveAnalyticsAuth({
    authInfo: { type: "oauth", access: "expired-access", expires: 100 },
    now: 101,
    refreshToken,
    diagnostic: async (message) => void diagnostics.push(message),
  })

  expect(token).toBe("new-access")
  expect(refreshToken).toHaveBeenCalledTimes(1)
  expect(diagnostics.join("\n")).not.toContain("expired-access")
  expect(diagnostics.join("\n")).not.toContain("new-access")
})

test("valid access token skips JWT refresh", async () => {
  const refreshToken = mock(async () => null)
  const token = await resolveAnalyticsAuth({
    authInfo: { type: "oauth", access: "current-access", expires: 102 },
    now: 101,
    refreshToken,
    diagnostic: async () => undefined,
  })

  expect(token).toBe("current-access")
  expect(refreshToken).toHaveBeenCalledTimes(0)
})

test("failed JWT refresh returns null without exposing credentials in diagnostics", async () => {
  const diagnostics: string[] = []
  const token = await resolveAnalyticsAuth({
    authInfo: { type: "oauth", access: "private-expired-access", expires: 100 },
    now: 101,
    refreshToken: async () => null,
    diagnostic: async (message) => void diagnostics.push(message),
  })

  expect(token).toBeNull()
  expect(diagnostics.join("\n")).toContain("JWT refresh failed")
  expect(diagnostics.join("\n")).not.toContain("private-expired-access")
})

test("diagnostic failures do not block JWT refresh", async () => {
  const token = await resolveAnalyticsAuth({
    authInfo: { type: "oauth", access: "expired-access", expires: 100 },
    now: 101,
    refreshToken: async () => "new-access",
    diagnostic: async () => {
      throw new Error("diagnostic unavailable")
    },
  })

  expect(token).toBe("new-access")
})

test("flush omits the authorization header when no access token is available", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path

  // 未登录用户的队列里有事件时，上传必须照常发出：只是不带 Authorization（与安装器同形态）。
  await enqueuePendingEvent({
    action: ANALYTICS_ACTION.AI_CODE_ATTRIBUTION,
    event: {
      projectId: "550e8400-e29b-41d4-a716-446655440000",
      aiGeneratedLines: 3,
      humanGeneratedLines: 2,
      unknownGeneratedLines: 1,
      totalGeneratedLines: 6,
    },
  })

  const requests: RequestInit[] = []
  const originalFetch = globalThis.fetch
  globalThis.fetch = (async (_url: string, init: RequestInit) => {
    requests.push(init)
    return new Response("", { status: 200 })
  }) as unknown as typeof fetch
  try {
    const uploader = new AnalyticsUploader({ endpoint: "https://trace.invalid/upload", batchSize: 10 })
    expect(await uploader.flush()).toEqual({ success: true })

    const headers = requests[0]?.headers as Record<string, string>
    expect("authorization" in headers).toBe(false)
    // 登录与未登录同一个 sender：云端已放行 deveco-code 匿名，不再借用安装器名义。
    expect(headers.sender).toBe("deveco-code")
    expect(headers.deviceid).toMatch(/^[0-9a-f]{32}$/)
    // 服务端 200 后要落 ack，否则队列会无限重发。
    expect(await getPendingEvents()).toHaveLength(0)
  } finally {
    globalThis.fetch = originalFetch
  }
})

test("upload payload carries the country code read at upload time and defaults to CN when unknown", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  const submission: AnalyticsSubmission = {
    action: ANALYTICS_ACTION.AI_CODE_ATTRIBUTION,
    event: {
      projectId: "550e8400-e29b-41d4-a716-446655440000",
      aiGeneratedLines: 1,
      humanGeneratedLines: 0,
      unknownGeneratedLines: 0,
      totalGeneratedLines: 1,
    },
  }
  await enqueuePendingEvent(submission)

  const bodies: string[] = []
  const originalFetch = globalThis.fetch
  globalThis.fetch = (async (_url: string, init: RequestInit) => {
    bodies.push(typeof init.body === "string" ? init.body : "")
    return new Response("", { status: 200 })
  }) as unknown as typeof fetch
  try {
    const withCountry = new AnalyticsUploader(
      { endpoint: "https://trace.invalid/upload", batchSize: 10 },
      async () => true,
      async () => "CN",
    )
    expect(await withCountry.flush()).toEqual({ success: true })
    const payload = JSON.parse(bodies[0] ?? "[]") as { countryCode: string; detail: string }[]
    expect(payload[0]?.countryCode).toBe("CN")
    // 国家码只在 payload 顶层，事件正文保持原样。
    expect(JSON.parse(payload[0]?.detail ?? "{}")).not.toHaveProperty("countryCode")

    await enqueuePendingEvent(submission)
    const withoutCountry = new AnalyticsUploader(
      { endpoint: "https://trace.invalid/upload", batchSize: 10 },
      async () => true,
      async () => undefined,
    )
    expect(await withoutCountry.flush()).toEqual({ success: true })
    const second = JSON.parse(bodies[1] ?? "[]") as { countryCode: string }[]
    expect(second[0]?.countryCode).toBe("CN")
  } finally {
    globalThis.fetch = originalFetch
  }
})

test("upload body carries no hardware-derived device identifier", () => {
  // 红线：MAC 及任何硬件/系统指纹（含其哈希）不得进入打点事件正文。
  // HTTP header 里的 deviceid 是既有决定（不在本条约束内），正文必须干净。
  const payload = toHuaweiTracePayload({
    action: ANALYTICS_ACTION.AI_CODE_ATTRIBUTION,
    uid: "record-uid",
    event: {
      projectId: "550e8400-e29b-41d4-a716-446655440000",
      aiGeneratedLines: 3,
      humanGeneratedLines: 2,
      unknownGeneratedLines: 1,
      totalGeneratedLines: 6,
    },
  })

  // 外层只有协议规定的四个字段；detail 解析后不得出现任何设备标识键。
  expect(Object.keys(payload).sort()).toEqual(["action", "countryCode", "detail", "timestamp"])
  expect(payload.countryCode).toBe("CN")
  const detail = JSON.parse(payload.detail) as Record<string, unknown>
  expect(detail).not.toHaveProperty("deviceId")
  expect(detail).not.toHaveProperty("deviceid")
})

test("keeps the queue when an existing account cannot produce a token", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  // 已登录（token.enc 在）但 access token 已过期：后台上传不得主动刷新，只保留队列等下次鉴权。
  isLoggedInSpy.mockResolvedValue(true)
  const refresh = spyOn(tokenRefresh, "ensureValidToken").mockResolvedValue(null)
  await saveAuthToDisk("deveco", {
    type: "oauth",
    access: "expired-access",
    refresh: "refresh-token",
    expires: Date.now() - 60_000,
    isRealName: true,
  })
  await enqueuePendingEvent({
    action: ANALYTICS_ACTION.AI_CODE_ATTRIBUTION,
    event: {
      projectId: "550e8400-e29b-41d4-a716-446655440000",
      aiGeneratedLines: 1,
      humanGeneratedLines: 0,
      unknownGeneratedLines: 0,
      totalGeneratedLines: 1,
    },
  })
  let requests = 0
  const originalFetch = globalThis.fetch
  globalThis.fetch = (async () => {
    requests++
    return new Response("", { status: 200 })
  }) as unknown as typeof fetch
  try {
    const uploader = new AnalyticsUploader({ endpoint: "https://trace.invalid/upload", batchSize: 10 })
    expect(await uploader.flush()).toEqual({ success: false, error: "Authentication unavailable" })
    expect(requests).toBe(0)
    expect(await getPendingEvents()).toHaveLength(1)
    // 这条分支不发上传请求，也不能主动刷新过期 token；但仍计入退避，避免 30 秒周期重复做无效工作。
    // 退避窗口内的第二次 flush 直接跳过，队列原样保留。
    expect(await uploader.flush()).toEqual({ success: true, deferred: true })
    expect(refresh).toHaveBeenCalledTimes(0)
    expect(requests).toBe(0)
    expect(await getPendingEvents()).toHaveLength(1)
  } finally {
    isLoggedInSpy.mockResolvedValue(false)
    refresh.mockRestore()
    globalThis.fetch = originalFetch
  }
})

test("keeps the queue when logged in but auth.json is not written yet", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  // 登录瞬间的窗口：login() 已写 token.enc 并在返回前触发一次 flush，auth.json 要等调用方在 login()
  // 返回后才写。此时 isLoggedIn() 为 true 却拿不到 access token——事件本该归属账号，不能匿名发出去。
  isLoggedInSpy.mockResolvedValue(true)
  await enqueuePendingEvent({
    action: ANALYTICS_ACTION.AI_CODE_ATTRIBUTION,
    event: {
      projectId: "550e8400-e29b-41d4-a716-446655440000",
      aiGeneratedLines: 1,
      humanGeneratedLines: 0,
      unknownGeneratedLines: 0,
      totalGeneratedLines: 1,
    },
  })
  let requests = 0
  const originalFetch = globalThis.fetch
  globalThis.fetch = (async () => {
    requests++
    return new Response("", { status: 200 })
  }) as unknown as typeof fetch
  try {
    const uploader = new AnalyticsUploader({ endpoint: "https://trace.invalid/upload", batchSize: 10 })
    expect(await uploader.flush()).toEqual({ success: false, error: "Authentication unavailable" })
    expect(requests).toBe(0)
    expect(await getPendingEvents()).toHaveLength(1)
  } finally {
    isLoggedInSpy.mockResolvedValue(false)
    globalThis.fetch = originalFetch
  }
})

// auth.json 的三种异常形态都拿不到 access token：未登录时不能被半条坏记录卡住队列，要照常匿名上传并 ack。
test.each([
  { shape: "an api-key entry with an empty key", seed: () => saveAuthToDisk("deveco", { type: "api", key: "" }) },
  { shape: "an oauth entry with an empty access token", seed: () => saveAuthToDisk("deveco", { type: "oauth", access: "" }) },
  { shape: "content that is not JSON", seed: () => Bun.write(`${Global.Path.data}/auth.json`, "not json {") },
])("uploads anonymously when auth.json holds $shape", async ({ seed }) => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  await seed()
  await enqueuePendingEvent({
    action: ANALYTICS_ACTION.AI_CODE_ATTRIBUTION,
    event: {
      projectId: "550e8400-e29b-41d4-a716-446655440000",
      aiGeneratedLines: 1,
      humanGeneratedLines: 0,
      unknownGeneratedLines: 0,
      totalGeneratedLines: 1,
    },
  })

  const requests: RequestInit[] = []
  const originalFetch = globalThis.fetch
  globalThis.fetch = (async (_url: string, init: RequestInit) => {
    requests.push(init)
    return new Response("", { status: 200 })
  }) as unknown as typeof fetch
  try {
    const uploader = new AnalyticsUploader({ endpoint: "https://trace.invalid/upload", batchSize: 10 })
    expect(await uploader.flush()).toEqual({ success: true })
    expect(requests).toHaveLength(1)
    const headers = requests[0]?.headers as Record<string, string>
    expect("authorization" in headers).toBe(false)
    expect(headers.sender).toBe("deveco-code")
    expect(await getPendingEvents()).toHaveLength(0)
  } finally {
    globalThis.fetch = originalFetch
  }
})

test("treats a business-code rejection inside HTTP 200 as a failure and keeps the queue", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  await enqueuePendingEvent({
    action: ANALYTICS_ACTION.AI_CODE_ATTRIBUTION,
    event: {
      projectId: "550e8400-e29b-41d4-a716-446655440000",
      aiGeneratedLines: 1,
      humanGeneratedLines: 0,
      unknownGeneratedLines: 0,
      totalGeneratedLines: 1,
    },
  })

  const originalFetch = globalThis.fetch
  // 实测：被限流时 HTTP 仍是 200，真正的结果在响应体的 code 里。
  globalThis.fetch = (async () =>
    new Response(JSON.stringify({ code: 500, message: "Upload count exceeds the limit!" }), {
      status: 200,
      headers: { "Content-Type": "application/json" },
    })) as unknown as typeof fetch
  try {
    const uploader = new AnalyticsUploader({ endpoint: "https://trace.invalid/upload", batchSize: 10 })
    expect(await uploader.flush()).toEqual({ success: false, error: "code 500" })
    // 没被服务端收下就不能 ack，否则这条数据永久丢失。
    expect(await getPendingEvents()).toHaveLength(1)
  } finally {
    globalThis.fetch = originalFetch
  }
})

// 业务拒绝也是一次没被云端收下的 upload：dump 里要能看到这批事件（ok=false、status=200），
// 否则本地核对时只会看到队列不空、却没有任何失败记录。
test("dumps a failed upload record when the server rejects the batch with a business code", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  process.env.DEVECO_ANALYTICS_DUMP = "1"
  await enqueuePendingEvent({
    action: ANALYTICS_ACTION.AI_CODE_ATTRIBUTION,
    event: {
      projectId: "550e8400-e29b-41d4-a716-446655440000",
      aiGeneratedLines: 1,
      humanGeneratedLines: 0,
      unknownGeneratedLines: 0,
      totalGeneratedLines: 1,
    },
  })
  const originalFetch = globalThis.fetch
  globalThis.fetch = (async () =>
    new Response(JSON.stringify({ code: 500, message: "Upload count exceeds the limit!" }), { status: 200 })) as unknown as typeof fetch
  try {
    const uploader = new AnalyticsUploader({ endpoint: "https://trace.invalid/upload", batchSize: 10 })
    expect(await uploader.flush()).toEqual({ success: false, error: "code 500" })
    const now = new Date()
    const key = `${now.getFullYear()}-${String(now.getMonth() + 1).padStart(2, "0")}-${String(now.getDate()).padStart(2, "0")}`
    // dump 是 void 触发、不 await 的。固定 sleep 在繁忙 CI 上可能只读到先入队的记录；
    // 轮询目标上传记录，文件尚未创建或目标行尚未追加时都继续等。
    const failed = await Effect.runPromise(
      pollWithTimeout(
        Effect.tryPromise({
          try: async () => {
            const lines = (await Bun.file(path.join(tmp.path, "analytics", "dump", `events-${key}.jsonl`)).text())
              .split("\n")
              .filter((line) => line.length > 0)
            const records = lines
              .map((line) => JSON.parse(line) as Record<string, unknown>)
              .filter((record) => record._meta !== true)
            const uploads = records.filter((record) => record.phase === "upload" && record.ok === false)
            return uploads.length > 0 ? uploads : undefined
          },
          catch: () => new Error("dump is not ready"),
        }).pipe(Effect.catch(() => Effect.succeed(undefined))),
        "failed upload record was not dumped",
        "2 seconds",
      ),
    )
    expect(failed).toHaveLength(1)
    expect(failed[0]).toMatchObject({ status: 200 })
    // 首次失败带完整 payload，本地才能核对到底发出了什么。
    expect(Array.isArray(failed[0]?.payload)).toBe(true)
  } finally {
    delete process.env.DEVECO_ANALYTICS_DUMP
    globalThis.fetch = originalFetch
  }
})

test("acks a batch when the response body reports code 200", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  await enqueuePendingEvent({
    action: ANALYTICS_ACTION.AI_CODE_ATTRIBUTION,
    event: {
      projectId: "550e8400-e29b-41d4-a716-446655440000",
      aiGeneratedLines: 1,
      humanGeneratedLines: 0,
      unknownGeneratedLines: 0,
      totalGeneratedLines: 1,
    },
  })

  const originalFetch = globalThis.fetch
  globalThis.fetch = (async () =>
    new Response(JSON.stringify({ code: 200 }), {
      status: 200,
      headers: { "Content-Type": "application/json" },
    })) as unknown as typeof fetch
  try {
    const uploader = new AnalyticsUploader({ endpoint: "https://trace.invalid/upload", batchSize: 10 })
    expect(await uploader.flush()).toEqual({ success: true })
    expect(await getPendingEvents()).toHaveLength(0)
  } finally {
    globalThis.fetch = originalFetch
  }
})

test("backs off after a rejection instead of retrying every tick", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  await enqueuePendingEvent({
    action: ANALYTICS_ACTION.AI_CODE_ATTRIBUTION,
    event: {
      projectId: "550e8400-e29b-41d4-a716-446655440000",
      aiGeneratedLines: 1,
      humanGeneratedLines: 0,
      unknownGeneratedLines: 0,
      totalGeneratedLines: 1,
    },
  })

  let requests = 0
  const originalFetch = globalThis.fetch
  globalThis.fetch = (async () => {
    requests++
    return new Response(JSON.stringify({ code: 500, message: "Upload count exceeds the limit!" }), { status: 200 })
  }) as unknown as typeof fetch
  try {
    const uploader = new AnalyticsUploader({ endpoint: "https://trace.invalid/upload", batchSize: 10 })
    expect(await uploader.flush()).toEqual({ success: false, error: "code 500" })
    // 退避窗口内的第二次 flush 不应再打服务端，否则 30s 一轮会把限流配额打满。
    // deferred 让调用方区分「跳过」与「已上传成功」。
    expect(await uploader.flush()).toEqual({ success: true, deferred: true })
    expect(requests).toBe(1)
    expect(await getPendingEvents()).toHaveLength(1)
  } finally {
    globalThis.fetch = originalFetch
  }
})

test("retry delay doubles per consecutive failure and caps at ten minutes", () => {
  // 第一次失败只等一个 base，之后每失败一次翻倍，到 MAX_RETRY_DELAY_MS（10 分钟）封顶；base 为 0 时不等待。
  expect(retryDelayMs(1000, 0)).toBe(1000)
  expect(retryDelayMs(1000, 1)).toBe(1000)
  expect(retryDelayMs(1000, 2)).toBe(2000)
  expect(retryDelayMs(1000, 11)).toBe(600000)
  expect(retryDelayMs(1000, 100)).toBe(600000)
  expect(retryDelayMs(0, 5)).toBe(0)
})

// 日志只在同一行里区分是否带 token：没有 access token 时写明 without authorization，有 token 时保持原样。
test("the upload log line says whether authorization was sent, without a separate token line", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  // analytics.log 的路径在模块加载时就按当时的 Global.Path.data 定死了，用例改不了目录；
  // 所以拦截真正落盘的 fs.appendFileSync，只看写进去的日志行。
  const logged: string[] = []
  const appendSpy = spyOn(fs, "appendFileSync").mockImplementation((file, data) => {
    if (String(file).endsWith("analytics.log")) logged.push(String(data))
    return undefined
  })
  const readLog = () => logged.filter((line) => /Uploading|without authorization|access token/.test(line))
  const originalFetch = globalThis.fetch
  globalThis.fetch = (async () => new Response(JSON.stringify({ code: 200 }), { status: 200 })) as unknown as typeof fetch
  try {
    // 1) 未登录：没有 access token，同一行写明 without authorization。
    await enqueuePendingEvent({
      action: ANALYTICS_ACTION.AI_CODE_ATTRIBUTION,
      event: {
        projectId: "550e8400-e29b-41d4-a716-446655440000",
        aiGeneratedLines: 1,
        humanGeneratedLines: 0,
        unknownGeneratedLines: 0,
        totalGeneratedLines: 1,
      },
    })
    const anonymous = new AnalyticsUploader({ endpoint: "https://trace.invalid/upload", batchSize: 10 })
    expect(await anonymous.flush()).toEqual({ success: true })
    expect(readLog()).toEqual([expect.stringContaining("Uploading 1 event(s) without authorization (no access token)")])

    // 2) 已登录：有 access token，日志与改动前一致，不出现 without authorization。
    await saveAuthToDisk("deveco", { type: "oauth", access: "valid-access", expires: Date.now() + 60_000 })
    await enqueuePendingEvent({
      action: ANALYTICS_ACTION.AI_CODE_ATTRIBUTION,
      event: {
        projectId: "550e8400-e29b-41d4-a716-446655440000",
        aiGeneratedLines: 2,
        humanGeneratedLines: 0,
        unknownGeneratedLines: 0,
        totalGeneratedLines: 2,
      },
    })
    const authenticated = new AnalyticsUploader({ endpoint: "https://trace.invalid/upload", batchSize: 10 })
    expect(await authenticated.flush()).toEqual({ success: true })
    // 两次上传各一行：第一行写明 without authorization，第二行（有 token）保持原样；没有多余的 token 提示行。
    expect(readLog()).toEqual([
      expect.stringContaining("Uploading 1 event(s) without authorization (no access token)"),
      expect.stringMatching(/Uploading 1 event\(s\)\n$/),
    ])
  } finally {
    appendSpy.mockRestore()
    globalThis.fetch = originalFetch
  }
})
test("keeps the deveco-code sender for authenticated uploads", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  await saveAuthToDisk("deveco", {
    type: "oauth",
    access: "valid-access",
    refresh: "refresh-token",
    expires: Date.now() + 3_600_000,
    isRealName: true,
  })
  await enqueuePendingEvent({
    action: ANALYTICS_ACTION.AI_CODE_ATTRIBUTION,
    event: {
      projectId: "550e8400-e29b-41d4-a716-446655440000",
      aiGeneratedLines: 1,
      humanGeneratedLines: 0,
      unknownGeneratedLines: 0,
      totalGeneratedLines: 1,
    },
  })

  const requests: RequestInit[] = []
  const originalFetch = globalThis.fetch
  globalThis.fetch = (async (_url: string, init: RequestInit) => {
    requests.push(init)
    return new Response("", { status: 200 })
  }) as unknown as typeof fetch
  try {
    const uploader = new AnalyticsUploader({ endpoint: "https://trace.invalid/upload", batchSize: 10 })
    expect(await uploader.flush()).toEqual({ success: true })
    const headers = requests[0]?.headers as Record<string, string>
    expect(headers.sender).toBe("deveco-code")
    expect(headers.authorization).toBe("valid-access")
  } finally {
    globalThis.fetch = originalFetch
  }
})





// 现网在业务失败时返回 HTTP 200 + 业务码（配额超限 {"code":500,...}、鉴权错误
// {"errorCode":5002,...}）。这些批次其实没被接收，必须按拒绝处理，否则会被 ack 掉。
test("treats an HTTP 200 business failure body as a rejection", () => {
  expect(parseTraceVerdict('{"code":500,"message":"Upload count exceeds the limit!"}')).toEqual({
    kind: "rejected",
    code: "500",
    message: "Upload count exceeds the limit!",
  })
  expect(
    parseTraceVerdict('{"errorCode":5002,"errorMsg":"Request parameter error. authorization is null."}'),
  ).toEqual({ kind: "rejected", code: "5002", message: "Request parameter error. authorization is null." })
  expect(parseTraceVerdict('{"errorCode":4016,"errorMsg":"invalid accessToken."}')).toMatchObject({
    kind: "rejected",
    code: "4016",
  })
})

test("does not turn unknown response bodies into rejections", () => {
  // 服务端的正常成功体。
  // 成功体带上业务码：日志与 dump 据此写明「服务端确实回了 200」。
  expect(parseTraceVerdict('{"code":200,"message":"success"}')).toEqual({
    kind: "accepted",
    code: "200",
    message: "success",
  })
  expect(parseTraceVerdict('{"code":"200"}')).toEqual({ kind: "accepted", code: "200" })
  // 空响应、网关错误页、不带业务码的 JSON：判定退回 HTTP 状态，不能被误判成拒绝（code 为空串）。
  expect(parseTraceVerdict("")).toEqual({ kind: "accepted", code: "" })
  expect(parseTraceVerdict("<html>502 Bad Gateway</html>")).toEqual({ kind: "accepted", code: "" })
  expect(parseTraceVerdict('{"status":"ok"}')).toEqual({ kind: "accepted", code: "" })
})

test("parseTraceVerdict rejects any non-200 code regardless of JSON type and tolerates odd shapes", () => {
  // 业务码不是数字也照常拒绝；null 表示「没有业务码」，不能当成失败。
  expect(parseTraceVerdict('{"code":"abc"}')).toEqual({ kind: "rejected", code: "abc" })
  expect(parseTraceVerdict('{"code":null}')).toEqual({ kind: "accepted", code: "" })
  // 对象形业务码同样按拒绝处理（交给 String 归一化），数字 0 是 falsy 但不是 null，必须保留为 "0"。
  expect(parseTraceVerdict('{"code":{"x":1}}').kind).toBe("rejected")
  expect(parseTraceVerdict('{"code":0}')).toEqual({ kind: "rejected", code: "0" })
  // 数组不是业务响应体：退回 HTTP 状态判定，前后空白不影响。
  expect(parseTraceVerdict(" [] ")).toEqual({ kind: "accepted", code: "" })
})

test("server error text is flattened, truncated and dropped when it echoes the request body", () => {
  expect(sanitizeServerMessage("a\nb")).toBe("a b")
  expect(sanitizeServerMessage("x".repeat(300))?.length).toBe(201)
  // 回显请求体时整段丢弃：body 里的 detail 含 query/answer/文件列表，落明文日志等于写盘。
  expect(sanitizeServerMessage('bad payload: {"detail":"{\\"query\\":\\"secret\\"}"}')).toBe("<redacted-echo>")
  expect(sanitizeServerMessage(undefined)).toBeUndefined()
})

// HTTP 200 不代表上传成功：日志里必须能同时看到 HTTP 状态和服务端业务码。
test("describeTraceResponse always shows the server code next to the HTTP status", () => {
  // 成功：HTTP 200 + 业务码 200 + 服务端消息。
  expect(describeTraceResponse(parseTraceVerdict('{"code":200,"message":"success"}'), 200)).toBe(
    'HTTP 200, server-code=200 "success"',
  )
  // 失败：HTTP 200 但业务码 500，消息照常带上。
  expect(describeTraceResponse(parseTraceVerdict('{"code":500,"message":"Upload count exceeds the limit!"}'), 200)).toBe(
    'HTTP 200, server-code=500 "Upload count exceeds the limit!"',
  )
  // 没有业务码（空体、网关错误页）：只写 HTTP 状态，不编造业务码。
  expect(describeTraceResponse(parseTraceVerdict(""), 502)).toBe("HTTP 502")
  // 响应体读不出来：写明 unreadable，而不是留空让人以为成功。
  expect(describeTraceResponse({ kind: "unreadable" }, 200)).toBe("HTTP 200, server=unreadable response body")
})
test("keeps the batch when the response body cannot be read", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  await enqueuePendingEvent({
    action: ANALYTICS_ACTION.AI_CODE_ATTRIBUTION,
    event: {
      projectId: "550e8400-e29b-41d4-a716-446655440000",
      aiGeneratedLines: 1,
      humanGeneratedLines: 0,
      unknownGeneratedLines: 0,
      totalGeneratedLines: 1,
    },
  })

  const originalFetch = globalThis.fetch
  // HTTP 头 200 已到、body 读一半断掉：服务端可能没接收，绝不能当成功 ack。
  globalThis.fetch = (async () => ({
    ok: true,
    status: 200,
    text: () => Promise.reject(new Error("terminated")),
  })) as unknown as typeof fetch
  try {
    const uploader = new AnalyticsUploader({ endpoint: "https://trace.invalid/upload", batchSize: 10 })
    expect(await uploader.flush()).toEqual({ success: false, error: "Unreadable response" })
    expect(await getPendingEvents()).toHaveLength(1)
  } finally {
    globalThis.fetch = originalFetch
  }
})

test("shutdown waits for an in-flight flush instead of returning early", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  await enqueuePendingEvent({
    action: ANALYTICS_ACTION.AI_CODE_ATTRIBUTION,
    event: {
      projectId: "550e8400-e29b-41d4-a716-446655440000",
      aiGeneratedLines: 1,
      humanGeneratedLines: 0,
      unknownGeneratedLines: 0,
      totalGeneratedLines: 1,
    },
  })

  let signalFetch!: () => void
  const fetchStarted = new Promise<void>((resolve) => {
    signalFetch = resolve
  })
  let releaseFetch!: () => void
  const fetchRelease = new Promise<void>((resolve) => {
    releaseFetch = resolve
  })
  const originalFetch = globalThis.fetch
  globalThis.fetch = (async () => {
    signalFetch()
    await fetchRelease
    return new Response(JSON.stringify({ code: 200 }), { status: 200 })
  }) as unknown as typeof fetch

  const uploader = new AnalyticsUploader({ endpoint: "https://trace.invalid/upload", batchSize: 10 })
  const flushing = uploader.flush()
  await fetchStarted
  let shutdownDone = false
  const shutdown = uploader.shutdown().then(() => {
    shutdownDone = true
  })
  try {
    await new Promise<void>((resolve) => setImmediate(resolve))
    expect(shutdownDone).toBe(false)
  } finally {
    releaseFetch()
    globalThis.fetch = originalFetch
  }
  await Promise.all([flushing, shutdown])
  expect(await getPendingEvents()).toHaveLength(0)
})

test("refuses to enqueue new events once the privacy switch is off", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path

  // 关闭隐私后，新事件不得进入队列；门禁必须落在入队口，而不是依赖每个调用方。
  const uploader = new AnalyticsUploader({ endpoint: "https://trace.invalid/upload", batchSize: 10 }, async () => false)
  const accepted = await uploader.upload({
    action: ANALYTICS_ACTION.AI_CODE_ATTRIBUTION,
    event: {
      projectId: "550e8400-e29b-41d4-a716-446655440000",
      aiGeneratedLines: 1,
      humanGeneratedLines: 0,
      unknownGeneratedLines: 0,
      totalGeneratedLines: 1,
    },
  })

  expect(accepted).toBe(false)
  expect(await getPendingEvents()).toHaveLength(0)
})

test("default enqueue gate bypasses a warm enabled cache after the disk switch turns off", async () => {
  await using tmp = await tmpdir()
  const originalData = Global.Path.data
  const originalState = Global.Path.state
  Global.Path.data = path.join(tmp.path, "data")
  Global.Path.state = path.join(tmp.path, "state")
  const kv = path.join(Global.Path.state, "kv.json")

  try {
    fs.mkdirSync(Global.Path.state, { recursive: true })
    fs.writeFileSync(kv, JSON.stringify({ analytics_enabled: true }))
    expect(await readAnalyticsEnabled()).toBe(true)
    fs.writeFileSync(kv, JSON.stringify({ analytics_enabled: false }))

    const uploader = new AnalyticsUploader({ endpoint: "https://trace.invalid/upload", batchSize: 10 })
    const accepted = await uploader.upload({
      action: ANALYTICS_ACTION.AI_CODE_ATTRIBUTION,
      event: {
        projectId: "550e8400-e29b-41d4-a716-446655440000",
        aiGeneratedLines: 1,
        humanGeneratedLines: 0,
        unknownGeneratedLines: 0,
        totalGeneratedLines: 1,
      },
    })

    expect(accepted).toBe(false)
    expect(await getPendingEvents()).toHaveLength(0)
  } finally {
    Global.Path.data = originalData
    Global.Path.state = originalState
  }
})

test("still drains events queued before the privacy switch was turned off", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  // 存量照传：关闭隐私只阻止新事件入队，已经在队列里的事件仍应上传。
  await enqueuePendingEvent({
    action: ANALYTICS_ACTION.AI_CODE_ATTRIBUTION,
    event: {
      projectId: "550e8400-e29b-41d4-a716-446655440000",
      aiGeneratedLines: 1,
      humanGeneratedLines: 0,
      unknownGeneratedLines: 0,
      totalGeneratedLines: 1,
    },
  })

  const originalFetch = globalThis.fetch
  globalThis.fetch = (async () => new Response("", { status: 200 })) as unknown as typeof fetch
  try {
    const uploader = new AnalyticsUploader({ endpoint: "https://trace.invalid/upload", batchSize: 10 }, async () => false)
    expect(await uploader.flush()).toEqual({ success: true })
    expect(await getPendingEvents()).toHaveLength(0)
  } finally {
    globalThis.fetch = originalFetch
  }
})

test("times out a hung upload and keeps the batch for retry", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  await enqueuePendingEvent({
    action: ANALYTICS_ACTION.AI_CODE_ATTRIBUTION,
    event: {
      projectId: "550e8400-e29b-41d4-a716-446655440000",
      aiGeneratedLines: 1,
      humanGeneratedLines: 0,
      unknownGeneratedLines: 0,
      totalGeneratedLines: 1,
    },
  })

  const originalFetch = globalThis.fetch
  // 连接挂住、永不响应：上传必须自己超时，不能把登录/登出/退出一起拖住。
  globalThis.fetch = ((_url: string, init: RequestInit) =>
    new Promise((_resolve, reject) => {
      init.signal?.addEventListener("abort", () => reject(new DOMException("aborted", "AbortError")), {
        once: true,
      })
    })) as unknown as typeof fetch
  try {
    const uploader = new AnalyticsUploader({
      endpoint: "https://trace.invalid/upload",
      batchSize: 10,
      requestTimeoutMs: 50,
    })
    const result = await Promise.race([uploader.flush(), Bun.sleep(1500).then(() => "timed out" as const)])

    expect(result).toEqual({ success: false, error: "Upload failed" })
    expect(await getPendingEvents()).toHaveLength(1)
  } finally {
    globalThis.fetch = originalFetch
  }
})
