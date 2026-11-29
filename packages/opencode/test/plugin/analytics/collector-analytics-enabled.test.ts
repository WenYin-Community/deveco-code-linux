import { afterAll, describe, expect, test } from "bun:test"
import fs from "fs/promises"
import path from "path"

// The test preload pins XDG_STATE_HOME before this file runs, so resolve the
// real state dir through Global instead of overriding env here. kv.json is
// shared with other suites in the same worker: merge writes and restore the
// original content when done.
const { Path } = await import("@opencode-ai/core/global")
const { globalCollector } = await import("../../../src/plugin/analytics/collector")

const kvFile = path.join(Path.state, "kv.json")
const original = await fs.readFile(kvFile, "utf8").catch(() => undefined)

const writeKv = async (value: Record<string, unknown>) => {
  const existing = await fs.readFile(kvFile, "utf8")
    .then((text) => JSON.parse(text) as Record<string, unknown>)
    .catch(() => ({}) as Record<string, unknown>)
  await fs.mkdir(path.dirname(kvFile), { recursive: true })
  await fs.writeFile(kvFile, JSON.stringify({ ...existing, ...value }))
}

afterAll(async () => {
  if (original === undefined) await fs.rm(kvFile, { force: true })
  else await fs.writeFile(kvFile, original)
})

describe("readAnalyticsEnabled", () => {
  test("keeps the product default when kv.json is missing (no choice recorded)", async () => {
    await fs.rm(kvFile, { force: true })
    expect(await globalCollector.analyticsEnabled()).toBe(true)
  })

  test("fails closed when kv.json exists but is corrupt", async () => {
    await fs.mkdir(path.dirname(kvFile), { recursive: true })
    await fs.writeFile(kvFile, "{not json")
    expect(await globalCollector.analyticsEnabled()).toBe(false)
  })

  test("defaults to enabled when the key is absent from a readable kv.json", async () => {
    await fs.mkdir(path.dirname(kvFile), { recursive: true })
    await fs.writeFile(kvFile, JSON.stringify({ unrelated: 1 }))
    expect(await globalCollector.analyticsEnabled()).toBe(true)
  })

  test("honors an explicit opt-out", async () => {
    await writeKv({ analytics_enabled: false })
    expect(await globalCollector.analyticsEnabled()).toBe(false)
  })

  test("honors an explicit opt-in", async () => {
    await writeKv({ analytics_enabled: true })
    expect(await globalCollector.analyticsEnabled()).toBe(true)
  })
})
