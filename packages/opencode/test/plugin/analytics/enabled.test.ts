import { afterAll, afterEach, beforeEach, describe, expect, spyOn, test } from "bun:test"
import fs from "fs/promises"
import path from "path"
import { Global } from "@opencode-ai/core/global"
import { renameWithRetry } from "@opencode-ai/core/util/retry"
import { Filesystem } from "@/util/filesystem"
import { readAnalyticsEnabled } from "../../../src/plugin/analytics/enabled"
import { tmpdir } from "../../fixture/fixture"

const originalState = Global.Path.state
const originalReadJson = Filesystem.readJson
const originalDisable = process.env.DEVECO_DISABLE_ANALYTICS
delete process.env.DEVECO_DISABLE_ANALYTICS
let now: number
let clock: ReturnType<typeof spyOn>
let reader: ReturnType<typeof spyOn>

beforeEach(() => {
  now = 100
  clock = spyOn(process, "uptime").mockImplementation(() => now)
  reader = spyOn(Filesystem, "readJson")
})

afterEach(() => {
  clock.mockRestore()
  reader.mockRestore()
  Global.Path.state = originalState
})

afterAll(() => {
  if (originalDisable === undefined) delete process.env.DEVECO_DISABLE_ANALYTICS
  else process.env.DEVECO_DISABLE_ANALYTICS = originalDisable
})

function deferred() {
  let resolve!: () => void
  const promise = new Promise<void>((done) => {
    resolve = done
  })
  return { promise, resolve }
}

describe("readAnalyticsEnabled", () => {
  test("coalesces normal misses and starts the TTL when the read completes", async () => {
    await using tmp = await tmpdir()
    Global.Path.state = tmp.path
    const file = path.join(tmp.path, "kv.json")
    await Bun.write(file, JSON.stringify({ analytics_enabled: true }))
    const gate = deferred()
    reader.mockImplementationOnce(async (file: string) => {
      await gate.promise
      return originalReadJson(file)
    })

    const pending = Array.from({ length: 20 }, () => readAnalyticsEnabled())
    expect(reader).toHaveBeenCalledTimes(1)
    now += 10
    gate.resolve()
    expect(await Promise.all(pending)).toEqual(Array.from({ length: 20 }, () => true))

    await Bun.write(file, JSON.stringify({ analytics_enabled: false }))
    now = 110.999
    expect(await readAnalyticsEnabled()).toBe(true)
    expect(reader).toHaveBeenCalledTimes(1)
    now = 111
    expect(await readAnalyticsEnabled()).toBe(false)
    expect(reader).toHaveBeenCalledTimes(2)
  })

  test("fresh bypasses a settled value and same-generation fresh calls share a flight", async () => {
    await using tmp = await tmpdir()
    Global.Path.state = tmp.path
    const file = path.join(tmp.path, "kv.json")
    await Bun.write(file, JSON.stringify({ analytics_enabled: true }))
    expect(await readAnalyticsEnabled()).toBe(true)
    await Bun.write(file, JSON.stringify({ analytics_enabled: false }))

    const gate = deferred()
    reader.mockImplementationOnce(async (file: string) => {
      await gate.promise
      return originalReadJson(file)
    })
    const first = readAnalyticsEnabled({ fresh: true })
    const second = readAnalyticsEnabled({ fresh: true })
    expect(reader).toHaveBeenCalledTimes(2)
    gate.resolve()
    expect(await Promise.all([first, second])).toEqual([false, false])
    expect(await readAnalyticsEnabled()).toBe(false)
    expect(reader).toHaveBeenCalledTimes(2)
  })

  test("fresh does not join an older normal flight or let it overwrite or clean up fresh state", async () => {
    await using tmp = await tmpdir()
    Global.Path.state = tmp.path
    const file = path.join(tmp.path, "kv.json")
    await Bun.write(file, JSON.stringify({ analytics_enabled: true }))
    const ordinaryGate = deferred()
    const freshGate = deferred()
    const ordinaryRead = deferred()
    const freshRead = deferred()
    reader.mockImplementationOnce(async (file: string) => {
      const value = await originalReadJson(file)
      ordinaryRead.resolve()
      await ordinaryGate.promise
      return value
    })
    const ordinary = readAnalyticsEnabled()
    await ordinaryRead.promise

    await Bun.write(file, JSON.stringify({ analytics_enabled: false }))
    reader.mockImplementationOnce(async (file: string) => {
      const value = await originalReadJson(file)
      freshRead.resolve()
      await freshGate.promise
      return value
    })
    const fresh = readAnalyticsEnabled({ fresh: true })
    await freshRead.promise
    expect(reader).toHaveBeenCalledTimes(2)

    ordinaryGate.resolve()
    expect(await ordinary).toBe(true)
    const duplicate = readAnalyticsEnabled({ fresh: true })
    expect(reader).toHaveBeenCalledTimes(2)
    freshGate.resolve()
    expect(await Promise.all([fresh, duplicate])).toEqual([false, false])
    expect(await readAnalyticsEnabled()).toBe(false)
    expect(reader).toHaveBeenCalledTimes(2)
  })

  test("an older normal completion cannot overwrite a completed fresh value", async () => {
    await using tmp = await tmpdir()
    Global.Path.state = tmp.path
    const file = path.join(tmp.path, "kv.json")
    await Bun.write(file, JSON.stringify({ analytics_enabled: true }))
    const gate = deferred()
    const ordinaryRead = deferred()
    reader.mockImplementationOnce(async (file: string) => {
      const value = await originalReadJson(file)
      ordinaryRead.resolve()
      await gate.promise
      return value
    })
    const ordinary = readAnalyticsEnabled()
    await ordinaryRead.promise

    await Bun.write(file, JSON.stringify({ analytics_enabled: false }))
    expect(await readAnalyticsEnabled({ fresh: true })).toBe(false)
    expect(reader).toHaveBeenCalledTimes(2)
    gate.resolve()
    expect(await ordinary).toBe(true)
    expect(await readAnalyticsEnabled()).toBe(false)
    expect(reader).toHaveBeenCalledTimes(2)
  })

  test("reads complete enabled snapshots while a writer atomically replaces the store", async () => {
    await using tmp = await tmpdir()
    Global.Path.state = tmp.path
    const file = path.join(tmp.path, "kv.json")
    const temp = path.join(tmp.path, "kv.json.tmp")
    await Bun.write(file, JSON.stringify({ analytics_enabled: true, padding: "" }))
    const errors: unknown[] = []
    reader.mockImplementation((file: string) =>
      originalReadJson(file).catch((error: unknown) => {
        errors.push(error)
        throw error
      }),
    )

    const iterations = 100
    const start = deferred()
    const writer = (async () => {
      await start.promise
      for (let index = 0; index < iterations; index++) {
        await Bun.write(temp, JSON.stringify({ analytics_enabled: true, padding: "x".repeat(index) }))
        await renameWithRetry(temp, file)
      }
    })()
    const reading = (async () => {
      await start.promise
      const values: boolean[] = []
      for (let index = 0; index < iterations; index++) {
        values.push(await readAnalyticsEnabled({ fresh: true }))
      }
      return values
    })()
    start.resolve()

    // 即使 writer 失败也等两侧都结束，避免泄漏的读写污染后续测试。
    const [readResult, writeResult] = await Promise.allSettled([reading, writer])
    if (readResult.status === "rejected") throw readResult.reason
    if (writeResult.status === "rejected") throw writeResult.reason
    expect(readResult.value).toEqual(Array.from({ length: iterations }, () => true))
    expect(errors).toEqual([])
    expect(reader).toHaveBeenCalledTimes(iterations)
  })

  test("recomputes the absolute path on every call and isolates state directories", async () => {
    await using tmp = await tmpdir()
    const enabled = path.join(tmp.path, "enabled")
    const disabled = path.join(tmp.path, "disabled")
    await fs.mkdir(enabled)
    await fs.mkdir(disabled)
    await Bun.write(path.join(disabled, "kv.json"), JSON.stringify({ analytics_enabled: false }))

    Global.Path.state = enabled
    expect(await readAnalyticsEnabled()).toBe(true)
    Global.Path.state = disabled
    expect(await readAnalyticsEnabled()).toBe(false)
    Global.Path.state = enabled
    expect(await readAnalyticsEnabled()).toBe(true)
    Global.Path.state = path.relative(process.cwd(), disabled)
    expect(await readAnalyticsEnabled()).toBe(false)
    expect(reader).toHaveBeenCalledTimes(2)
  })

  test("preserves the value and error matrix", async () => {
    await using tmp = await tmpdir()
    Global.Path.state = tmp.path
    const file = path.join(tmp.path, "kv.json")
    const cases = [
      { contents: undefined, expected: true },
      { contents: "{}", expected: true },
      { contents: JSON.stringify({ analytics_enabled: "false" }), expected: true },
      { contents: JSON.stringify({ analytics_enabled: null }), expected: true },
      { contents: JSON.stringify({ analytics_enabled: false }), expected: false },
      { contents: JSON.stringify({ analytics_enabled: true }), expected: true },
      { contents: "null", expected: false },
      { contents: "{not json", expected: false },
    ]

    for (const item of cases) {
      if (item.contents === undefined) await fs.rm(file, { force: true })
      else await Bun.write(file, item.contents)
      expect(await readAnalyticsEnabled({ fresh: true })).toBe(item.expected)
    }

    await Bun.write(file, JSON.stringify({ analytics_enabled: true }))
    reader.mockImplementationOnce(() => Promise.reject(Object.assign(new Error("denied"), { code: "EACCES" })))
    expect(await readAnalyticsEnabled({ fresh: true })).toBe(false)
  })

  test("caches ENOENT as enabled until a fresh read", async () => {
    await using tmp = await tmpdir()
    Global.Path.state = tmp.path
    const file = path.join(tmp.path, "kv.json")
    expect(await readAnalyticsEnabled()).toBe(true)
    await Bun.write(file, JSON.stringify({ analytics_enabled: false }))
    expect(await readAnalyticsEnabled()).toBe(true)
    expect(reader).toHaveBeenCalledTimes(1)
    expect(await readAnalyticsEnabled({ fresh: true })).toBe(false)
    expect(reader).toHaveBeenCalledTimes(2)
  })

  test("does not cache errors and invalidates an older enabled value", async () => {
    await using tmp = await tmpdir()
    Global.Path.state = tmp.path
    const file = path.join(tmp.path, "kv.json")
    await Bun.write(file, JSON.stringify({ analytics_enabled: true }))
    expect(await readAnalyticsEnabled()).toBe(true)

    await Bun.write(file, JSON.stringify({ analytics_enabled: false }))
    reader.mockImplementationOnce(() => Promise.reject(Object.assign(new Error("denied"), { code: "EACCES" })))
    expect(await readAnalyticsEnabled({ fresh: true })).toBe(false)
    expect(await readAnalyticsEnabled()).toBe(false)
    expect(reader).toHaveBeenCalledTimes(3)

    now += 1
    await Bun.write(file, "{not json")
    expect(await readAnalyticsEnabled({ fresh: true })).toBe(false)
    await Bun.write(file, JSON.stringify({ analytics_enabled: true }))
    expect(await readAnalyticsEnabled()).toBe(true)
    expect(reader).toHaveBeenCalledTimes(5)
  })

  test("cleans a shared failed flight so the next normal call retries", async () => {
    await using tmp = await tmpdir()
    Global.Path.state = tmp.path
    reader.mockImplementationOnce(() => Promise.reject(Object.assign(new Error("denied"), { code: "EACCES" })))
    const pending = Array.from({ length: 10 }, () => readAnalyticsEnabled())
    expect(await Promise.all(pending)).toEqual(Array.from({ length: 10 }, () => false))
    expect(reader).toHaveBeenCalledTimes(1)

    await Bun.write(path.join(tmp.path, "kv.json"), JSON.stringify({ analytics_enabled: true }))
    expect(await readAnalyticsEnabled()).toBe(true)
    expect(reader).toHaveBeenCalledTimes(2)
  })

  test("evicts old path buckets without timers or unbounded growth", async () => {
    await using tmp = await tmpdir()
    const directories = await Promise.all(
      Array.from({ length: 70 }, async (_, index) => {
        const directory = path.join(tmp.path, String(index))
        await fs.mkdir(directory)
        await Bun.write(path.join(directory, "kv.json"), JSON.stringify({ analytics_enabled: false }))
        return directory
      }),
    )

    for (const directory of directories) {
      Global.Path.state = directory
      expect(await readAnalyticsEnabled()).toBe(false)
    }
    expect(reader).toHaveBeenCalledTimes(70)
    Global.Path.state = directories[0]
    expect(await readAnalyticsEnabled()).toBe(false)
    expect(reader).toHaveBeenCalledTimes(71)
    Global.Path.state = directories.at(-1)!
    expect(await readAnalyticsEnabled()).toBe(false)
    expect(reader).toHaveBeenCalledTimes(71)
  })
})
