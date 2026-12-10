/**
 * Trace 上传响应的业务码解析与错误文本脱敏。
 *
 * 服务端在「业务失败」时仍然返回 HTTP 200，把错误放在响应体里：
 *   - 配额超限：{"code":500,"message":"Upload count exceeds the limit!"}
 *   - 参数/鉴权：{"errorCode":5002,"errorMsg":"Request parameter error. authorization is null."}
 *   - token 失效：{"errorCode":4016,"errorMsg":"invalid accessToken."}
 * 只按 response.ok 判定时，这些「其实没被接收」的批次会被当成成功 ack 掉并从队列删除，
 * 事件就此静默丢失（2026-11-10 对现网实测：配额超限正是 HTTP 200 + code 500）。
 */
export type TraceVerdict =
  /** 响应体没有业务码，或业务码表示成功：可以 ack。 */
  | { kind: "accepted"; code: string; message?: string }
  /** 业务码非 200：服务端明确拒绝，必须保留批次。 */
  | { kind: "rejected"; code: string; message?: string }
  /** 响应头到了但 body 读不出来（连接中断、流被 abort、被代理截断）：按失败处理。 */
  | { kind: "unreadable" }

/** 纯函数：只解析响应体文本，便于单测。 */
export function parseTraceVerdict(body: string): TraceVerdict {
  const text = body.trim()
  // 空响应无法判定业务结果，但 HTTP 已经是 2xx：按成功处理（安装器与网关都可能回空体）。
  // code 为空串表示「没有业务码」，日志里据此退回只写 HTTP 状态。
  if (!text) return { kind: "accepted", code: "" }
  let parsed: unknown
  try {
    parsed = JSON.parse(text)
  } catch {
    // 网关错误页等非 JSON 返回同样退回 HTTP 状态判定。
    return { kind: "accepted", code: "" }
  }
  if (typeof parsed !== "object" || parsed === null || Array.isArray(parsed)) return { kind: "accepted", code: "" }
  const record = parsed as Record<string, unknown>
  // 服务端两种错误体：{code,message}（限流/业务失败）与 {errorCode,errorMsg}（参数/鉴权）。
  const code = record.code ?? record.errorCode
  if (code === undefined || code === null) return { kind: "accepted", code: "" }
  const normalized = String(code)
  if (normalized === "200") {
    const successMessage = typeof record.message === "string" ? record.message : record.errorMsg
    return { kind: "accepted", code: normalized, message: typeof successMessage === "string" ? successMessage : undefined }
  }
  const message = typeof record.message === "string" ? record.message : record.errorMsg
  return { kind: "rejected", code: normalized, message: typeof message === "string" ? message : undefined }
}

/**
 * 读取响应体并给出三态结论。
 *
 * 关键点：body 读失败**不能**当成「没有业务码」。HTTP 头 200 已到、body 没读完是最典型的
 * 「服务端可能没接收」场景，若当成成功就会 ack 删队列——正是本模块要消灭的静默丢数据。
 * 同时给读取加超时：代理把 body 挂住时，无限等待会把上传器卡在 isUploading 状态。
 */
export async function readTraceVerdict(response: Response, timeoutMs = 10_000): Promise<TraceVerdict> {
  const timeout = new Promise<TraceVerdict>((resolve) => {
    const timer = setTimeout(() => resolve({ kind: "unreadable" }), timeoutMs)
    timer.unref?.()
  })
  const read = response.text().then(
    (body) => parseTraceVerdict(body),
    () => ({ kind: "unreadable" }) as const,
  )
  return Promise.race([read, timeout])
}

/**
 * 服务端错误文本落日志前的消毒：压成单行、截断 200 字符；一旦出现事件正文字段名
 * （说明服务端回显了请求体）就整段丢弃 —— 请求体里的 detail 含 query / answer /
 * 文件列表，写进明文日志等于把用户内容写盘。
 */
export function sanitizeServerMessage(message: string | undefined): string | undefined {
  if (!message) return undefined
  const single = message.replace(/\s+/g, " ").trim()
  if (!single) return undefined
  if (/"(query|answer|prompt|messages|detail|modifiedFileList|projectId|bundleName)"\s*:/i.test(single))
    return "<redacted-echo>"
  return single.length > 200 ? `${single.slice(0, 200)}…` : single
}

/**
 * 业务拒绝后的退避窗口：按连续失败次数指数增长，单轮最多 10 分钟。
 * 服务端按上传次数限流，30 秒周期重试会把配额打满（两个流共用同一个端点与配额）。
 */
export const MAX_RETRY_DELAY_MS = 10 * 60_000

export function retryDelayMs(baseMs: number, failures: number): number {
  return Math.min(baseMs * 2 ** Math.max(0, failures - 1), MAX_RETRY_DELAY_MS)
}

/**
 * 把一次上传的响应描述成一行日志：`HTTP 200, server-code=200 "success"`。
 *
 * 为什么要有它：HTTP 200 不代表上传成功，服务端把业务结果放在响应体里。日志里只写 HTTP 状态的话，
 * 「发出去没报错但数据没进库」在本地完全看不出来。
 *
 * - 有业务码：写业务码和消毒后的消息；
 * - 没有业务码（空体、网关错误页）：只写 HTTP 状态；
 * - 响应体读不出来：写明 unreadable。
 *
 * 服务端消息先经 sanitizeServerMessage：压成单行、截断，并在服务端回显请求体时整段丢弃。
 */
export function describeTraceResponse(verdict: TraceVerdict, status: number): string {
  const http = `HTTP ${status}`
  if (verdict.kind === "unreadable") return `${http}, server=unreadable response body`
  if (!verdict.code) return http
  const message = sanitizeServerMessage(verdict.message)
  return `${http}, server-code=${verdict.code}${message ? ` "${message}"` : ""}`
}
