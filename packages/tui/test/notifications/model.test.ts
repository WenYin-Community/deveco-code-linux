import { describe, expect, test } from "bun:test"
import { normalizeResponse, unreadNotifications, type Notification } from "../../src/notifications/model"

const item = (over: Partial<Notification> = {}): Notification => ({
  notificationId: "one",
  title: "t",
  content: "c",
  publishTime: 100,
  ...over,
})

describe("notification model", () => {
  test("different notification IDs remain separate even with identical titles and timestamps", () => {
    const one = item({ content: "new" })
    const two = item({ notificationId: "two" })
    expect(unreadNotifications([item(), two, one], new Set())).toEqual([one, two])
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
