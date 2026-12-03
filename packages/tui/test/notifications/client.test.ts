import { afterEach, beforeEach, describe, expect, spyOn, test, type Mock } from "bun:test"
import { InstallationVersion } from "@opencode-ai/core/installation/version"
import { fetchNotifications } from "../../src/notifications/client"

const first = { notificationId: "one", title: "one", content: "first", publishTime: 2 }
const second = { notificationId: "two", title: "two", content: "second", publishTime: 1 }
let request: Mock<typeof fetch>

beforeEach(() => {
  request = spyOn(globalThis, "fetch").mockRejectedValue(new Error("Unexpected notification request"))
})

afterEach(() => {
  request.mockRestore()
})

describe("notification client", () => {
  test("uses the official endpoint with the client name and installed version", async () => {
    request.mockResolvedValueOnce(Response.json({ code: 200, body: [first] }))
    const signal = new AbortController().signal
    const result = await fetchNotifications(signal, "zh")
    expect(result).toEqual([{ ...first, read: false }])
    expect(request).toHaveBeenCalledTimes(1)
    const [target, init] = request.mock.calls[0]!
    const url = new URL(String(target))
    expect(url.origin).toBe("https://cn.devecostudio.huawei.com")
    expect(url.pathname).toBe("/sse/codeGenie/notification")
    expect(url.searchParams.get("clientName")).toBe("deveco-code")
    expect(url.searchParams.get("clientVersion")).toBe(InstallationVersion)
    expect(init).toEqual({ method: "GET", signal, headers: { lang: "zh" } })
  })

  test("normalizes a batch and accepts an empty batch", async () => {
    request.mockResolvedValueOnce(Response.json({ code: 200, body: [first, second] }))
    request.mockResolvedValueOnce(Response.json({ code: 200, body: [] }))
    const batch = await fetchNotifications(new AbortController().signal, "en")
    expect(batch).toEqual([
      { ...first, read: false },
      { ...second, read: false },
    ])
    expect(await fetchNotifications(new AbortController().signal, "en")).toEqual([])
  })

  test("rejects http errors, business failures and invalid json", async () => {
    request.mockResolvedValueOnce(new Response(null, { status: 500 }))
    request.mockResolvedValueOnce(Response.json({ code: 500, body: {} }))
    request.mockResolvedValueOnce(new Response("<html>not json</html>"))
    await expect(fetchNotifications(new AbortController().signal, "en")).rejects.toThrow("500")
    await expect(fetchNotifications(new AbortController().signal, "en")).rejects.toThrow(
      "Invalid notification response",
    )
    await expect(fetchNotifications(new AbortController().signal, "en")).rejects.toBeInstanceOf(SyntaxError)
  })
})
