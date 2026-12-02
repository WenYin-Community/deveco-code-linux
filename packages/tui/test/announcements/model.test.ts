import { describe, expect, test } from "bun:test"
import { mergeAnnouncements, normalizeResponse, type Announcement } from "../../src/announcements/model"

const item = (over: Partial<Announcement> = {}): Announcement => ({
  announcementId: "one",
  title: "t",
  content: "c",
  publishTime: 100,
  read: false,
  ...over,
})

describe("announcement model", () => {
  test("different announcement IDs remain separate even with identical titles and timestamps", () => {
    const cache = mergeAnnouncements({}, [item(), item({ announcementId: "two" }), item({ content: "new" })], "en")
    expect(Object.keys(cache)).toEqual(["one", "two"])
    expect(cache.one?.translations.en?.content).toBe("new")
  })

  test("rejects missing or invalid announcementId without falling back to title and time", () => {
    for (const announcementId of [undefined, null, "", "  ", 1]) {
      expect(normalizeResponse({ code: 200, body: [item(), { ...item(), announcementId }] })).toBeUndefined()
    }
  })

  test("requires a numeric success code and an array body", () => {
    expect(normalizeResponse({ code: "200", body: [item()] })).toBeUndefined()
    expect(normalizeResponse({ code: 200, body: item() })).toBeUndefined()
  })
})
