import fs from "node:fs/promises"
import path from "node:path"
import { Global } from "@opencode-ai/core/global"
import { Flock } from "@opencode-ai/core/util/flock"

// The old writer used <queue>.<pid>.<randomUUID()>.tmp before an atomic rename.
const retiredQueue =
  /^analytics-magpie\.json(?:\.[1-9]\d*\.[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}\.tmp)?$/

// Discard the retired queue without opening it. Never follow a redirected
// analytics directory or remove shared logs, credentials or debug dumps.
export async function removeRetiredAnalyticsFiles(data = Global.Path.data) {
  const dir = path.join(data, "analytics")
  if (!(await fs.lstat(dir).catch(() => undefined))?.isDirectory()) return
  const entries = await fs.readdir(dir, { withFileTypes: true }).catch(() => [])
  const files = entries.filter((entry) => entry.isFile() && retiredQueue.test(entry.name))
  if (files.length) {
    // Respect an older process writing the queue. Retry on the next launch
    // instead of waiting for a busy lock or decrypting any pending events.
    await Flock.withLock(
      `analytics-magpie:${path.join(dir, "analytics-magpie.json")}`,
      async () => {
        await Promise.allSettled(files.map((entry) => fs.unlink(path.join(dir, entry.name))))
      },
      { timeoutMs: 0 },
    ).catch(() => {})
  }
  const log = path.join(dir, "log")
  if (!(await fs.lstat(log).catch(() => undefined))?.isDirectory()) return
  await fs.unlink(path.join(log, "analytics-magpie.log")).catch(() => {})
}
