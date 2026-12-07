import { afterAll, describe, expect, test } from "bun:test"
import fs from "fs/promises"
import path from "path"

// The test preload pins XDG_STATE_HOME before this file runs, so resolve the
// real state dir through Global instead of overriding env here. kv.json is
// shared with other suites in the same worker: merge writes and restore the
// original content when done.
const { Path } = await import("@opencode-ai/core/global")
const { Filesystem } = await import("../../../src/util/filesystem")
const { globalCollector } = await import("../../../src/plugin/analytics/collector")
const { readAnalyticsEnabled } = await import("../../../src/plugin/analytics/enabled")

const kvFile = path.join(Path.state, "kv.json")
const original = await fs.readFile(kvFile, "utf8").catch(() => undefined)

// The preload enables the kill switch for this worker. Clear it while testing
// the underlying kv semantics, and restore it after the cache is resynchronized.
const originalDisable = process.env.DEVECO_DISABLE_ANALYTICS
delete process.env.DEVECO_DISABLE_ANALYTICS

const writeKv = async (value: Record<string, unknown>) => {
  const existing = await Filesystem.readJson<Record<string, unknown>>(kvFile).catch(() => ({}))
  await fs.mkdir(path.dirname(kvFile), { recursive: true })
  await fs.writeFile(kvFile, JSON.stringify({ ...existing, ...value }))
}

afterAll(async () => {
  if (original === undefined) await fs.rm(kvFile, { force: true })
  else await fs.writeFile(kvFile, original)
  await readAnalyticsEnabled({ fresh: true })
  if (originalDisable === undefined) delete process.env.DEVECO_DISABLE_ANALYTICS
  else process.env.DEVECO_DISABLE_ANALYTICS = originalDisable
})

describe("readAnalyticsEnabled", () => {
  test("keeps the product default when kv.json is missing (no choice recorded)", async () => {
    await fs.rm(kvFile, { force: true })
    expect(await readAnalyticsEnabled({ fresh: true })).toBe(true)
  })

  test("fails closed when kv.json exists but is corrupt", async () => {
    await fs.mkdir(path.dirname(kvFile), { recursive: true })
    await fs.writeFile(kvFile, "{not json")
    expect(await readAnalyticsEnabled({ fresh: true })).toBe(false)
  })

  test("defaults to enabled when the key is absent from a readable kv.json", async () => {
    await fs.mkdir(path.dirname(kvFile), { recursive: true })
    await fs.writeFile(kvFile, JSON.stringify({ unrelated: 1 }))
    expect(await readAnalyticsEnabled({ fresh: true })).toBe(true)
  })

  test("honors an explicit opt-out", async () => {
    await writeKv({ analytics_enabled: false })
    expect(await readAnalyticsEnabled({ fresh: true })).toBe(false)
  })

  test("honors an explicit opt-in", async () => {
    await writeKv({ analytics_enabled: true })
    expect(await readAnalyticsEnabled({ fresh: true })).toBe(true)
  })

  test("DEVECO_DISABLE_ANALYTICS forces the gate closed even with an explicit opt-in", async () => {
    await writeKv({ analytics_enabled: true })
    process.env.DEVECO_DISABLE_ANALYTICS = "true"
    try {
      expect(await globalCollector.analyticsEnabled()).toBe(false)
    } finally {
      delete process.env.DEVECO_DISABLE_ANALYTICS
    }
  })
})
