/**
 * event-dump 黑盒测试：只走 dumpAnalyticsEvent + 重定向 Global.Path.data。
 *
 * 模块级 flag（enabled / overflow WARN 只打一次）是进程级的，bun 默认 --isolate
 * 会给每个文件独立模块实例，所以本文件内的 flag 状态由测试顺序承担：
 * "开关开：写一条" 必须是第一个打开开关的测试，才能断言 console.error 被调一次。
 */
import { afterEach, beforeEach, describe, expect, spyOn, test } from "bun:test"
import fs from "node:fs/promises"
import path from "node:path"
import { Global } from "@opencode-ai/core/global"
import { dumpAnalyticsEvent, isAnalyticsDumpEnabled, sweepExpiredDumpFiles } from "@/plugin/analytics/event-dump"
import { tmpdir } from "../../fixture/fixture"

const originalDataDir = Global.Path.data

function dumpDir(root: string): string {
  return path.join(root, "analytics", "dump")
}

/** 当天文件名（本地时区），与实现里的 localDateKey 同算法。 */
function todayFile(root: string): string {
  const now = new Date()
  const key = `${now.getFullYear()}-${String(now.getMonth() + 1).padStart(2, "0")}-${String(now.getDate()).padStart(2, "0")}`
  return path.join(dumpDir(root), `events-${key}.jsonl`)
}

async function readLines(file: string): Promise<string[]> {
  return (await fs.readFile(file, "utf8")).split("\n").filter((line) => line.length > 0)
}

/** 按下标取并做越界检查，代替 `arr[i]!`（expect 不会因 `!` 失败，这个会）。 */
function itemAt<T>(items: readonly T[], index: number): T {
  const item = items[index]
  if (item === undefined) throw new Error(`expected item at index ${index}, got length ${items.length}`)
  return item
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value)
}

/** 解析一行 jsonl 为对象；不是对象直接抛（比 `JSON.parse(x) as T` 诚实）。 */
function parseRecord(line: string): Record<string, unknown> {
  const parsed: unknown = JSON.parse(line)
  if (!isRecord(parsed)) throw new Error(`dump line is not an object: ${line}`)
  return parsed
}

beforeEach(() => {
  delete process.env.DEVECO_ANALYTICS_DUMP
})

afterEach(() => {
  delete process.env.DEVECO_ANALYTICS_DUMP
  Global.Path.data = originalDataDir
})

describe("isAnalyticsDumpEnabled", () => {
  test("默认关闭，每次调用时读环境变量（不缓存）", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    expect(isAnalyticsDumpEnabled()).toBe(false)
    process.env.DEVECO_ANALYTICS_DUMP = "1"
    expect(isAnalyticsDumpEnabled()).toBe(true)
    process.env.DEVECO_ANALYTICS_DUMP = "true"
    expect(isAnalyticsDumpEnabled()).toBe(false)
  })
})

describe("dumpAnalyticsEvent", () => {
  test("开关关：不创建 dump 目录、不写任何文件", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    await dumpAnalyticsEvent({ at: Date.now(), phase: "enqueue", action: "x" })
    // oxlint-disable-next-line typescript-eslint(await-thenable) -- bun 的 expect().rejects/.resolves 返回 thenable，await 是正确用法
    await expect(fs.stat(dumpDir(tmp.path))).rejects.toMatchObject({ code: "ENOENT" })
  })

  test("开关开：首行 _meta、第二行 record、文件 0600、目录 0700，且不打印任何提示", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    process.env.DEVECO_ANALYTICS_DUMP = "1"
    const errorSpy = spyOn(console, "error").mockImplementation(() => undefined)
    try {
      const at = Date.now()
      await dumpAnalyticsEvent({ at, phase: "enqueue", action: "DevEcoCodeSession", queueId: "q-1", event: { a: 1 } })
      const file = todayFile(tmp.path)
      const lines = await readLines(file)
      expect(lines).toHaveLength(2)
      const meta = parseRecord(itemAt(lines, 0))
      expect(meta).toMatchObject({ _meta: true, dumpVersion: 1, startedAt: at })
      expect(typeof meta.sourceVersion).toBe("string")
      expect(parseRecord(itemAt(lines, 1))).toEqual({ at, phase: "enqueue", action: "DevEcoCodeSession", queueId: "q-1", event: { a: 1 } })
      // Windows 的 ACL 不映射为 Unix 0600/0700；内容、无提示等断言仍跨平台执行。
      if (process.platform !== "win32") {
        const fileMode = (await fs.stat(file)).mode & 0o777
        const dirMode = (await fs.stat(dumpDir(tmp.path))).mode & 0o777
        expect(fileMode).toBe(0o600)
        expect(dirMode).toBe(0o700)
      }
      // 开关打开不应有任何输出：横幅会混进 TUI / 子进程日志，容易被误读成打点故障。
      expect(errorSpy).not.toHaveBeenCalled()
    } finally {
      errorSpy.mockRestore()
    }
  })

  test("同一天追加：不重复 _meta，变成 3 行", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    process.env.DEVECO_ANALYTICS_DUMP = "1"
    await dumpAnalyticsEvent({ at: Date.now(), phase: "enqueue", queueId: "q-1" })
    await dumpAnalyticsEvent({ at: Date.now(), phase: "upload", batch: ["q-1"], ok: true })
    const lines = await readLines(todayFile(tmp.path))
    expect(lines).toHaveLength(3)
    expect(parseRecord(itemAt(lines, 0))._meta).toBe(true)
    expect(parseRecord(itemAt(lines, 1)).phase).toBe("enqueue")
    expect(parseRecord(itemAt(lines, 2)).phase).toBe("upload")
  })

  test("并发首次写入：两个 void 并发只产生一个 _meta", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    process.env.DEVECO_ANALYTICS_DUMP = "1"
    await Promise.all([
      dumpAnalyticsEvent({ at: Date.now(), phase: "enqueue", queueId: "q-1" }),
      dumpAnalyticsEvent({ at: Date.now(), phase: "enqueue", queueId: "q-2" }),
    ])
    const lines = await readLines(todayFile(tmp.path))
    expect(lines.filter((line) => JSON.parse(line)._meta === true)).toHaveLength(1)
    expect(lines).toHaveLength(3)
  })

  test("上限：文件 ≥ 50MiB 时停写、大小不变、不抛、WARN 一次", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    process.env.DEVECO_ANALYTICS_DUMP = "1"
    const file = todayFile(tmp.path)
    await fs.mkdir(dumpDir(tmp.path), { recursive: true })
    // 稀疏文件：truncate 到 51MiB 不占真实磁盘块
    await fs.writeFile(file, "")
    await fs.truncate(file, 51 * 1024 * 1024)
    const before = (await fs.stat(file)).size
    const errorSpy = spyOn(console, "error").mockImplementation(() => undefined)
    try {
      await dumpAnalyticsEvent({ at: Date.now(), phase: "enqueue", queueId: "q-overflow" })
      expect((await fs.stat(file)).size).toBe(before)
      const overflowWarnings = errorSpy.mock.calls.filter((call) => String(call[0]).includes("exceeds"))
      expect(overflowWarnings).toHaveLength(1)
      expect(String(overflowWarnings[0]?.[0])).toContain("50MiB")
    } finally {
      errorSpy.mockRestore()
    }
  })

  test("边界：文件恰好等于上限也停写（>= 语义）", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    process.env.DEVECO_ANALYTICS_DUMP = "1"
    const file = todayFile(tmp.path)
    await fs.mkdir(dumpDir(tmp.path), { recursive: true })
    await fs.writeFile(file, "")
    await fs.truncate(file, 50 * 1024 * 1024)
    await dumpAnalyticsEvent({ at: Date.now(), phase: "enqueue" })
    expect((await fs.stat(file)).size).toBe(50 * 1024 * 1024)
  })

  test("内部异常：Global.Path.data 指向文件而非目录 → 不抛、不写", async () => {
    await using tmp = await tmpdir()
    const notADir = path.join(tmp.path, "plain-file")
    await fs.writeFile(notADir, "x")
    Global.Path.data = notADir
    process.env.DEVECO_ANALYTICS_DUMP = "1"
    // oxlint-disable-next-line typescript-eslint(await-thenable) -- bun 的 expect().rejects/.resolves 返回 thenable，await 是正确用法
    await expect(
      dumpAnalyticsEvent({ at: Date.now(), phase: "enqueue", queueId: "q-err" }),
    ).resolves.toBeUndefined()
  })

  test("内部异常：record 含 BigInt 时 JSON.stringify 抛 → 不向上抛", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    process.env.DEVECO_ANALYTICS_DUMP = "1"
    const record: Parameters<typeof dumpAnalyticsEvent>[0] = { at: Date.now(), phase: "enqueue", event: { big: 1n } }
    // oxlint-disable-next-line typescript-eslint(await-thenable) -- bun 的 expect().rejects/.resolves 返回 thenable，await 是正确用法
    await expect(dumpAnalyticsEvent(record)).resolves.toBeUndefined()
  })

  test("序列化失败不会留下半写文件（先 string 再 mkdir）", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    process.env.DEVECO_ANALYTICS_DUMP = "1"
    const record: Parameters<typeof dumpAnalyticsEvent>[0] = { at: Date.now(), phase: "enqueue", event: { big: 1n } }
    await dumpAnalyticsEvent(record)
    // oxlint-disable-next-line typescript-eslint(await-thenable) -- bun 的 expect().rejects/.resolves 返回 thenable，await 是正确用法
    await expect(fs.stat(dumpDir(tmp.path))).rejects.toMatchObject({ code: "ENOENT" })
  })
})

// 过期清理：直接调 sweepExpiredDumpFiles 并固定「今天」，不依赖进程级「每天只扫一次」的状态。
describe("event dump 过期清理（7 天硬过期）", () => {
  /** 造一个指定日期的 dump 文件。 */
  async function stageDumpFile(root: string, name: string): Promise<string> {
    const file = path.join(dumpDir(root), name)
    await fs.mkdir(dumpDir(root), { recursive: true })
    await fs.writeFile(file, "{}\n")
    return file
  }

  test("删除早于「今天 − 7 天」的文件，7 天内（含第 7 天）的保留", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    const today = new Date(2026, 11, 15)
    const expired = await stageDumpFile(tmp.path, "events-2026-12-07.jsonl")
    const boundary = await stageDumpFile(tmp.path, "events-2026-12-08.jsonl")
    const recent = await stageDumpFile(tmp.path, "events-2026-12-15.jsonl")

    const removed = await sweepExpiredDumpFiles(today)

    // 12-07 早于 12-08（今天 − 7 天），删除；12-08 是边界本身，保留。
    expect(removed).toEqual(["events-2026-12-07.jsonl"])
    // oxlint-disable-next-line typescript-eslint(await-thenable) -- bun 的 expect().rejects/.resolves 返回 thenable，await 是正确用法
    await expect(fs.stat(expired)).rejects.toMatchObject({ code: "ENOENT" })
    // oxlint-disable-next-line typescript-eslint(await-thenable) -- 同上
    await expect(fs.stat(boundary)).resolves.toBeDefined()
    // oxlint-disable-next-line typescript-eslint(await-thenable) -- 同上
    await expect(fs.stat(recent)).resolves.toBeDefined()
  })

  test("不碰非本模块命名格式的文件", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    const today = new Date(2026, 11, 15)
    const notes = await stageDumpFile(tmp.path, "notes-2020-01-01.txt")
    const noDate = await stageDumpFile(tmp.path, "events-manual.jsonl")
    const future = await stageDumpFile(tmp.path, "events-2099-01-01.jsonl")

    expect(await sweepExpiredDumpFiles(today)).toEqual([])

    // oxlint-disable-next-line typescript-eslint(await-thenable) -- 同上
    await expect(fs.stat(notes)).resolves.toBeDefined()
    // oxlint-disable-next-line typescript-eslint(await-thenable) -- 同上
    await expect(fs.stat(noDate)).resolves.toBeDefined()
    // oxlint-disable-next-line typescript-eslint(await-thenable) -- 同上
    await expect(fs.stat(future)).resolves.toBeDefined()
  })

  test("目录不存在时直接返回空，不抛", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    expect(await sweepExpiredDumpFiles(new Date(2026, 11, 15))).toEqual([])
  })

  test("写入前自动扫描：每个进程每天最多一次", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    process.env.DEVECO_ANALYTICS_DUMP = "1"
    // 同一进程里更早的用例已经触发过「今天」的扫描（模块级 lastSweepDateKey 已是今天），
    // 所以这里用一个「明天」的事件时间来触发新一天的扫描，验证的仍是写入前的自动清理。
    const tomorrow = new Date()
    tomorrow.setDate(tomorrow.getDate() + 1)
    const stale = await stageDumpFile(tmp.path, "events-2000-01-01.jsonl")

    await dumpAnalyticsEvent({ at: tomorrow.getTime(), phase: "enqueue", queueId: "q-1" })
    // oxlint-disable-next-line typescript-eslint(await-thenable) -- 同上
    await expect(fs.stat(stale)).rejects.toMatchObject({ code: "ENOENT" })

    // 同一天（上面那个「明天」）再放一个过期文件：该日期已经扫过，不会再删，等下一天或下一次进程启动。
    const staleAgain = await stageDumpFile(tmp.path, "events-2000-01-02.jsonl")
    await dumpAnalyticsEvent({ at: tomorrow.getTime(), phase: "enqueue", queueId: "q-2" })
    // oxlint-disable-next-line typescript-eslint(await-thenable) -- 同上
    await expect(fs.stat(staleAgain)).resolves.toBeDefined()
  })
})
