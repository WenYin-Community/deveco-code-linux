/**
 * analytics 事件本地 JSONL dump —— 端到端集成测试。
 *
 * 走**真实链路**：真实 `AnalyticsUploader` / `MagpieAnalyticsUploader`、真实 storage
 * （`Global.Path.data` 指向临时目录）、真实 `auth.json`（经 `saveAuthToDisk` 加密落盘），
 * 不 mock dump 模块。只桩掉网络（`globalThis.fetch`）。
 *
 * 本测试只依赖 plan.md 定义的公开契约，不依赖 `event-dump.ts` 的内部结构：
 * - 开关：`process.env.DEVECO_ANALYTICS_DUMP === "1"`
 * - 文件：`<Global.Path.data>/analytics/dump/events-YYYY-MM-DD.jsonl`，首行 `_meta`
 * - phase：`enqueue` / `enqueue-rejected` / `drop-on-read` / `upload`
 */
import { afterAll, afterEach, beforeEach, describe, expect, test } from "bun:test"
import fs from "fs/promises"
import path from "path"
import { Global } from "@opencode-ai/core/global"
import { LocalCrypto } from "@/security/local-crypto"
import { saveAuthToDisk } from "@/plugin/deveco/storage"
import { ANALYTICS_ACTION } from "@/plugin/analytics/types"
import type { AiSessionEvent } from "@/plugin/analytics/types"
import { AnalyticsUploader, toHuaweiTracePayload } from "@/plugin/analytics/uploader"
import {
  ANALYTICS_SCHEMA_VERSION,
  enqueuePendingEvent,
  getPendingEvents,
  preparePendingBatch,
} from "@/plugin/analytics/storage"
import { MAGPIE_ANALYTICS_ACTION } from "@/plugin/analytics-magpie/types"
import type { AnalyticsEvent } from "@/plugin/analytics-magpie/types"
import { MagpieAnalyticsUploader } from "@/plugin/analytics-magpie/uploader"
import type { UploaderDependencies } from "@/plugin/analytics-magpie/uploader"
import { getPendingEvents as getMagpiePendingEvents, MAGPIE_ANALYTICS_STORAGE_SCHEMA_VERSION } from "@/plugin/analytics-magpie/storage"
import { tmpdir } from "../../fixture/fixture"

// ─── 类型：plan 定义的 dump 记录契约 ──────────────────────────────────────────

type DumpPhase = "enqueue" | "enqueue-rejected" | "drop-on-read" | "upload"

/** 网关 trace payload（toHuaweiTracePayload / transformMagpieAnalyticsEvent 的输出）。 */
interface TracePayload {
  action: string
  detail: string
  timestamp: number
  countryCode: string
}

interface DumpRecord {
  at: number
  phase: DumpPhase
  action?: string
  queueId?: string
  event?: unknown
  reason?: string
  batch?: string[]
  ok?: boolean
  status?: number
  error?: string
  payload?: TracePayload[]
  /** M3：请求是否已交给 fetch（false = 发请求前就失败）。 */
  sent?: boolean
  queueLength?: number
  /** 与 event-dump.ts 的 AnalyticsDumpRecord 一致：其余字段按 phase 开放。 */
  [key: string]: unknown
}

interface MetaLine {
  _meta: true
  dumpVersion: number
  startedAt: number
  sourceVersion: string
}

// ─── harness ────────────────────────────────────────────────────────────────

const originalDataDir = Global.Path.data
const originalStateDir = Global.Path.state
// The preload sets DEVECO_DISABLE_ANALYTICS and seeds an opt-out kv.json for
// the whole worker; this suite exercises the real enqueue gate, so clear the
// flag here and point state at each test's tmpdir (no kv.json = product default).
const originalDisable = process.env.DEVECO_DISABLE_ANALYTICS
delete process.env.DEVECO_DISABLE_ANALYTICS
const originalFetch = globalThis.fetch
// 模块加载时（globalThis.fetch 还是真实实现）抓一次 preconnect，供 magpie DI 的 fetch 桩补齐类型；
// stubGlobalFetch() 之后 globalThis.fetch 已被替换成裸函数，没有这个属性。
const originalFetchPreconnect = globalThis.fetch.preconnect?.bind(globalThis.fetch)
const activeMagpieUploaders: MagpieAnalyticsUploader[] = []

/** 保存 globalThis.fetch 桩：classic uploader 直接用全局 fetch（无依赖注入）。 */
let fetchStub: ((input: RequestInfo | URL, init?: RequestInit) => Promise<Response>) | undefined
let fetchCalls: Array<{ url: string; body: string }> = []

beforeEach(() => {
  fetchCalls = []
  fetchStub = undefined
})

afterEach(async () => {
  delete process.env.DEVECO_ANALYTICS_DUMP
  globalThis.fetch = originalFetch
  activeMagpieUploaders.splice(0).forEach((uploader) => uploader.stopPeriodicFlush())
  Global.Path.data = originalDataDir
  Global.Path.state = originalStateDir
})

afterAll(() => {
  if (originalDisable === undefined) delete process.env.DEVECO_DISABLE_ANALYTICS
  else process.env.DEVECO_DISABLE_ANALYTICS = originalDisable
})

function stubGlobalFetch(respond: () => Response | Promise<Response>): void {
  fetchStub = async (_input, _init) => respond()
  // Bun 的 typeof fetch 带 preconnect，桩函数按 auth-plugin.test.ts 的做法强转即可。
  // oxlint-disable-next-line typescript-eslint(no-unsafe-type-assertion) -- fetch 桩故意不带 preconnect，类型上无法避免双重断言
  globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
    fetchCalls.push({ url: fetchUrl(input), body: typeof init?.body === "string" ? init.body : "" })
    return fetchStub!(input, init)
  }) as unknown as typeof globalThis.fetch
}

/** fetch 的 input 可能是 URL 对象：按类型收窄后再取字符串，避免对对象做 String() 隐式转换。 */
function fetchUrl(input: RequestInfo | URL): string {
  if (typeof input === "string") return input
  if (input instanceof URL) return input.toString()
  return input.url
}

function dumpDir(): string {
  return path.join(Global.Path.data, "analytics", "dump")
}

function dumpFile(): string {
  const now = new Date()
  const yyyy = now.getFullYear()
  const mm = String(now.getMonth() + 1).padStart(2, "0")
  const dd = String(now.getDate()).padStart(2, "0")
  return path.join(dumpDir(), `events-${yyyy}-${mm}-${dd}.jsonl`)
}

/** 原始读：文件不存在返回 null，便于断言「开关关闭时零写入」。 */
async function readDumpRaw(): Promise<string | null> {
  try {
    return await fs.readFile(dumpFile(), "utf8")
  } catch {
    return null
  }
}

/**
 * 等到 dump 文件至少有 `minRecords` 条记录行（不含 `_meta`）后再返回。
 *
 * 为什么必须轮询：接入点用 `void dumpAnalyticsEvent(...)` 触发，写入是 fire-and-forget
 * 的 async（stat → open → appendFile → chmod），`upload()` / `flush()` 返回时文件可能还没落盘。
 * 测试若在返回后立刻读，会和写入竞争；轮询把「异步落盘」收敛成确定性的断言点。
 * 超时抛错而不是静默返回，避免用空文件得出错误结论。
 */
async function waitForDumpLines(minRecords: number, timeoutMs = 3_000): Promise<string> {
  const deadline = Date.now() + timeoutMs
  let last: string | null = null
  while (Date.now() < deadline) {
    last = await readDumpRaw()
    if (last && countRecordLines(last) >= minRecords) return last
    await Bun.sleep(10)
  }
  throw new Error(
    `dump file did not reach ${minRecords} record line(s) within ${timeoutMs}ms; last=${JSON.stringify(last)}`,
  )
}

/** 记录行数 = 非空行 − `_meta` 行。 */
function countRecordLines(raw: string): number {
  return raw
    .split("\n")
    .filter((line) => line.trim().length > 0 && !line.includes('"_meta":true')).length
}

/**
 * 轮询直到记录行数稳定（连续两次读取相同且 ≥ minRecords）。用于「此后不再新增」类断言：
 * fire-and-forget 写入的「没有更多」必须用静止来证明，单次读为空证明不了。
 */
async function waitForDumpSettled(minRecords: number, timeoutMs = 3_000): Promise<string> {
  const deadline = Date.now() + timeoutMs
  let previous = -1
  while (Date.now() < deadline) {
    const raw = await readDumpRaw()
    if (raw) {
      const count = countRecordLines(raw)
      if (count >= minRecords && count === previous) return raw
      previous = count
    }
    await Bun.sleep(25)
  }
  throw new Error(`dump file did not settle at >= ${minRecords} record line(s) within ${timeoutMs}ms`)
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value)
}

const DUMP_PHASES: readonly string[] = ["enqueue", "enqueue-rejected", "drop-on-read", "upload"]

function isDumpPhase(value: unknown): value is DumpRecord["phase"] {
  return typeof value === "string" && DUMP_PHASES.includes(value)
}

/** 收窄到 DumpRecord：校验必备字段 at / phase（phase 必须是已知值），否则是坏行直接抛。 */
function toDumpRecord(value: unknown, line: string): DumpRecord {
  if (!isRecord(value) || typeof value.at !== "number" || !isDumpPhase(value.phase)) {
    throw new Error(`dump line is not a record: ${line}`)
  }
  const { at, phase, ...rest } = value
  return { at, phase, ...rest }
}

/** 解析 jsonl：首行 `_meta` 单独返回，其余按 DumpRecord 解析。 */
function parseDump(raw: string): { meta: MetaLine; records: DumpRecord[] } {
  const lines = raw.split("\n").filter((line) => line.trim().length > 0)
  expect(lines.length).toBeGreaterThan(0)
  const metaValue = decodeJson(only(lines))
  if (
    !isRecord(metaValue) ||
    metaValue._meta !== true ||
    typeof metaValue.dumpVersion !== "number" ||
    typeof metaValue.startedAt !== "number" ||
    typeof metaValue.sourceVersion !== "string"
  ) {
    throw new Error(`first line is not a well-formed _meta: ${only(lines)}`)
  }
  const meta: MetaLine = {
    _meta: true,
    dumpVersion: metaValue.dumpVersion,
    startedAt: metaValue.startedAt,
    sourceVersion: metaValue.sourceVersion,
  }
  const records = lines.slice(1).map((line) => toDumpRecord(decodeJson(line), line))
  return { meta, records }
}

/** JSON.parse 的 unknown 化包装：调用方拿到的是 unknown，必须显式收窄（而不是隐式 any）。 */
function decodeJson(text: string): unknown {
  return JSON.parse(text) as unknown
}

/** 便捷读：等到 ≥ minRecords 条记录后解析。 */
async function readDump(minRecords = 1): Promise<{ meta: MetaLine; records: DumpRecord[]; raw: string }> {
  const raw = await waitForDumpLines(minRecords)
  return { ...parseDump(raw), raw }
}

function phaseRecords(records: DumpRecord[], phase: DumpPhase): DumpRecord[] {
  return records.filter((record) => record.phase === phase)
}

/** 取数组唯一/首个元素：不存在直接抛，替代散落各处的 `arr[0]!` 非空断言。 */
function only<T>(items: readonly T[]): T {
  const first = items[0]
  if (first === undefined) throw new Error(`expected exactly one item, got ${items.length}`)
  return first
}

/** 类型守卫版「必须是非空字符串」：expect(typeof x) 不会收窄类型，这个会。 */
function requireString(value: unknown, label: string): string {
  if (typeof value !== "string" || value.length === 0) {
    throw new Error(`${label} must be a non-empty string, got ${JSON.stringify(value)}`)
  }
  return value
}

/** 把 dump 里的 payload 当作 trace payload 解码：字段缺失时给出可读错误而不是类型谎言。 */
function tracePayload(record: DumpRecord, index = 0): TracePayload {
  const entry = record.payload?.[index]
  if (!entry || typeof entry !== "object") {
    throw new Error(`record has no payload[${index}]: ${JSON.stringify(record)}`)
  }
  const { action, detail, timestamp, countryCode } = entry as Partial<TracePayload>
  if (
    typeof action !== "string" ||
    typeof detail !== "string" ||
    typeof timestamp !== "number" ||
    typeof countryCode !== "string"
  ) {
    throw new Error(`malformed trace payload: ${JSON.stringify(entry)}`)
  }
  return { action, detail, timestamp, countryCode }
}

/** `(string | null)[]` 的显式排序：null 排最前，其后按字典序；结果可预测，不依赖引擎默认的字符串化。 */
function compareNullable(a: string | null, b: string | null): number {
  if (a === null && b === null) return 0
  if (a === null) return -1
  if (b === null) return 1
  return a < b ? -1 : a > b ? 1 : 0
}

/** 解密并解析磁盘上的 classic 队列文件，只取出 queueId 列表（用于断言 drop 已持久化）。 */
function decodeClassicQueueFile(raw: string): { pendingEvents: Array<{ queueId?: string }> } {
  const persisted = decodeJson(raw)
  const plain = LocalCrypto.isEncryptedBlob(persisted)
    ? LocalCrypto.decryptForLocalStorage(persisted)
    : JSON.stringify(persisted)
  const parsed = decodeJson(plain)
  if (!parsed || typeof parsed !== "object") return { pendingEvents: [] }
  const pendingEvents = (parsed as { pendingEvents?: unknown }).pendingEvents
  if (!Array.isArray(pendingEvents)) return { pendingEvents: [] }
  return {
    pendingEvents: pendingEvents.map((entry) => {
      const queueId = isRecord(entry) ? entry.queueId : undefined
      return typeof queueId === "string" ? { queueId } : {}
    }),
  }
}

/** 往临时目录写一份未过期的 oauth 凭据，classic uploader 的 `resolveAuth` 会从 auth.json 读。 */
async function stageAuth(): Promise<void> {
  await saveAuthToDisk("deveco", {
    type: "oauth",
    access: "test-access-token",
    refresh: "test-refresh-token",
    expires: Date.now() + 3_600_000,
    isRealName: true,
  })
}

/** 通过 isAiSessionEvent 校验的最小 classic 事件（必填键齐全）。 */
function aiSessionEvent(overrides: Partial<AiSessionEvent> = {}): AiSessionEvent {
  return {
    sourceType: "DevEco-Code-Cli",
    sourceVersion: "1.2.3",
    pluginVersion: "1.2.3",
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
    buildCount: 0,
    uiVerificationModel: null,
    uiReconstructionScore: -1,
    inputTokens: 0,
    outputTokens: 0,
    cacheTokens: 0,
    firstBuildElapsed: null,
    finalBuildElapsed: null,
    ...overrides,
  }
}

/** 通过 isMagpieAnalyticsEvent 校验的最小 magpie 事件。 */
function magpieEvent(overrides: Partial<AnalyticsEvent> = {}): AnalyticsEvent {
  return {
    analyticsSchemaVersion: 2,
    analyticsStream: "magpie",
    pathRedactionVersion: 1,
    pathRedactionMode: "hmac-sha256-installation",
    sourceType: "DevEco-Code-Plugin",
    sourceVersion: "6.0.1.100",
    pluginVersion: "6.0.1.100",
    os_arch: "arm64",
    os_name: process.platform,
    os_version: "os-version",
    providerId: "deveco",
    modelId: "model-1",
    sessionid: "session-1",
    messageId: "message-1",
    agentName: "build",
    query: "query",
    answer: "answer",
    inputTokens: 1,
    outputTokens: 1,
    cacheTokens: 14960,
    projectId: "550e8400-e29b-41d4-a716-446655440000",
    bundleName: "",
    modifiedFileList: [],
    operations: { builtinTools: [], mcpTools: [], skillTools: [] },
    toolExecutions: [],
    isSuccess: true,
    totalElapsed: 10,
    firstResultElapsed: 5,
    startedAt: 1,
    assistantExecutions: [],
    ...overrides,
  }
}

/**
 * 直接落盘一个 classic 队列文件（与 storage.test.ts 的 stageEncryptedStorage 同一做法）。
 * 用于构造「信封非法」的 pendingEvent：入队口走的是真实 enqueue，但这种坏数据只能来自
 * 旧版本 / 被改坏的文件，必须直接写盘模拟。
 */
async function stageClassicQueue(entries: unknown[]): Promise<void> {
  const file = path.join(Global.Path.data, "analytics", "analytics.json")
  await fs.mkdir(path.dirname(file), { recursive: true })
  await fs.writeFile(
    file,
    JSON.stringify(
      LocalCrypto.encryptForLocalStorage(
        JSON.stringify({
          uid: "test-uid",
          userid: "unknown",
          schemaVersion: ANALYTICS_SCHEMA_VERSION,
          pendingEvents: entries,
          lastFlush: 1,
        }),
      ),
    ),
  )
}

/** 直接落盘一个 magpie 队列文件（与 analytics-magpie-uploader.test.ts 的 stageQueue 同一做法）。 */
async function stageMagpieQueue(entries: unknown[]): Promise<void> {
  const file = path.join(Global.Path.data, "analytics", "analytics-magpie.json")
  await fs.mkdir(path.dirname(file), { recursive: true })
  await fs.writeFile(
    file,
    JSON.stringify(
      LocalCrypto.encryptForLocalStorage(
        JSON.stringify({
          schemaVersion: MAGPIE_ANALYTICS_STORAGE_SCHEMA_VERSION,
          pendingEvents: entries,
          lastFlush: 1,
        }),
      ),
    ),
  )
}

function classicUploader(overrides: Partial<ConstructorParameters<typeof AnalyticsUploader>[0]> = {}) {
  // batchSize 足够大：不让 upload() 自动触发 flush，由测试显式控制 flush 时机。
  return new AnalyticsUploader({
    enabled: true,
    endpoint: "http://127.0.0.1:9/deveco-api/trace-upload",
    batchSize: 100,
    flushInterval: 3_600_000,
    // 本分支把 maxRetries 换成了 retryDelay + 连续失败退避；0 表示失败后不等待，等价于原「不排重试」。
    retryDelay: 0,
    ...overrides,
  })
}

/** magpie uploader：真实 storage，桩掉网络 / 鉴权 / 脱敏 / 同意读取。 */
function magpieUploader(input: { consent?: () => Promise<"granted" | "declined" | undefined> } = {}) {
  const stubFetch: typeof globalThis.fetch = Object.assign(
    async (_input: RequestInfo | URL, init?: RequestInit) => {
      fetchCalls.push({ url: fetchUrl(_input), body: typeof init?.body === "string" ? init.body : "" })
      return fetchStub!(_input, init)
    },
    { preconnect: originalFetchPreconnect },
  )
  const dependencies: Partial<UploaderDependencies> = {
    consent: input.consent ?? (async () => "granted"),
    getAuthToken: async () => "test-token",
    redactEvent: async (event) => event,
    fetch: stubFetch,
  }
  const uploader = new MagpieAnalyticsUploader(
    { batchSize: 100, flushInterval: 3_600_000, maxQueueSize: 100, maxRetries: 0, retryDelay: 1 },
    dependencies,
  )
  activeMagpieUploaders.push(uploader)
  return uploader
}

const okResponse = () => new Response("{}", { status: 200 })

// ─── 开关关闭 ───────────────────────────────────────────────────────────────

describe("event dump — switch", () => {
  test("disabled by default: zero file writes across enqueue and flush", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    Global.Path.state = tmp.path
    delete process.env.DEVECO_ANALYTICS_DUMP
    await stageAuth()
    stubGlobalFetch(okResponse)

    const uploader = classicUploader()
    expect(await uploader.upload({ action: ANALYTICS_ACTION.AI_SESSION, event: aiSessionEvent() })).toBe(true)
    expect((await uploader.flush()).success).toBe(true)

    // fire-and-forget 写入需要等一小段时间才能证明「确实没有写」；用静止而非单次读。
    await Bun.sleep(50)
    expect(await readDumpRaw()).toBeNull()
    let dirExists = true
    try {
      await fs.access(dumpDir())
    } catch {
      dirExists = false
    }
    expect(dirExists).toBe(false)
  })
})

// ─── classic 流 ─────────────────────────────────────────────────────────────

describe("event dump — classic stream", () => {
  test("upload → flush(200) writes enqueue + upload(ok) with matching queueId and payload", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    Global.Path.state = tmp.path
    process.env.DEVECO_ANALYTICS_DUMP = "1"
    await stageAuth()
    stubGlobalFetch(okResponse)

    const uploader = classicUploader()
    const event = aiSessionEvent({ sessionid: "session-dump-1", inputTokens: 42 })
    expect(await uploader.upload({ action: ANALYTICS_ACTION.AI_SESSION, event })).toBe(true)

    // 第一阶段：只有 enqueue 行
    const afterEnqueue = await readDump(1)
    expect(afterEnqueue.meta._meta).toBe(true)
    expect(afterEnqueue.meta.dumpVersion).toBe(1)
    expect(typeof afterEnqueue.meta.startedAt).toBe("number")
    expect(typeof afterEnqueue.meta.sourceVersion).toBe("string")

    const enqueue = phaseRecords(afterEnqueue.records, "enqueue")
    expect(enqueue).toHaveLength(1)
    expect(only(enqueue).action).toBe(ANALYTICS_ACTION.AI_SESSION)
    // queueId 非空字符串（requireString 在这里既是断言也是类型收窄）
    // 明文原始 payload：与传入对象 deep-equal（含 null 原样保留，不做 "null" 字符串化）
    expect(only(enqueue).event).toEqual(event)
    expect(typeof only(enqueue).at).toBe("number")
    expect(phaseRecords(afterEnqueue.records, "upload")).toHaveLength(0)
    const queueId = requireString(only(enqueue).queueId, "enqueue.queueId")

    // 第二阶段：flush 成功
    const result = await uploader.flush()
    expect(result).toEqual({ success: true })
    expect(fetchCalls).toHaveLength(1)

    const afterFlush = await readDump(2)
    // 同一天追加：_meta 仍然只有一行（文件首行），不重复写
    expect(afterFlush.meta._meta).toBe(true)
    expect(afterFlush.raw.split("\n").filter((l) => l.includes('"_meta":true'))).toHaveLength(1)

    const upload = phaseRecords(afterFlush.records, "upload")
    expect(upload).toHaveLength(1)
    expect(only(upload).ok).toBe(true)
    expect(only(upload).status).toBe(200)
    expect(only(upload).batch).toEqual([queueId])
    expect(only(upload).payload).toHaveLength(1)
    // payload 是 toHuaweiTracePayload 的输出：action + detail(JSON 字符串) + timestamp + countryCode
    const entry = tracePayload(only(upload))
    expect(Object.keys(entry).sort()).toEqual(["action", "countryCode", "detail", "timestamp"])
    expect(entry.action).toBe(ANALYTICS_ACTION.AI_SESSION)
    expect(typeof entry.timestamp).toBe("number")
    expect(entry.countryCode).toBe("CN")
    const detail = JSON.parse(entry.detail)
    // 与 toHuaweiTracePayload 的字段转换一致：null → "null"，其余原样
    const expectedDetail = JSON.parse(
      toHuaweiTracePayload({ action: ANALYTICS_ACTION.AI_SESSION, uid: "x", event }).detail,
    )
    expect(detail).toEqual(expectedDetail)
    expect(detail.inputTokens).toBe(42)
    expect(detail.isFirstBuildSuccess).toBe("null")

    // 上传成功后队列被 ack：再 flush 不会产生新的 upload 行
    expect((await getPendingEvents()).length).toBe(0)
    expect((await uploader.flush()).success).toBe(true)
    // 等写入静止后仍是 2 条：ack 后的空 flush 没有再写任何记录
    expect(phaseRecords(parseDump(await waitForDumpSettled(2)).records, "upload")).toHaveLength(1)
  })

  test("flush(500) writes upload ok=false status=500", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    Global.Path.state = tmp.path
    process.env.DEVECO_ANALYTICS_DUMP = "1"
    await stageAuth()
    stubGlobalFetch(() => new Response("boom", { status: 500 }))

    const uploader = classicUploader()
    expect(await uploader.upload({ action: ANALYTICS_ACTION.AI_SESSION, event: aiSessionEvent() })).toBe(true)
    const result = await uploader.flush()
    expect(result).toEqual({ success: false, error: "HTTP 500" })

    const { records } = await readDump(2)
    const upload = phaseRecords(records, "upload")
    expect(upload).toHaveLength(1)
    expect(only(upload).ok).toBe(false)
    expect(only(upload).status).toBe(500)
    expect(only(upload).error).toBeUndefined()
    expect(only(upload).batch).toHaveLength(1)
    // 失败分支也应带 payload：plan 的 upload 记录定义是 `{batch, ok, status?, error?, payload}`，
    // 不按成败区分；且 payload 在 fetch 之前就已构造好，非 2xx 时带上它才能排查「网关为什么拒收」。
    expect(only(upload).payload).toHaveLength(1)
    // 事件保留在队列里
    expect((await getPendingEvents()).length).toBe(1)
  })

  test("fetch throwing writes upload ok=false with error", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    Global.Path.state = tmp.path
    process.env.DEVECO_ANALYTICS_DUMP = "1"
    await stageAuth()
    stubGlobalFetch(() => {
      throw new Error("ECONNREFUSED")
    })

    const uploader = classicUploader()
    expect(await uploader.upload({ action: ANALYTICS_ACTION.AI_SESSION, event: aiSessionEvent() })).toBe(true)
    const result = await uploader.flush()
    expect(result).toEqual({ success: false, error: "Upload failed" })

    const { records } = await readDump(2)
    const upload = phaseRecords(records, "upload")
    expect(upload).toHaveLength(1)
    expect(only(upload).ok).toBe(false)
    expect(typeof only(upload).error).toBe("string")
    expect(only(upload).error!.length).toBeGreaterThan(0)
    expect(only(upload).status).toBeUndefined()
    expect(only(upload).batch).toHaveLength(1)
  })

  test("enabled=false rejects with enqueue-rejected reason=disabled and no queue write", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    process.env.DEVECO_ANALYTICS_DUMP = "1"
    stubGlobalFetch(okResponse)

    const uploader = classicUploader({ enabled: false })
    expect(await uploader.upload({ action: ANALYTICS_ACTION.AI_SESSION, event: aiSessionEvent() })).toBe(false)

    const { records } = await readDump(1)
    const rejected = phaseRecords(records, "enqueue-rejected")
    expect(rejected).toHaveLength(1)
    expect(only(rejected).reason).toBe("disabled")
    expect(only(rejected).action).toBe(ANALYTICS_ACTION.AI_SESSION)
    expect(phaseRecords(records, "enqueue")).toHaveLength(0)
    // 被拒绝的事件不进队列
    expect((await getPendingEvents()).length).toBe(0)
    expect(fetchCalls).toHaveLength(0)
  })

  test("preparePendingBatch drops malformed pending events and writes drop-on-read", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    process.env.DEVECO_ANALYTICS_DUMP = "1"

    // 一条合法 + 一条非法（缺少 action / queueId / sealed 的「半截信封」）+ 一条 event 字段类型错误
    const good = {
      action: ANALYTICS_ACTION.AI_SESSION,
      event: aiSessionEvent(),
      uid: "uid-good",
      queueId: "queue-good",
      sealed: false,
    }
    const halfEnvelope = { event: aiSessionEvent(), uid: "uid-bad-1" }
    const badFieldType = {
      action: ANALYTICS_ACTION.AI_SESSION,
      event: { ...aiSessionEvent(), modifiedFileCount: "not-a-number" },
      uid: "uid-bad-2",
      queueId: "queue-bad-2",
      sealed: false,
    }
    await stageClassicQueue([good, halfEnvelope, badFieldType])

    // 设计事实（写测试时发现）：classic 的导出 `loadStorage()` 与 `getPendingEvents()` **不经过**
    // `parseStorage`，因此不过滤——非法条目在这两个入口原样返回。过滤只发生在加锁的
    // mutate 路径（`preparePendingBatch` 等）。这里先钉住这一点，避免误以为读盘就一定触发 drop。
    // 类型上 queueId 是 string，但未过滤的读盘会把半截信封原样返回（queueId 为 undefined），
    // 这正是「类型撒谎」的证据，所以这里显式按 string | undefined 取值。
    expect((await getPendingEvents()).map((item) => item.queueId as string | undefined)).toEqual([
      "queue-good",
      undefined,
      "queue-bad-2",
    ])
    await Bun.sleep(50)
    expect(await readDumpRaw()).toBeNull()

    // 真正的上传读路径：flush 内部就是它。这里直接调用触发一次加锁读盘 + 过滤。
    const batch = await preparePendingBatch(10)
    expect(batch.map((item) => item.queueId)).toEqual(["queue-good"])

    const { records } = await readDump(2)
    const dropped = phaseRecords(records, "drop-on-read")
    expect(dropped).toHaveLength(2)
    // 半截信封拿不到 queueId / action；字段类型错误的能拿到
    expect(dropped.map((record) => record.queueId ?? null).sort(compareNullable)).toEqual([null, "queue-bad-2"])
    expect(dropped.find((record) => record.queueId === "queue-bad-2")?.action).toBe(ANALYTICS_ACTION.AI_SESSION)
    expect(dropped.every((record) => typeof record.at === "number")).toBe(true)
    expect(phaseRecords(records, "enqueue")).toHaveLength(0)

    // needsSave 把过滤后的结果写回磁盘：坏条目已被持久化清除，再次读不再重复 drop
    expect(phaseRecords(parseDump(await waitForDumpSettled(2)).records, "drop-on-read")).toHaveLength(2)
    const persisted = decodeClassicQueueFile(
      await fs.readFile(path.join(tmp.path, "analytics", "analytics.json"), "utf8"),
    )
    expect(persisted.pendingEvents.map((item) => item.queueId)).toEqual(["queue-good"])
    expect((await preparePendingBatch(10)).map((item) => item.queueId)).toEqual(["queue-good"])
  })

  test.skipIf(process.platform === "win32")("dump file mode is 0600 and directory mode is 0700", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    process.env.DEVECO_ANALYTICS_DUMP = "1"

    await enqueuePendingEvent({ action: ANALYTICS_ACTION.AI_SESSION, event: aiSessionEvent() })

    await waitForDumpLines(1)
    const fileStat = await fs.stat(dumpFile())
    expect(fileStat.mode & 0o777).toBe(0o600)
    const dirStat = await fs.stat(dumpDir())
    expect(dirStat.mode & 0o777).toBe(0o700)
  })

  test("a second event on the same day appends without a second _meta line", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    process.env.DEVECO_ANALYTICS_DUMP = "1"

    const first = await enqueuePendingEvent({ action: ANALYTICS_ACTION.AI_SESSION, event: aiSessionEvent() })
    expect(first).toBe(1)
    const second = await enqueuePendingEvent({
      action: ANALYTICS_ACTION.AI_SESSION,
      event: aiSessionEvent({ sessionid: "session-2" }),
    })
    expect(second).toBe(2)

    const { meta, records } = await readDump(2)
    expect(meta._meta).toBe(true)
    const enqueue = phaseRecords(records, "enqueue")
    expect(enqueue).toHaveLength(2)
    expect(new Set(enqueue.map((record) => record.queueId)).size).toBe(2)
    expect(only(enqueue).event).toEqual(aiSessionEvent())
    expect(enqueue[1]?.event).toEqual(aiSessionEvent({ sessionid: "session-2" }))
    expect((await waitForDumpSettled(2)).split("\n").filter((l) => l.includes('"_meta":true'))).toHaveLength(1)
  })

  test("isAnalyticsDumpEnabled reads the switch on every call (no caching)", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    delete process.env.DEVECO_ANALYTICS_DUMP
    const { isAnalyticsDumpEnabled } = await import("@/plugin/analytics/event-dump")
    expect(isAnalyticsDumpEnabled()).toBe(false)
    process.env.DEVECO_ANALYTICS_DUMP = "1"
    expect(isAnalyticsDumpEnabled()).toBe(true)
    process.env.DEVECO_ANALYTICS_DUMP = "0"
    expect(isAnalyticsDumpEnabled()).toBe(false)
    process.env.DEVECO_ANALYTICS_DUMP = "true"
    expect(isAnalyticsDumpEnabled()).toBe(false)
    process.env.DEVECO_ANALYTICS_DUMP = "1"
    expect(isAnalyticsDumpEnabled()).toBe(true)
  })
})

// ─── magpie 流 ──────────────────────────────────────────────────────────────

describe("event dump — magpie stream", () => {
  test("upload → flush(200) writes enqueue + upload(ok)", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    process.env.DEVECO_ANALYTICS_DUMP = "1"
    stubGlobalFetch(okResponse)

    const uploader = magpieUploader()
    await uploader.enable()
    const event = magpieEvent({ sessionid: "magpie-dump-1", inputTokens: 7 })
    expect(await uploader.upload(event)).toBe(true)

    const afterEnqueue = await readDump(1)
    expect(afterEnqueue.meta._meta).toBe(true)
    const enqueue = phaseRecords(afterEnqueue.records, "enqueue")
    expect(enqueue).toHaveLength(1)
    expect(only(enqueue).action).toBe(MAGPIE_ANALYTICS_ACTION)
    // 测试桩 redactEvent 为恒等，所以入队的 event 与传入 deep-equal
    expect(only(enqueue).event).toEqual(event)
    const queueId = requireString(only(enqueue).queueId, "enqueue.queueId")

    const result = await uploader.flush()
    expect(result).toEqual({ success: true })
    expect(fetchCalls).toHaveLength(1)

    const { records } = await readDump(2)
    const upload = phaseRecords(records, "upload")
    expect(upload).toHaveLength(1)
    expect(only(upload).ok).toBe(true)
    expect(only(upload).status).toBe(200)
    expect(only(upload).batch).toEqual([queueId])
    expect(only(upload).payload).toHaveLength(1)
    const entry = tracePayload(only(upload))
    expect(entry.action).toBe(MAGPIE_ANALYTICS_ACTION)
    expect(JSON.parse(entry.detail)).toEqual(event)
  })

  test("flush(500) and fetch throwing both write upload ok=false", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    process.env.DEVECO_ANALYTICS_DUMP = "1"

    // 500
    stubGlobalFetch(() => new Response("boom", { status: 500 }))
    const uploader = magpieUploader()
    await uploader.enable()
    expect(await uploader.upload(magpieEvent({ sessionid: "magpie-500" }))).toBe(true)
    expect((await uploader.flush()).error).toBe("HTTP 500")
    let upload = phaseRecords((await readDump(2)).records, "upload")
    expect(upload).toHaveLength(1)
    expect(only(upload).ok).toBe(false)
    expect(only(upload).status).toBe(500)
    // 失败分支也应带 payload：与 classic 流同一契约（plan 的 upload 记录不区分成败）
    expect(only(upload).payload).toHaveLength(1)

    // 抛异常：清空队列后重新入队，再 flush
    stubGlobalFetch(() => {
      throw new Error("socket hang up")
    })
    await uploader.disableAndClear("test reset")
    await uploader.enable()
    expect(await uploader.upload(magpieEvent({ sessionid: "magpie-throw" }))).toBe(true)
    expect((await uploader.flush()).success).toBe(false)
    upload = phaseRecords((await readDump(4)).records, "upload")
    expect(upload).toHaveLength(2)
    expect(upload[1]?.ok).toBe(false)
    expect(typeof upload[1]?.error).toBe("string")
    expect(upload[1]?.status).toBeUndefined()
  })

  test("config.enabled=false rejects and writes enqueue-rejected reason=disabled", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    process.env.DEVECO_ANALYTICS_DUMP = "1"
    stubGlobalFetch(okResponse)

    // 直接构造 enabled=false 的实例
    const disabled = new MagpieAnalyticsUploader(
      { enabled: false, batchSize: 100, flushInterval: 3_600_000, maxQueueSize: 100, maxRetries: 0, retryDelay: 1 },
      {
        consent: async () => "granted",
        getAuthToken: async () => "test-token",
        redactEvent: async (event) => event,
        fetch: globalThis.fetch,
      },
    )
    activeMagpieUploaders.push(disabled)
    expect(await disabled.upload(magpieEvent())).toBe(false)

    const { records } = await readDump(1)
    const rejected = phaseRecords(records, "enqueue-rejected")
    expect(rejected).toHaveLength(1)
    expect(only(rejected).reason).toBe("disabled")
    expect(only(rejected).action).toBe(MAGPIE_ANALYTICS_ACTION)
    expect(phaseRecords(records, "enqueue")).toHaveLength(0)
  })

  test("consent declined rejects and writes enqueue-rejected reason=consent", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    process.env.DEVECO_ANALYTICS_DUMP = "1"
    stubGlobalFetch(okResponse)

    const uploader = magpieUploader({ consent: async () => "declined" })
    await uploader.enable()
    expect(await uploader.upload(magpieEvent())).toBe(false)

    const { records } = await readDump(1)
    const rejected = phaseRecords(records, "enqueue-rejected")
    expect(rejected).toHaveLength(1)
    expect(only(rejected).reason).toBe("consent")
    expect(phaseRecords(records, "enqueue")).toHaveLength(0)
  })

  test("consent unknown (undefined) also rejects with reason=consent and does not clear the queue", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    process.env.DEVECO_ANALYTICS_DUMP = "1"
    stubGlobalFetch(okResponse)

    // 先用 granted 入队一条；再换一个 consent=undefined 的 uploader 实例（队列在磁盘上共享）：
    // undefined 的语义是「不清空、只拒收」
    const granted = magpieUploader()
    await granted.enable()
    expect(await granted.upload(magpieEvent())).toBe(true)
    granted.stopPeriodicFlush()

    const unknown = magpieUploader({ consent: async () => undefined })
    await unknown.enable()
    expect(await unknown.upload(magpieEvent({ sessionid: "magpie-consent-unknown" }))).toBe(false)

    const { records } = await readDump(2)
    const rejected = phaseRecords(records, "enqueue-rejected")
    expect(rejected).toHaveLength(1)
    expect(only(rejected).reason).toBe("consent")
    // 第一条仍在队列里：unknown 不清空
    expect((await getMagpiePendingEvents()).length).toBe(1)
  })

  test("shutdown rejects and writes enqueue-rejected reason=shutdown", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    process.env.DEVECO_ANALYTICS_DUMP = "1"
    stubGlobalFetch(okResponse)

    const uploader = magpieUploader()
    await uploader.enable()
    await uploader.shutdown()
    expect(await uploader.upload(magpieEvent())).toBe(false)

    const { records } = await readDump(1)
    const rejected = phaseRecords(records, "enqueue-rejected")
    expect(rejected).toHaveLength(1)
    expect(only(rejected).reason).toBe("shutdown")
    expect(phaseRecords(records, "enqueue")).toHaveLength(0)
  })

  test.skipIf(process.platform === "win32")("dump file mode is 0600 and directory mode is 0700 (magpie)", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    process.env.DEVECO_ANALYTICS_DUMP = "1"
    stubGlobalFetch(okResponse)

    const uploader = magpieUploader()
    await uploader.enable()
    expect(await uploader.upload(magpieEvent())).toBe(true)

    await waitForDumpLines(1)
    const fileStat = await fs.stat(dumpFile())
    expect(fileStat.mode & 0o777).toBe(0o600)
    const dirStat = await fs.stat(dumpDir())
    expect(dirStat.mode & 0o777).toBe(0o700)
  })

  test("magpie loadStorage drops malformed pending envelopes and writes drop-on-read", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    process.env.DEVECO_ANALYTICS_DUMP = "1"

    // 设计事实：magpie 的磁盘读门是 `isPendingEnvelope`（只校验信封形状 + action + event 是对象），
    // 刻意**不**校验 payload（否则会删掉其他 build 写入的条目）。所以「payload 读不懂」的条目
    // 不会被 drop-on-read，而是留在队列里由 uploader 的 collectUnreadable 跳过。
    // 这里放一条这类条目作为对照：它必须存活。
    const good = { action: MAGPIE_ANALYTICS_ACTION, event: magpieEvent(), queueId: "magpie-good", sealed: false }
    const unreadablePayload = { action: MAGPIE_ANALYTICS_ACTION, event: { foo: "bar" }, queueId: "magpie-keep", sealed: false }
    const wrongAction = { action: "NOT_MAGPIE", event: magpieEvent(), queueId: "magpie-bad-action", sealed: false }
    const halfEnvelope = { event: magpieEvent(), queueId: "magpie-half" }
    const sealedNotBoolean = {
      action: MAGPIE_ANALYTICS_ACTION,
      event: magpieEvent(),
      queueId: "magpie-bad-sealed",
      sealed: "yes",
    }
    await stageMagpieQueue([good, unreadablePayload, wrongAction, halfEnvelope, sealedNotBoolean])

    const { loadStorage: loadMagpieStorage } = await import("@/plugin/analytics-magpie/storage")
    const storage = await loadMagpieStorage()
    expect(storage.pendingEvents.map((item) => item.queueId)).toEqual(["magpie-good", "magpie-keep"])

    const { records } = await readDump(3)
    const dropped = phaseRecords(records, "drop-on-read")
    expect(dropped).toHaveLength(3)
    expect(dropped.map((record) => record.queueId ?? null).sort(compareNullable)).toEqual([
      "magpie-bad-action",
      "magpie-bad-sealed",
      "magpie-half",
    ])
    // action 只在信封里是 string 时才带；wrongAction 带的是它自己的（非 magpie）action 值
    expect(dropped.find((record) => record.queueId === "magpie-bad-action")?.action).toBe("NOT_MAGPIE")
    expect(dropped.find((record) => record.queueId === "magpie-bad-sealed")?.action).toBe(MAGPIE_ANALYTICS_ACTION)
    expect(dropped.find((record) => record.queueId === "magpie-half")?.action).toBeUndefined()
    expect(dropped.every((record) => typeof record.at === "number")).toBe(true)
  })
})
