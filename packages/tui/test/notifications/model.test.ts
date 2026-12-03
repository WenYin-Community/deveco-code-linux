import { describe, expect, test } from "bun:test"
import { mergeNotifications, normalizeResponse, type Notification } from "../../src/notifications/model"

const item = (over: Partial<Notification> = {}): Notification => ({
  notificationId: "one",
  title: "t",
  content: "c",
  publishTime: 100,
  read: false,
  ...over,
})

describe("notification model", () => {
  test("different notification IDs remain separate even with identical titles and timestamps", () => {
    const cache = mergeNotifications({}, [item(), item({ notificationId: "two" }), item({ content: "new" })], "en")
    expect(Object.keys(cache)).toEqual(["one", "two"])
    expect(cache.one?.translations.en?.content).toBe("new")
  })

  test("rejects missing or invalid notificationId without falling back to title and time", () => {
    for (const notificationId of [undefined, null, "", "  ", 1]) {
      expect(normalizeResponse({ code: 200, body: [item(), { ...item(), notificationId }] })).toBeUndefined()
    }
  })

  test("requires a numeric success code and an array body", () => {
    expect(normalizeResponse({ code: "200", body: [item()] })).toBeUndefined()
    expect(normalizeResponse({ code: 200, body: item() })).toBeUndefined()
  })
})
