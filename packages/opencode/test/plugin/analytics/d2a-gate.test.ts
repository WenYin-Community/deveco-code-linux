import { expect, test } from "bun:test"
import fs from "fs/promises"
import path from "path"
import { Global } from "@opencode-ai/core/global"
import { readAnalyticsEnabled } from "@/plugin/analytics/enabled"
import { getPendingEvents, loadStorage, recordD2aObservations } from "@/plugin/analytics/storage"
import type { D2aObservationBatch } from "@/plugin/analytics/storage"
import { tmpdir } from "../../fixture/fixture"

const runId = "bbd8747b-5e09-4386-afc5-826a68c5c9fd"
const batch: D2aObservationBatch = {
  snapshots: [
    {
      operation: "stage-complete",
      replayed: false,
      snapshot: {
        runId,
        revision: 1,
        designSource: "pixso",
        variant: "full",
        status: "completed",
        completedStages: [],
        stages: [],
        finalScore: { status: "unavailable" },
      },
    },
  ],
  settle: { force: true },
}

test("default D2A gate fresh-reads a warm cache before its atomic storage transaction", async () => {
  await using tmp = await tmpdir()
  const originalData = Global.Path.data
  const originalState = Global.Path.state
  Global.Path.data = path.join(tmp.path, "data")
  Global.Path.state = path.join(tmp.path, "state")
  const kv = path.join(Global.Path.state, "kv.json")
  const originalDisable = process.env.DEVECO_DISABLE_ANALYTICS
  delete process.env.DEVECO_DISABLE_ANALYTICS

  try {
    await fs.mkdir(Global.Path.state, { recursive: true })
    await fs.writeFile(kv, JSON.stringify({ analytics_enabled: true }))
    expect(await readAnalyticsEnabled()).toBe(true)
    await fs.writeFile(kv, JSON.stringify({ analytics_enabled: false }))

    expect(await recordD2aObservations(batch, { sourceVersion: "1.2.3" })).toBe(0)
    expect(await getPendingEvents()).toHaveLength(0)
    expect((await loadStorage()).d2aRuns).toBeUndefined()

    // Control: the same valid settlement enqueues one event and marks delivery in the same transaction.
    expect(await recordD2aObservations(batch, { sourceVersion: "1.2.3" }, async () => true)).toBe(1)
    expect(await getPendingEvents()).toHaveLength(1)
    expect((await loadStorage()).d2aRuns?.[runId]?.delivered).toBe(true)
  } finally {
    Global.Path.data = originalData
    Global.Path.state = originalState
    if (originalDisable === undefined) delete process.env.DEVECO_DISABLE_ANALYTICS
    else process.env.DEVECO_DISABLE_ANALYTICS = originalDisable
  }
})
