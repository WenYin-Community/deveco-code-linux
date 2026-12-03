import { describe, expect, test } from "bun:test"
import { mkdtemp } from "fs/promises"
import os from "os"
import path from "path"
import { Flock } from "@opencode-ai/core/util/flock"
import { notificationsForLanguage } from "../../src/notifications/model"
import {
  notificationCachePath,
  commitNotificationResponse,
  loadNotificationCache,
  markNotificationRead,
} from "../../src/notifications/store"

const first = { notificationId: "one", title: "t", content: "c", publishTime: 1, read: false }
const cached = { publishTime: 1, read: false, translations: { en: { title: "t", content: "c" } } }
const second = { ...first, notificationId: "two", publishTime: 2 }
Flock.setGlobal({ state: os.tmpdir() })

async function setup() {
  const dir = await mkdtemp(path.join(os.tmpdir(), "ann-cache-"))
  Flock.setGlobal({ state: dir })
  return notificationCachePath(dir)
}

describe("notification store", () => {
  test("creates and reloads the cache on the first successful query", async () => {
    const file = await setup()
    expect(await loadNotificationCache(file)).toEqual({})
    await commitNotificationResponse(file, [first], "en")
    expect(await Bun.file(file).json()).toEqual({ one: cached })
    expect(await loadNotificationCache(file)).toEqual({ one: cached })
  })

  test("concurrent language queries with different titles share one read state", async () => {
    const file = await setup()
    await commitNotificationResponse(file, [first], "en")
    await Promise.all([
      commitNotificationResponse(file, [{ ...first, title: "中文标题", content: "中文" }, second], "zh"),
      markNotificationRead(file, first.notificationId),
    ])
    await commitNotificationResponse(file, [{ ...first, title: "Updated", content: "changed" }], "en")
    const cache = await loadNotificationCache(file)
    expect(Object.keys(cache)).toHaveLength(2)
    expect(notificationsForLanguage(cache, "en")).toEqual([
      { ...first, title: "Updated", content: "changed", read: true },
    ])
    expect(notificationsForLanguage(cache, "zh").map((item) => [item.title, item.content, item.read])).toEqual([
      ["t", "c", false],
      ["中文标题", "中文", true],
    ])
    expect(notificationsForLanguage(cache, "fr")).toEqual([])
    expect(await Bun.file(file).json()).toEqual(cache)
  })

  test("unknown read notificationId does not create a record and an empty response preserves cache", async () => {
    const file = await setup()
    await commitNotificationResponse(file, [{ ...first, read: true }], "en")
    expect(await markNotificationRead(file, second.notificationId)).toBe(false)
    await commitNotificationResponse(file, [], "en")
    expect(await loadNotificationCache(file)).toEqual({ one: { ...cached, read: true } })
  })

  test("caps persisted cache at 100 and removes oldest complete translations regardless of read status", async () => {
    const file = await setup()
    const items = Array.from({ length: 100 }, (_, index) => ({
      ...first,
      notificationId: `id-${index}`,
      publishTime: index,
      read: index === 99,
    }))
    await commitNotificationResponse(file, items, "en")
    await commitNotificationResponse(
      file,
      items.map((item) => ({ ...item, title: "中文" })),
      "zh",
    )
    await commitNotificationResponse(file, [{ ...first, notificationId: "newest", publishTime: 100 }], "en")
    const saved = await Bun.file(file).json()
    expect(Object.keys(saved)).toHaveLength(100)
    expect(saved["id-0"]).toBeUndefined()
    expect(saved["id-99"].read).toBe(true)
    expect(saved["id-1"].translations).toEqual({
      en: { title: "t", content: "c" },
      zh: { title: "中文", content: "c" },
    })
    // A subsequent response containing evicted old notifications cannot displace newer ones.
    await commitNotificationResponse(file, [items[0]!], "en")
    expect(await Bun.file(file).json()).toEqual(saved)
    expect(await markNotificationRead(file, "id-0")).toBe(false)
  })
})
