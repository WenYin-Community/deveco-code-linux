import { test, expect, describe, afterEach } from "bun:test"
import { McpOAuthCallback } from "../../src/mcp/oauth-callback"
import { parseRedirectUri } from "../../src/mcp/oauth-provider"

describe("parseRedirectUri", () => {
  test("returns defaults when no URI provided", () => {
    const result = parseRedirectUri()
    expect(result.host).toBe("127.0.0.1")
    expect(result.port).toBe(19876)
    expect(result.path).toBe("/mcp/oauth/callback")
  })

  test("parses host, port and path from URI", () => {
    const result = parseRedirectUri("http://localhost:8080/oauth/callback")
    expect(result.host).toBe("localhost")
    expect(result.port).toBe(8080)
    expect(result.path).toBe("/oauth/callback")
  })

  test("strips IPv6 brackets from host", () => {
    const result = parseRedirectUri("http://[::1]:8080/oauth/callback")
    expect(result.host).toBe("::1")
    expect(result.port).toBe(8080)
  })

  test("returns defaults for invalid URI", () => {
    const result = parseRedirectUri("not-a-valid-url")
    expect(result.host).toBe("127.0.0.1")
    expect(result.port).toBe(19876)
    expect(result.path).toBe("/mcp/oauth/callback")
  })
})

describe("McpOAuthCallback.ensureRunning", () => {
  afterEach(async () => {
    await McpOAuthCallback.stop()
  })

  test("starts server with custom redirectUri port and path", async () => {
    await McpOAuthCallback.ensureRunning("http://127.0.0.1:18000/custom/callback")
    expect(McpOAuthCallback.isRunning()).toBe(true)
  })

  test("stops after the callback completes", async () => {
    const redirectUri = "http://127.0.0.1:18003/custom/callback"
    await McpOAuthCallback.ensureRunning(redirectUri)
    const callback = McpOAuthCallback.waitForCallback("success")

    const response = await fetch(`${redirectUri}?code=code&state=success`)

    expect(response.status).toBe(200)
    expect(await callback).toBe("code")
    expect(McpOAuthCallback.isRunning()).toBe(false)
  })

  test("escapes provider error markup in callback HTML", async () => {
    const redirectUri = "http://127.0.0.1:18001/custom/callback"
    await McpOAuthCallback.ensureRunning(redirectUri)

    const error = `<script>alert("xss" & 'more')</script>`
    const response = await fetch(
      `${redirectUri}?state=test&error=access_denied&error_description=${encodeURIComponent(error)}`,
    )
    const body = await response.text()

    expect(response.headers.get("content-type")).toBe("text/html; charset=utf-8")
    expect(body).toContain("&lt;script&gt;alert(&quot;xss&quot; &amp; &#39;more&#39;)&lt;/script&gt;")
    expect(body).not.toContain(error)
  })

  test("keeps normal provider errors readable", async () => {
    const redirectUri = "http://127.0.0.1:18002/custom/callback"
    await McpOAuthCallback.ensureRunning(redirectUri)

    const response = await fetch(
      `${redirectUri}?state=test&error=access_denied&error_description=${encodeURIComponent("The user denied access")}`,
    )

    expect(await response.text()).toContain('<div class="error">The user denied access</div>')
  })

  test("concurrent ensureRunning for different ports serializes to one listener", async () => {
    // Without the startup serialization, both calls pass the running-server
    // check across await boundaries: one stops the server the other is still
    // binding, and the orphaned listen rejects (EADDRINUSE / ERR_SERVER_CLOSED).
    const results = await Promise.allSettled([
      McpOAuthCallback.ensureRunning("http://127.0.0.1:18005/first/callback"),
      McpOAuthCallback.ensureRunning("http://127.0.0.1:18006/second/callback"),
    ])

    expect(results.every((r) => r.status === "fulfilled")).toBe(true)
    expect(McpOAuthCallback.isRunning()).toBe(true)
  })

  test("stopIfIdle keeps the server while a flow holds the startup lease", async () => {
    const redirectUri = "http://127.0.0.1:18007/lease/callback"
    await McpOAuthCallback.ensureRunning(redirectUri)
    McpOAuthCallback.beginAuthFlow()

    const callback = McpOAuthCallback.waitForCallback("state-lease")
    const response = await fetch(`${redirectUri}?code=code&state=state-lease`)
    expect(response.status).toBe(200)
    expect(await callback).toBe("code")
    // The pending resolved, but the flow is still between its start and its
    // wait registration: the lease must keep the listener alive.
    expect(McpOAuthCallback.isRunning()).toBe(true)

    McpOAuthCallback.endAuthFlow()
    expect(McpOAuthCallback.isRunning()).toBe(false)
  })

  test("switching callback port while a flow is active rejects instead of cancelling it", async () => {
    const firstUri = "http://127.0.0.1:18008/first/callback"
    await McpOAuthCallback.ensureRunning(firstUri)
    const callback = McpOAuthCallback.waitForCallback("state-conflict")

    await expect(McpOAuthCallback.ensureRunning("http://127.0.0.1:18009/second/callback")).rejects.toThrow(
      "OAuth callback port conflict",
    )

    // The active flow survives: the listener still runs and its pending wait
    // still resolves.
    expect(McpOAuthCallback.isRunning()).toBe(true)
    const response = await fetch(`${firstUri}?code=code&state=state-conflict`)
    expect(response.status).toBe(200)
    expect(await callback).toBe("code")
  })

  test("an authenticate flow's own lease does not block rebinding a leftover listener", async () => {
    await McpOAuthCallback.ensureRunning("http://127.0.0.1:18012/first/callback")
    McpOAuthCallback.beginAuthFlow()
    // The authenticate path reports its own held lease so the conflict check
    // counts only OTHER flows: rebinding a listener with no active flows must
    // succeed instead of conflicting with the caller itself until process
    // restart (review finding).
    await McpOAuthCallback.ensureRunning("http://127.0.0.1:18013/second/callback", 1)
    expect(McpOAuthCallback.isRunning()).toBe(true)

    // endAuthFlow releases the lease: the rebound listener is idle now.
    McpOAuthCallback.endAuthFlow()
    expect(McpOAuthCallback.isRunning()).toBe(false)
  })
})
