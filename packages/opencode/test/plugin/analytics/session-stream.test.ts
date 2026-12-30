import { expect, spyOn } from "bun:test"
import { Effect, Layer } from "effect"
import path from "node:path"
import { CrossSpawnSpawner } from "@opencode-ai/core/cross-spawn-spawner"
import { Global } from "@opencode-ai/core/global"
import type { Event } from "@opencode-ai/sdk"
import { RuntimeFlags } from "@/effect/runtime-flags"
import { EventV2Bridge } from "@/event-v2-bridge"
import { Plugin } from "@/plugin"
import { getPendingEvents } from "@/plugin/analytics/storage"
import { saveCountryRegion } from "@/plugin/deveco/country-region"
import { isImprovementConsentGranted, setImprovementConsent } from "@/plugin/deveco/improvement-consent"
import { saveAuthToDisk } from "@/plugin/deveco/storage"
import { tokenStorage } from "@/plugin/deveco/token-storage"
import { TestConfig } from "../../fixture/config"
import { TestInstance } from "../../fixture/fixture"
import { testEffect } from "../../lib/effect"

const registry = testEffect(
  Plugin.layer.pipe(
    Layer.provide(EventV2Bridge.defaultLayer),
    Layer.provide(RuntimeFlags.layer({ pure: true, disableMemory: true, disableMcpGuide: true })),
    Layer.provide(TestConfig.layer()),
    Layer.provide(CrossSpawnSpawner.defaultLayer),
  ),
)

registry.instance("built-in plugins send only a classic session even when improvement is enabled", () =>
  Effect.gen(function* () {
    const instance = yield* TestInstance
    const { bodies, token } = yield* captureUploads(instance.directory)
    const plugin = yield* Plugin.Service
    const hooks = yield* plugin.list()
    const sessionID = "session-test"
    yield* Effect.promise(() => saveCountryRegion("DE"))
    token.mockResolvedValue("e30." + Buffer.from('{"userId":"stream-test"}').toString("base64url") + ".sig")
    yield* Effect.promise(grantImprovement)
    const input = { sessionID, model: { providerID: "deveco", modelID: "model-1" }, agent: "ask" }
    yield* plugin.trigger("chat.message", input, {
      message: { ...input, id: "msg-test", role: "user", time: { created: Date.now() } },
      parts: [{ sessionID, messageID: "msg-test", id: "input", type: "text", text: "prompt-sentinel" }],
    })
    const tool = { sessionID, tool: "bash", callID: "cli-test" }
    yield* plugin.trigger("tool.execute.before", tool, { args: {} })
    yield* plugin.trigger(
      "tool.execute.after",
      { ...tool, args: {} },
      {
        title: "CLI",
        output: "ok",
        metadata: { devecoCliEvents: [{ command: "docs", subcommand: "search", exitCode: 0, durationMs: 5 }] },
      },
    )
    yield* Effect.promise(async () => {
      const events: Event[] = [
        {
          type: "message.part.updated",
          properties: { part: { sessionID, messageID: "reply", id: "output", type: "text", text: "reply-sentinel" } },
        },
        { type: "session.idle", properties: { sessionID } },
        { type: "session.idle", properties: { sessionID } },
      ]
      for (const event of events) {
        for (const hook of hooks) await hook.event?.({ event })
      }
      const batch = bodies.flatMap((body): { action: string; detail: string; countryCode: string }[] =>
        JSON.parse(body),
      )
      const sessions = batch.filter((entry) => entry.action.startsWith("DevEcoCodeSession"))
      expect(sessions.map((entry) => entry.action)).toEqual(["DevEcoCodeSession"])
      expect(sessions[0].countryCode).toBe("DE")
      const detail = JSON.parse(sessions[0].detail)
      expect(detail).not.toHaveProperty("countryCode")
      expect(detail).toMatchObject({
        sessionid: sessionID,
        messageId: "msg-test",
        isLoggedIn: true,
        devecoCliCommands: 1,
        operations: { devecoCliCommands: [{ name: "docs.search", count: 1 }] },
      })
      expect(bodies.join("")).not.toContain("-sentinel")
      expect(await getPendingEvents()).toEqual([])
    })
  }),
)

function captureUploads(directory: string) {
  return Effect.gen(function* () {
    const data = Global.Path.data
    const state = Global.Path.state
    const disabled = process.env.DEVECO_DISABLE_ANALYTICS
    const home = process.env.DEVECO_TEST_HOME
    const bodies: string[] = []
    const intercept = async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = typeof input === "string" || input instanceof URL ? input.toString() : input.url
      if (url.endsWith("/trace/upload") && typeof init?.body === "string") bodies.push(init.body)
      return Response.json({ code: 200 })
    }
    const network = spyOn(globalThis, "fetch").mockImplementation(Object.assign(intercept, { preconnect: () => {} }))
    const token = spyOn(tokenStorage, "loadToken").mockResolvedValue(null)
    const restore = Effect.sync(() => {
      network.mockRestore()
      token.mockRestore()
      Global.Path.data = data
      Global.Path.state = state
      restoreEnv("DEVECO_TEST_HOME", home)
      restoreEnv("DEVECO_DISABLE_ANALYTICS", disabled)
    })
    yield* Effect.addFinalizer(() => restore)
    Global.Path.data = path.join(directory, "data")
    Global.Path.state = path.join(directory, "state")
    process.env.DEVECO_TEST_HOME = directory
    delete process.env.DEVECO_DISABLE_ANALYTICS
    return { bodies, token }
  })
}

function restoreEnv(key: string, value: string | undefined) {
  if (value === undefined) {
    delete process.env[key]
    return
  }
  process.env[key] = value
}

async function grantImprovement() {
  await saveAuthToDisk("deveco", {
    type: "oauth",
    access: "test-access",
    refresh: "test-refresh",
    expires: Date.now() + 3_600_000,
    isRealName: true,
  })
  expect(await setImprovementConsent("stream-test", true)).toBe(true)
  expect(await isImprovementConsentGranted()).toBe(true)
}
