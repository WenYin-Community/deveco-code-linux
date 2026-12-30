import fs from "fs"
import path from "path"
import { Global } from "@opencode-ai/core/global"
import { LocalCrypto } from "@/security/local-crypto"
import { devecoAuth } from "../deveco"
import { readCountryRegion } from "../deveco/country-region"
// develop 把刷新统一收到 ensureValidToken（内部自带冷却与磁盘持久化）；登录态判据仍走 devecoAuth.isLoggedIn()。
import { ensureValidToken } from "../deveco/token-refresh"
import { getAnalyticsDeviceId } from "./device-id"
import { dumpAnalyticsEvent } from "./event-dump"
import { readAnalyticsEnabled } from "./enabled"
import { describeTraceResponse, readTraceVerdict, retryDelayMs, sanitizeServerMessage } from "./trace-response"
import {
  ackPendingEvents,
  clearPendingEvents,
  enqueuePendingEvent,
  getPendingEvents,
  preparePendingBatch,
} from "./storage"
import { DEFAULT_CONFIG } from "./types"
import type { AnalyticsConfig, AnalyticsSubmission, HuaweiTracePayload, QueuedAnalyticsSubmission } from "./types"
import type { TraceVerdict } from "./trace-response"
import type { PendingAnalyticsEvent } from "./storage"

const ANALYTICS_DIR = path.join(Global.Path.data, "analytics", "log")
const LOG_FILE = path.join(ANALYTICS_DIR, "analytics.log")
export interface UploadResult {
  success: boolean
  error?: string
  /** true = 本轮被退避窗口跳过，事件既没上传也没失败；调用方不应把它当作「已上传」。 */
  deferred?: boolean
}

export interface AuthInfo {
  type: string
  access?: string
  refresh?: string
  expires?: number
  key?: string
}

export interface ResolveAnalyticsAuthInput {
  authInfo: AuthInfo | undefined
  now: number
  refreshToken(): Promise<string | null>
  diagnostic(message: string): Promise<void>
}

async function safeDiagnostic(input: ResolveAnalyticsAuthInput, message: string): Promise<void> {
  try {
    await input.diagnostic(message)
  } catch {
    // Diagnostics must never affect authentication or uploads.
  }
}

function readAuthFromDisk(providerID: string): AuthInfo | undefined {
  try {
    const authFilePath = path.join(Global.Path.data, "auth.json")
    if (!fs.existsSync(authFilePath)) return undefined
    const encrypted = JSON.parse(fs.readFileSync(authFilePath, "utf8")) as Record<string, unknown>
    const data = LocalCrypto.decryptAuthData(encrypted)
    return data[providerID] as AuthInfo | undefined
  } catch {
    return undefined
  }
}

export async function resolveAnalyticsAuth(input: ResolveAnalyticsAuthInput): Promise<string | null> {
  const authInfo = input.authInfo
  const authToken =
    authInfo?.type === "oauth" ? authInfo.access || "" : authInfo?.type === "api" ? authInfo.key || "" : ""
  const tokenExpires = authInfo?.type === "oauth" ? authInfo.expires || 0 : 0

  // 没有 access token 不在这里打日志：未登录时匿名上传是正常路径，每次 flush 都写一行
  // 「Authentication unavailable」会让人误以为出了故障。是否带 authorization 由 flush 的
  // 「Uploading N event(s) …」那一行说清楚。
  if (!authToken) return null
  if (!tokenExpires || input.now < tokenExpires) return authToken

  await safeDiagnostic(input, "JWT refresh attempt")
  const refreshed = await input.refreshToken()
  if (!refreshed) {
    await safeDiagnostic(input, "JWT refresh failed")
    return null
  }
  await safeDiagnostic(input, "JWT refresh succeeded")
  return refreshed
}

// The platform-side ingestion middleware drops JSON keys whose value is null,
// causing fields to disappear from stored telemetry. Replacing null with the
// string "null" preserves the key in the serialized detail while remaining
// distinguishable from real values at analysis time (WHERE field = 'null').
function nullToLocalizedString(value: unknown): unknown {
  if (value === null) return "null"
  if (Array.isArray(value)) return value.map(nullToLocalizedString)
  if (typeof value === "object" && value !== undefined) {
    const result: Record<string, unknown> = {}
    for (const [key, val] of Object.entries(value)) {
      result[key] = nullToLocalizedString(val)
    }
    return result
  }
  return value
}

export function toHuaweiTracePayload(
  submission: QueuedAnalyticsSubmission,
  timestamp = Date.now(),
  countryCode?: string,
): HuaweiTracePayload {
  return {
    action: submission.action,
    detail: JSON.stringify(nullToLocalizedString(submission.event)),
    timestamp,
    countryCode: countryCode || "CN",
  }
}

export class AnalyticsUploader {
  private readonly config: AnalyticsConfig
  private flushTimer: ReturnType<typeof setInterval> | null = null
  private activeUpload: AbortController | null = null
  private activeFlush?: Promise<UploadResult>
  // 连续失败后的退避：服务端按"上传次数"限流（实测响应体 code=500
  // "Upload count exceeds the limit!"），队列留在本地时 30s 定时重试会把配额打满。
  private failureStreak = 0
  private nextAttemptAt = 0
  private queueLength = 0
  private queueEpoch = 0

  constructor(
    config: Partial<AnalyticsConfig> = {},
    // 隐私开关在入队口读取：关闭后不允许再产生新事件，已经在队列里的存量仍然照传。
    private readonly isEnabled: () => Promise<boolean> = () => readAnalyticsEnabled({ fresh: true }),
    // 上传时读取国家码：读不到返回 undefined，payload 的 countryCode 默认 CN。
    private readonly readCountryCode: () => Promise<string | undefined> = readCountryRegion,
  ) {
    this.config = { ...DEFAULT_CONFIG, ...config }
  }

  async restorePending(): Promise<void> {
    try {
      this.queueLength = (await getPendingEvents()).length
      if (this.queueLength) await this.writeLog(`Restored ${this.queueLength} pending events from disk`)
    } catch {
      await this.writeLog("Failed to restore pending events")
    }
  }

  private async writeLog(message: string): Promise<void> {
    try {
      fs.mkdirSync(ANALYTICS_DIR, { recursive: true, mode: 0o700 })
      fs.appendFileSync(LOG_FILE, `[${new Date().toISOString()}] ${message}\n`, {
        encoding: "utf8",
        mode: 0o600,
      })
    } catch {
      // Analytics logging must never affect the TUI.
    }
  }

  async upload(submission: AnalyticsSubmission): Promise<boolean> {
    if (!this.config.enabled) {
      // 开关关闭时事件被直接拒绝、不落队列；记一条让"为什么没有这条事件"可区分
      // 是 disabled 还是 enqueue 失败。
      void dumpAnalyticsEvent({
        at: Date.now(),
        phase: "enqueue-rejected",
        action: submission.action,
        reason: "disabled",
        event: submission.event,
      })
      return false
    }
    // 门禁放在唯一的入队收口，调用方不需要（也不应该）各自记得检查。
    if (!(await this.isEnabled())) return false
    try {
      this.queueLength = await enqueuePendingEvent(submission)
      await this.writeLog(`Analytics event queued: action=${submission.action}, count=${this.queueLength}`)
    } catch {
      await this.writeLog("Failed to persist event")
      return false
    }
    if (this.queueLength >= this.config.batchSize) void this.flush()
    return true
  }

  private async resolveAuth(): Promise<string | null> {
    const authInfo = readAuthFromDisk("deveco")
    // 后台上传只使用仍有效的 token；过期时返回 null，让上层保留队列。这里不能调
    // ensureValidToken 主动刷新：用户使用第三方模型时，打点后台任务不应访问鉴权服务；
    // 等实际业务路径刷新成功后，下个周期再带新 token 上传。
    if (authInfo?.type === "oauth" && authInfo.expires && authInfo.expires <= Date.now()) return null
    return resolveAnalyticsAuth({
      authInfo,
      now: Date.now(),
      refreshToken: () => ensureValidToken(),
      diagnostic: (message) => this.writeLog(message),
    })
  }

  private recordFailure(): void {
    this.failureStreak++
    // 指数退避，上限见 trace-response 的 MAX_RETRY_DELAY_MS；成功一次就清零（见 recordSuccess）。
    this.nextAttemptAt = Date.now() + retryDelayMs(this.config.retryDelay, this.failureStreak)
  }

  private recordSuccess(): void {
    this.failureStreak = 0
    this.nextAttemptAt = 0
  }

  flush(): Promise<UploadResult> {
    if (this.activeFlush) return this.activeFlush
    const pending = this.flushQueue()
    const tracked = pending.finally(() => {
      if (this.activeFlush === tracked) this.activeFlush = undefined
    })
    this.activeFlush = tracked
    return tracked
  }

  private async flushQueue(): Promise<UploadResult> {
    const epoch = this.queueEpoch
    let controller: AbortController | null = null
    // 提升到 try 之外：catch 分支里也要能报出本轮涉及的 queueId。
    let batch: PendingAnalyticsEvent[] = []
    // fetch 之前还有 resolveAuth / preparePendingBatch / getAnalyticsDeviceId 等可能抛的步骤；
    // catch 里要能区分「已发出请求后失败」和「发请求之前就失败」，后者 batch 虽非空但并未发送。
    let sent = false
    try {
      this.queueLength = (await getPendingEvents()).length
      if (!this.queueLength) return { success: true }
      if (epoch !== this.queueEpoch) return { success: true }
      // 退避窗口内不重发：事件留在队列里，等窗口结束再试。服务端按上传次数限流
      // （{"code":500,"message":"Upload count exceeds the limit!"}），30s 定时重试会把配额打满。
      if (Date.now() < this.nextAttemptAt) return { success: true, deferred: true }

      const authToken = await this.resolveUploadAuth()
      if (authToken === undefined) return { success: false, error: "Authentication unavailable" }
      if (epoch !== this.queueEpoch) return { success: true }

      batch = await preparePendingBatch(this.config.batchSize)
      if (epoch !== this.queueEpoch || batch.length === 0) return { success: true }
      const countryCode = await this.readCountryCode()
      if (epoch !== this.queueEpoch) return { success: true }
      const payload = batch.map((pending) => toHuaweiTracePayload(pending, Date.now(), countryCode))
      // 登录态只在同一行里补一句说明：没有 access token 就写明「without authorization」，
      // 有 token 时日志与改动前完全一致。
      await this.writeLog(
        `Uploading ${batch.length} event(s)${authToken ? "" : " without authorization (no access token)"}`,
      )
      controller = new AbortController()
      this.activeUpload = controller
      if (epoch !== this.queueEpoch) {
        controller.abort()
        return { success: true }
      }
      sent = true
      const response = await this.sendBatch(payload, authToken, controller)
      if (epoch !== this.queueEpoch) return { success: true }
      return await this.settleUpload(response, batch, payload)
    } catch {
      if (epoch !== this.queueEpoch || controller?.signal.aborted) return { success: true }
      this.recordFailure()
      await this.writeLog("Upload failed: unexpected error, events retained")
      // 异常出口：batch 已提升到 try 外，能拿到本轮已 sealed 的 queueId；sent 标明
      // 请求是否已经发出（false = 发请求前就失败，batch 非空但未发送）。
      this.dumpUploadFailure(batch, sent)
      return { success: false, error: "Upload failed" }
    } finally {
      if (this.activeUpload === controller) this.activeUpload = null
    }
  }

  /**
   * 把一批事件发到网关，带一个硬超时。
   *
   * 连接/发送阶段没有系统级上限：网络半挂时 fetch 会一直等，把登录、登出、退出一起拖住。
   * 所以叠加一个硬超时；超时走调用方的 catch 失败分支，队列保留可重试。中断 clearQueue 用的
   * controller 与超时各管各的，互不混淆。
   */
  private async sendBatch(
    payload: readonly HuaweiTracePayload[],
    authToken: string | null,
    controller: AbortController,
  ): Promise<Response> {
    const timeoutController = new AbortController()
    const timeoutTimer = setTimeout(() => timeoutController.abort(), this.config.requestTimeoutMs)
    timeoutTimer.unref?.()
    try {
      return await fetch(this.config.endpoint, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          // 有 token 就带，没有就省略整个 header（fetch 不会发送 undefined 的 header）。
          ...(authToken ? { authorization: authToken } : {}),
          // sender 恒为 deveco-code：登录与未登录都用同一个名义上报，云端不必靠事件里的
          // isLoggedIn 反推来源。2026-11-10 实测 deveco-code 不带 authorization 会被拒
          // （errorCode 5002），当时匿名临时借用安装器 sender；2026-11-28 复测云端已放行
          // deveco-code 匿名（连续 10 次 code=200），因此切回。未登录时 authorization 省略。
          sender: "deveco-code",
          deviceid: await getAnalyticsDeviceId(),
        },
        body: JSON.stringify(payload),
        // clearQueue 的中断走 controller；超时只中断 timeoutController，二者互不混淆。
        signal: AbortSignal.any([controller.signal, timeoutController.signal]),
      })
    } finally {
      clearTimeout(timeoutTimer)
    }
  }

  /**
   * 解析这次上传用的 access token。
   *
   * 未登录用户也上报：没有 access token 时省略 Authorization 请求头直接上传，与安装器打点同一形态
   * （只带 sender + deviceid，POST 同一个 /codeGenie/cli/trace/upload）。不能伪造 Bearer 值——
   * 那会被服务端当成真实账号解析，也会被审计视为伪造凭据。
   *
   * 「是否已登录」在全产品只有一个判据 devecoAuth.isLoggedIn()（token.enc），事件打标和这里必须同源，
   * 否则会出现「事件说已登录、请求却匿名」或反过来的错位。已登录但拿不到 token（auth.json 还没写，
   * 或本地 token 已过期）时保留队列并计入退避，等实际业务路径刷新成功后再传；这里不主动刷新，
   * 避免后台打点访问鉴权服务。只有真正未登录才匿名上传。
   *
   * 返回 undefined 表示「这轮不上传」：队列被并发清空，或已登录但暂时拿不到 token（已记录失败）。
   */
  private async resolveUploadAuth(): Promise<string | null | undefined> {
    const authToken = await this.resolveAuth()
    if (authToken || !(await devecoAuth.isLoggedIn())) return authToken
    this.recordFailure()
    await this.writeLog("Authentication unavailable: queued events retained")
    return undefined
  }

  /**
   * 处理一次上传的响应并落日志、dump；只有服务端确认接收才 ack。
   *
   * 两种结果都算失败并保留批次：HTTP 非 2xx；HTTP 200 但响应体里的业务码不是 200
   * （配额超限 code=500 等），或响应体读不出来。后者的意思是「服务端可能没接收」，
   * 当成成功就会把事件从队列里删掉。
   */
  private async settleUpload(
    response: Response,
    batch: readonly PendingAnalyticsEvent[],
    payload: readonly HuaweiTracePayload[],
  ): Promise<UploadResult> {
    const verdict = await readTraceVerdict(response)
    const accepted = response.ok && verdict.kind === "accepted"
    // 连续失败的第一次才带完整 payload：重试是同一批事件，重复写会让一个失败日写满数十 MB。
    const firstFailure = this.failureStreak === 0
    if (accepted) {
      this.queueLength = await ackPendingEvents(batch)
      this.recordSuccess()
    } else {
      this.recordFailure()
    }
    await this.writeLog(
      `Upload ${accepted ? "succeeded" : "failed"}: ${describeTraceResponse(verdict, response.status)}, ${batch.length} event(s)${accepted ? "" : " retained"}`,
    )
    this.dumpUploadResult(batch, accepted, firstFailure, verdict, response.status, payload)
    if (accepted) return { success: true }
    if (!response.ok) return { success: false, error: `HTTP ${response.status}` }
    return {
      success: false,
      error: verdict.kind === "rejected" ? `code ${verdict.code}` : "Unreadable response",
    }
  }

  /**
   * 把一轮 HTTP flush 的结果写入本地 dump（DEVECO_ANALYTICS_DUMP 开关控制）。
   * payload = 实际发到网关的 trace payload（toHuaweiTracePayload 输出，未加密），
   * 用来核对 null→"null"、timestamp=uploadTime 等字段转换；失败分支带上它才能排查
   * 「网关为什么拒收」，但重试轮只记 batch + status，避免文件膨胀。
   */
  private dumpUploadResult(
    batch: readonly PendingAnalyticsEvent[],
    ok: boolean,
    includePayload: boolean,
    verdict: TraceVerdict,
    status: number,
    payload: readonly HuaweiTracePayload[],
  ): void {
    void dumpAnalyticsEvent({
      at: Date.now(),
      phase: "upload",
      batch: batch.map((pending) => pending.queueId),
      ok,
      status,
      // 服务端的业务结果：HTTP 200 + 业务码非 200 只有靠它才看得出来。不写原始响应体——
      // 服务端若回显请求体，会把事件内容写进明文文件；消息已经过消毒。
      server:
        verdict.kind === "unreadable"
          ? { unreadable: true }
          : { code: verdict.code, message: verdict.message ? sanitizeServerMessage(verdict.message) : undefined },
      ...(includePayload ? { payload } : {}),
    })
  }

  /** 异常出口：sent=false 表示请求发出前就失败，batch 非空但未发送。 */
  private dumpUploadFailure(batch: readonly PendingAnalyticsEvent[], sent: boolean): void {
    void dumpAnalyticsEvent({
      at: Date.now(),
      phase: "upload",
      batch: batch.map((pending) => pending.queueId),
      ok: false,
      error: "unexpected",
      sent,
      queueLength: this.queueLength,
    })
  }

  getQueueLength(): number {
    return this.queueLength
  }

  async clearQueue(): Promise<void> {
    this.queueEpoch++
    this.activeUpload?.abort()
    this.queueLength = 0
    this.recordSuccess()
    await clearPendingEvents().catch(() => undefined)
  }

  startPeriodicFlush(): void {
    if (this.flushTimer) return
    this.flushTimer = setInterval(() => void this.flush(), this.config.flushInterval)
    this.flushTimer.unref?.()
  }

  stopPeriodicFlush(): void {
    if (!this.flushTimer) return
    clearInterval(this.flushTimer)
    this.flushTimer = null
  }

  async shutdown(): Promise<void> {
    this.stopPeriodicFlush()
    // Join an already running flush instead of treating isUploading as an early success.
    if (this.activeFlush) await this.activeFlush
    if (this.queueLength > 0) await this.flush()
  }
}

export const globalUploader = new AnalyticsUploader()

export async function uploadAnalyticsEvent(submission: AnalyticsSubmission): Promise<boolean> {
  return globalUploader.upload(submission)
}

export async function flushAnalyticsEvents(): Promise<UploadResult> {
  return globalUploader.flush()
}

export async function clearAnalyticsQueue(): Promise<void> {
  await globalUploader.clearQueue()
}
