import { expect, test } from "bun:test"
import { mkdtemp } from "fs/promises"
import os from "os"
import path from "path"
import { Flock } from "@opencode-ai/core/util/flock"
import { loadNotificationReadIds, markNotificationRead, notificationCachePath } from "../../src/notifications/store"

test("persists a deduplicated array of read IDs across concurrent updates", async () => {
  const dir = await mkdtemp(path.join(os.tmpdir(), "notification-read-"))
  Flock.setGlobal({ state: dir })
  const file = notificationCachePath(dir)
  expect(await loadNotificationReadIds(file)).toEqual(new Set())
  await Promise.all([
    markNotificationRead(file, "one"),
    markNotificationRead(file, "two"),
    markNotificationRead(file, "one"),
  ])
  expect(await loadNotificationReadIds(file)).toEqual(new Set(["one", "two"]))
  expect((await Bun.file(file).json()).toSorted()).toEqual(["one", "two"])
})
