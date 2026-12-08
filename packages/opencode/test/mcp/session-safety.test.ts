import { expect, mock } from "bun:test"
import type { SessionV1 } from "@opencode-ai/core/v1/session"
import { Deferred, Effect, Fiber, Layer } from "effect"
import { testEffect } from "../lib/effect"
import { TestInstance } from "../fixture/fixture"

// Minimal SDK mocks: a stdio transport that connects immediately and a Client
// that lists one tool. The session-safety assertions below do not depend on
// SDK behavior — the mocks only let MCP.add() reach "connected".
class MockStdioTransport {
  stderr: null = null
  pid = 123
  constructor(_opts: unknown) {}
  async start() {}
  async close() {}
}
void mock.module("@modelcontextprotocol/sdk/client/stdio.js", () => ({ StdioClientTransport: MockStdioTransport }))

void mock.module("@modelcontextprotocol/sdk/client/index.js", () => ({
  Client: class MockClient {
    transport: unknown
    async connect(transport: { start: () => Promise<void> }) {
      this.transport = transport
      await transport.start()
    }
    setRequestHandler() {}
    setNotificationHandler() {}
    getServerCapabilities() {
      return { tools: {} }
    }
    async listTools() {
      return {
        tools: [{ name: "demo_tool", description: "demo", inputSchema: { type: "object", properties: {} } }],
      }
    }
    async close() {}
  },
}))

const { MCP } = await import("../../src/mcp/index")
const { SessionRunState } = await import("../../src/session/run-state")
const { McpConfigWriter } = await import("../../src/mcp/config-writer")
const { Config } = await import("../../src/config/config")
const { InstanceState } = await import("../../src/effect/instance-state")
const { disposeInstance } = await import("../../src/effect/instance-registry")
const { SessionID } = await import("../../src/session/schema")

const it = testEffect(Layer.mergeAll(MCP.defaultLayer, SessionRunState.defaultLayer, Config.defaultLayer))

/**
 * NFR-1 session-safety regression (design doc §8.3/§14/§16). Instance disposal
 * cancels every running session turn through the SessionRunState finalizer —
 * that is the mechanism this file guards against. The first test proves the
 * guard detects a real disposal (interrupted flips to true); the second runs
 * the full MCP management write path mid-turn and asserts nothing is
 * interrupted.
 */

const startTurn = Effect.fnUntraced(function* () {
  const runState = yield* SessionRunState.Service
  const started = yield* Deferred.make<void>()
  const gate = yield* Deferred.make<void>()
  const interrupted = { current: false }
  const parts = {} as SessionV1.WithParts
  const turn = yield* runState
    .ensureRunning(
      SessionID.make("ses_mcp_safety"),
      Effect.sync(() => {
        interrupted.current = true
        return parts
      }),
      Effect.gen(function* () {
        yield* Deferred.succeed(started, undefined)
        yield* Deferred.await(gate)
        return parts
      }),
    )
    .pipe(Effect.forkChild)
  // The turn is only "in flight" once the runner has registered and started.
  yield* Deferred.await(started)
  return { gate, interrupted, turn, parts }
})

const sleep = (ms: number) => Effect.promise(() => new Promise((resolve) => setTimeout(resolve, ms)))

it.instance("instance disposal interrupts in-flight session runners (guard sensitivity)", () =>
  Effect.gen(function* () {
    const { gate, interrupted, turn, parts } = yield* startTurn()
    const { directory } = yield* TestInstance

    // The counterfactual: a real instance disposal cancels the runner via the
    // SessionRunState finalizer. If this ever stops failing, the regression
    // test below no longer proves anything.
    yield* Effect.promise(() => disposeInstance(directory))
    const deadline = Date.now() + 2_000
    while (!interrupted.current && Date.now() < deadline) yield* sleep(20)
    expect(interrupted.current).toBe(true)

    const outcome = yield* Fiber.join(turn)
    expect(outcome).toBe(parts)
    yield* Deferred.succeed(gate, undefined).pipe(Effect.ignore)
  }),
)

it.instance("MCP management write path never interrupts in-flight session runners", () =>
  Effect.gen(function* () {
    const { gate, interrupted, turn, parts } = yield* startTurn()
    const ctx = yield* InstanceState.context
    const entry = {
      directory: ctx.directory,
      worktree: ctx.worktree,
      projectID: ctx.project.id,
    }
    const mcp = yield* MCP.Service
    const configSvc = yield* Config.Service
    const config = { type: "local" as const, command: ["echo", "safety"] }

    // Add — the handler's exact order: file write, global config cache
    // invalidation, runtime registration.
    yield* Effect.promise(() => McpConfigWriter.write("global", entry, "srv", config))
    yield* configSvc.invalidate()
    yield* mcp.add("srv", config)
    expect((yield* mcp.status())["srv"]?.status).toBe("connected")

    // Disable — lightweight flip: lock-scoped single-field write + cache
    // invalidation + runtime update.
    yield* Effect.promise(() => McpConfigWriter.setEnabled("global", entry, "srv", false))
    yield* configSvc.invalidate()
    yield* mcp.add("srv", { ...config, enabled: false })
    expect((yield* mcp.status())["srv"]?.status).toBe("disabled")

    // Delete — file removal + cache invalidation + runtime removal. The file
    // (what detail/the plugin reads) must no longer contain the entry; the
    // legacy status map falls back to the stale instance snapshot until
    // rebuild, matching CLI/manual-delete behavior — only assert no live
    // connection remains.
    yield* Effect.promise(() => McpConfigWriter.remove("global", entry, "srv"))
    yield* configSvc.invalidate()
    yield* mcp.remove("srv")
    expect((yield* Effect.promise(() => McpConfigWriter.readMerged(entry)))["srv"]).toBeUndefined()
    expect((yield* mcp.status())["srv"]?.status).not.toBe("connected")

    // The turn survived the whole management write path.
    expect(interrupted.current).toBe(false)

    yield* Deferred.succeed(gate, undefined)
    const outcome = yield* Fiber.join(turn)
    expect(outcome).toBe(parts)
    expect(interrupted.current).toBe(false)
  }),
)
