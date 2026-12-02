import { describe, expect, test } from "bun:test"
import { mkdtemp } from "fs/promises"
import os from "os"
import path from "path"
import { Flock } from "@opencode-ai/core/util/flock"
import { announcementsForLanguage } from "../../src/announcements/model"
import {
  announcementCachePath,
  commitAnnouncementResponse,
  loadAnnouncementCache,
  markAnnouncementRead,
} from "../../src/announcements/store"

const first = { announcementId: "one", title: "t", content: "c", publishTime: 1, read: false }
const cached = { publishTime: 1, read: false, translations: { en: { title: "t", content: "c" } } }
const second = { ...first, announcementId: "two", publishTime: 2 }
Flock.setGlobal({ state: os.tmpdir() })

async function setup() {
  const dir = await mkdtemp(path.join(os.tmpdir(), "ann-cache-"))
  Flock.setGlobal({ state: dir })
  return announcementCachePath(dir)
}

describe("announcement store", () => {
  test("creates and reloads the cache on the first successful query", async () => {
    const file = await setup()
    expect(await loadAnnouncementCache(file)).toEqual({})
    await commitAnnouncementResponse(file, [first], "en")
    expect(await Bun.file(file).json()).toEqual({ one: cached })
    expect(await loadAnnouncementCache(file)).toEqual({ one: cached })
  })

  test("concurrent language queries with different titles share one read state", async () => {
    const file = await setup()
    await commitAnnouncementResponse(file, [first], "en")
    await Promise.all([
      commitAnnouncementResponse(file, [{ ...first, title: "中文标题", content: "中文" }, second], "zh"),
      markAnnouncementRead(file, first.announcementId),
    ])
    await commitAnnouncementResponse(file, [{ ...first, title: "Updated", content: "changed" }], "en")
    const cache = await loadAnnouncementCache(file)
    expect(Object.keys(cache)).toHaveLength(2)
    expect(announcementsForLanguage(cache, "en")).toEqual([
      { ...first, title: "Updated", content: "changed", read: true },
    ])
    expect(announcementsForLanguage(cache, "zh").map((item) => [item.title, item.content, item.read])).toEqual([
      ["t", "c", false],
      ["中文标题", "中文", true],
    ])
    expect(announcementsForLanguage(cache, "fr")).toEqual([])
    expect(await Bun.file(file).json()).toEqual(cache)
  })

  test("unknown read announcementId does not create a record and an empty response preserves cache", async () => {
    const file = await setup()
    await commitAnnouncementResponse(file, [{ ...first, read: true }], "en")
    expect(await markAnnouncementRead(file, second.announcementId)).toBe(false)
    await commitAnnouncementResponse(file, [], "en")
    expect(await loadAnnouncementCache(file)).toEqual({ one: { ...cached, read: true } })
  })

  test("caps persisted cache at 100 and removes oldest complete translations regardless of read status", async () => {
    const file = await setup()
    const items = Array.from({ length: 100 }, (_, index) => ({
      ...first,
      announcementId: `id-${index}`,
      publishTime: index,
      read: index === 99,
    }))
    await commitAnnouncementResponse(file, items, "en")
    await commitAnnouncementResponse(
      file,
      items.map((item) => ({ ...item, title: "中文" })),
      "zh",
    )
    await commitAnnouncementResponse(file, [{ ...first, announcementId: "newest", publishTime: 100 }], "en")
    const saved = await Bun.file(file).json()
    expect(Object.keys(saved)).toHaveLength(100)
    expect(saved["id-0"]).toBeUndefined()
    expect(saved["id-99"].read).toBe(true)
    expect(saved["id-1"].translations).toEqual({
      en: { title: "t", content: "c" },
      zh: { title: "中文", content: "c" },
    })
    // A subsequent response containing evicted old announcements cannot displace newer ones.
    await commitAnnouncementResponse(file, [items[0]!], "en")
    expect(await Bun.file(file).json()).toEqual(saved)
    expect(await markAnnouncementRead(file, "id-0")).toBe(false)
  })
})
