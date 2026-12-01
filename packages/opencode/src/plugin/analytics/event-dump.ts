import fs from "node:fs/promises"
import path from "node:path"
import { Global } from "@opencode-ai/core/global"

/**
 * 开发态事件落盘（JSONL dump）。
 *
 * 目的：没有云侧查看权限时，在本地直接看到每条上报事件的原始 payload。受
 * `DEVECO_ANALYTICS_DUMP=1` 控制，默认关闭；关闭时函数首行即返回，生产零开销。
 *
 * 硬约束：
 * - 绝不向上抛。dump 失败（磁盘满、路径是文件、权限不足…）只能吞掉，不能影响上传主流程。
 * - 不 import storage / uploader，避免循环依赖；调用方只传已构造好的 record。
 * - 路径在每次调用时从 `Global.Path.data` 求值，而不是模块顶层快照——测试会重定向它。
 *
 * 文件布局：`<data>/analytics/dump/events-YYYY-MM-DD.jsonl`，与 `<data>/analytics/log` 平级。
 * 首行 `_meta` 描述格式版本；之后每行一条 JSON。
 */

const DUMP_DIR_NAME = "dump"
const DUMP_FILE_PREFIX = "events-"
const DUMP_FILE_SUFFIX = ".jsonl"
/** 单文件上限：超过即停写，避免长时间开着开关把磁盘写满。 */
const DUMP_MAX_BYTES = 50 * 1024 * 1024
const DUMP_VERSION = 1

/**
 * 一条 dump 记录。`phase` 标明它是在流水线哪个位置被记下的，便于按阶段 grep。
 * 其余字段开放（`[key: string]: unknown`），因为不同 phase 带的上下文不同。
 */
export interface AnalyticsDumpRecord {
  /** 事件被记录时的 Unix 毫秒时间戳。 */
  at: number
  phase: "enqueue" | "enqueue-rejected" | "drop-on-read" | "upload"
  [key: string]: unknown
}

/**
 * 把读盘时被 envelope 校验拒绝的元素转成 drop-on-read 记录。
 *
 * 只做安全读取：`queueId` / `action` 是字符串才带上，读不到就**不带该字段**（而不是
 * 写 undefined）——dump 的读者用 `jq 'select(.queueId)'` 筛选时不该被 undefined 干扰。
 * 两条流（classic / magpie）的守卫完全相同，集中在这里避免各写一份。
 */
export function dropOnReadRecord(dropped: unknown, at = Date.now()): AnalyticsDumpRecord {
  const record: AnalyticsDumpRecord = { at, phase: "drop-on-read" }
  if (typeof dropped === "object" && dropped !== null) {
    if ("queueId" in dropped && typeof dropped.queueId === "string") record.queueId = dropped.queueId
    if ("action" in dropped && typeof dropped.action === "string") record.action = dropped.action
  }
  return record
}

/** 进程级一次性 flag：WARN 只打一次，避免 flush 周期把终端刷爆。 */
let warnedEnabled = false
let warnedOverflow = false

/** 每次调用时读环境变量（不缓存），方便测试和运行中切换。 */
export function isAnalyticsDumpEnabled(): boolean {
  return process.env.DEVECO_ANALYTICS_DUMP === "1"
}

/** 读 error.code 而不做类型断言：catch 变量是 unknown，用 `in` 收窄到带 code 的对象。 */
function errorCode(error: unknown): string | undefined {
  if (typeof error !== "object" || error === null || !("code" in error)) return undefined
  const code = error.code
  return typeof code === "string" ? code : undefined
}

/** `YYYY-MM-DD`，按本地时区——用户 `ls` 目录时看到的文件名应与本地日期一致。 */
function localDateKey(date: Date): string {
  const year = date.getFullYear()
  const month = String(date.getMonth() + 1).padStart(2, "0")
  const day = String(date.getDate()).padStart(2, "0")
  return `${year}-${month}-${day}`
}

function dumpDirectory(): string {
  return path.join(Global.Path.data, "analytics", DUMP_DIR_NAME)
}

function dumpFilePath(now: Date): string {
  return path.join(dumpDirectory(), `${DUMP_FILE_PREFIX}${localDateKey(now)}${DUMP_FILE_SUFFIX}`)
}

function metaLine(now: Date): string {
  return (
    JSON.stringify({
      _meta: true,
      dumpVersion: DUMP_VERSION,
      startedAt: now.getTime(),
      sourceVersion: typeof DEVECO_VERSION === "string" ? DEVECO_VERSION : "0.0.0",
    }) + "\n"
  )
}

/**
 * 追加写一行。首次创建文件时先写 `_meta` 并 chmod 0600。
 *
 * 并发说明：调用方用 `void` 触发、不 await，所以两个事件几乎同时到达时可能交错。
 * `_meta` 用 `flag: "ax"`（不存在才创建）保证只会写一次：先到者创建成功并写 meta，
 * 后到者拿 EEXIST 后走 append 分支。单次 `appendFile` 一行一写，不会互相撕裂。
 */
async function appendRecord(
  file: string,
  line: string,
  recordAt: number,
  fileSize: number | undefined,
): Promise<void> {
  if (fileSize === undefined) {
    try {
      const handle = await fs.open(file, "ax", 0o600)
      try {
        await handle.writeFile(metaLine(new Date(recordAt)), "utf8")
      } finally {
        await handle.close()
      }
    } catch (error) {
      // 并发创建时另一方已建好文件：直接追加即可。其他错误（EACCES 等）原样抛出，
      // 由 dumpAnalyticsEvent 的外层 try/catch 吞掉。
      if (errorCode(error) !== "EEXIST") throw error
    }
    // open 的 mode 受 umask 影响，显式 chmod 兜底。
    await fs.chmod(file, 0o600)
  }
  await fs.appendFile(file, line, { encoding: "utf8", mode: 0o600 })
}

/** 当天文件当前大小；不存在返回 undefined，其他错误原样抛出。 */
async function currentFileSize(file: string): Promise<number | undefined> {
  try {
    return (await fs.stat(file)).size
  } catch (error) {
    if (errorCode(error) !== "ENOENT") throw error
    return undefined
  }
}

/** 超过上限则返回 true 并只 WARN 一次（flush 周期会把终端刷爆）。 */
function isOverLimit(fileSize: number | undefined): boolean {
  if (fileSize === undefined || fileSize < DUMP_MAX_BYTES) return false
  if (!warnedOverflow) {
    warnedOverflow = true
    console.error(`[analytics-dump] file exceeds ${DUMP_MAX_BYTES / 1024 / 1024}MiB, dumping paused`)
  }
  return true
}

/**
 * 把一条记录追加到当天的 JSONL 文件。内部吞掉一切异常。
 *
 * @param record 已构造好的记录；本函数只负责序列化与落盘
 */
export async function dumpAnalyticsEvent(record: AnalyticsDumpRecord): Promise<void> {
  if (!isAnalyticsDumpEnabled()) return
  if (!warnedEnabled) {
    warnedEnabled = true
    console.error("[analytics-dump] enabled — do not use in production")
  }
  try {
    const file = dumpFilePath(new Date(record.at))
    const fileSize = await currentFileSize(file)
    if (isOverLimit(fileSize)) return
    const line = JSON.stringify(record) + "\n"
    await fs.mkdir(dumpDirectory(), { recursive: true, mode: 0o700 })
    await appendRecord(file, line, record.at, fileSize)
  } catch {
    // dump 绝不能影响上传主流程：任何失败都静默。
  }
}
