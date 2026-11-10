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
 *
 * 保留策略：单文件超过 50MiB 当天停写；文件名日期早于「今天 − 7 天」的文件会被删除
 * （每个进程每天在首次写入前扫描一次，见 sweepExpiredDumpFiles）。
 */

const DUMP_DIR_NAME = "dump"
const DUMP_FILE_PREFIX = "events-"
const DUMP_FILE_SUFFIX = ".jsonl"
/** 单文件上限：超过即停写，避免长时间开着开关把磁盘写满。 */
const DUMP_MAX_BYTES = 50 * 1024 * 1024
/** 保留天数（硬过期）：文件名日期早于「今天 − N 天」的 dump 文件在下次写入前被删除。 */
const DUMP_RETENTION_DAYS = 7
/** 只清理本模块自己写出的文件：events-YYYY-MM-DD.jsonl，其它文件名一律不碰。 */
const DUMP_FILE_PATTERN = /^(\d{4})-(\d{2})-(\d{2})$/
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

/** 进程级一次性 flag：超限 WARN 只打一次，避免 flush 周期把终端刷爆。 */
let warnedOverflow = false
/** 上次执行过期扫描的本地日期（YYYY-MM-DD）。每个进程每天最多扫一次，避免每条事件都 readdir。 */
let lastSweepDateKey: string | undefined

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
 * 文件名是否属于本模块的 dump 文件、且日期早于 cutoffKey（YYYY-MM-DD）。
 * 日期字符串是定宽的，字典序等于时间序，可以直接比较。
 */
function isExpiredDumpFile(name: string, cutoffKey: string): boolean {
  if (!name.startsWith(DUMP_FILE_PREFIX) || !name.endsWith(DUMP_FILE_SUFFIX)) return false
  const date = name.slice(DUMP_FILE_PREFIX.length, -DUMP_FILE_SUFFIX.length)
  return DUMP_FILE_PATTERN.test(date) && date < cutoffKey
}

/**
 * 删除过期 dump 文件。硬过期：文件名日期早于「今天 − DUMP_RETENTION_DAYS」即删。
 *
 * - 每个进程每个本地日期最多执行一次（开关打开才会走到这里，所以关着开关时不会清理）；
 * - 只按文件名里的日期判断，不看 mtime：文件是追加写的，mtime 永远是「最后一次写入」，
 *   用它会删不掉很早创建但最近还在追加的文件；
 * - 文件名不匹配本模块格式的一律不碰；单个文件删除失败只跳过它。
 *
 * 返回删除的文件名，便于测试断言；任何异常都吞掉——清理失败不能影响写入主流程。
 */
export async function sweepExpiredDumpFiles(now = new Date()): Promise<string[]> {
  const cutoff = new Date(now.getFullYear(), now.getMonth(), now.getDate() - DUMP_RETENTION_DAYS)
  const cutoffKey = localDateKey(cutoff)
  try {
    const removed: string[] = []
    const dir = dumpDirectory()
    const expired = (await fs.readdir(dir)).filter((name) => isExpiredDumpFile(name, cutoffKey))
    for (const name of expired) {
      try {
        await fs.unlink(path.join(dir, name))
        removed.push(name)
      } catch {
        // 单个文件删不掉（权限、被占用）就跳过：下次扫描会再试。
      }
    }
    return removed
  } catch {
    // 目录不存在或读不出来：没有可清理的东西。
    return []
  }
}

async function thisDaySweep(now: Date): Promise<void> {
  const todayKey = localDateKey(now)
  if (lastSweepDateKey === todayKey) return
  lastSweepDateKey = todayKey
  await sweepExpiredDumpFiles(now)
}

/**
 * 把一条记录追加到当天的 JSONL 文件。内部吞掉一切异常。
 *
 * @param record 已构造好的记录；本函数只负责序列化与落盘
 */
export async function dumpAnalyticsEvent(record: AnalyticsDumpRecord): Promise<void> {
  if (!isAnalyticsDumpEnabled()) return
  // 开关打开时**不**打印横幅：它会混进 TUI / 子进程输出，看日志的人容易误以为打点出了故障。
  // 真要确认是否开启，看 <data>/analytics/dump/ 下当天的 jsonl 即可。
  try {
    const file = dumpFilePath(new Date(record.at))
    const fileSize = await currentFileSize(file)
    if (isOverLimit(fileSize)) return
    // 写入前做过期扫描，每个进程每天最多一次：过期文件积累一周也只多一次 readdir。
    await thisDaySweep(new Date(record.at))
    const line = JSON.stringify(record) + "\n"
    await fs.mkdir(dumpDirectory(), { recursive: true, mode: 0o700 })
    await appendRecord(file, line, record.at, fileSize)
  } catch {
    // dump 绝不能影响上传主流程：任何失败都静默。
  }
}
