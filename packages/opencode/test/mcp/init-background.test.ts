import { beforeEach, describe, expect, mock } from "bun:test"
import { Effect, Exit, Fiber, Layer } from "effect"
import { pollWithTimeout, testEffect } from "../lib/effect"

class MockUnauthorizedError extends Error {
  constructor() {
    super("Unauthorized")
    this.name = "UnauthorizedError"
  }
}

// Park the background connect's transport start until the test releases it:
// the instance init must not wait for it, and the settled read model must.
let startGate: {
  entered: Promise<void>
  released: Promise<void>
  signal: () => void
  release: () => void
} | undefined

function armStartGate() {
  let signal!: () => void
  let release!: () => void
  const entered = new Promise<void>((resolve) => (signal = resolve))
  const released = new Promise<void>((resolve) => (release = resolve))
  startGate = { entered, released, signal, release }
}

// Observable connect bookkeeping: every transport start stands for one real
// connect attempt — same-name operations must join the bootstrap attempt
// instead of spawning a second connection.
let transportStarts = 0

void mock.module("@modelcontextprotocol/sdk/client/streamableHttp.js", () => ({
  StreamableHTTPClientTransport: class MockStreamableHTTP {
    authProvider: { redirectToAuthorization?: (url: URL) => Promise<void> } | undefined
    constructor(_url: URL, options?: { authProvider?: { redirectToAuthorization?: (url: URL) => Promise<void> } }) {
      this.authProvider = options?.authProvider
    }
    async start() {
      transportStarts++
      const gate = startGate
      if (gate) {
        gate.signal()
        await gate.released
      }
      if (this.authProvider?.redirectToAuthorization) {
        await this.authProvider.redirectToAuthorization(new URL("https://auth.example.com/authorize?client_id=test"))
      }
      throw new MockUnauthorizedError()
    }
    async finishAuth(_code: string) {}
    async close() {}
  },
}))

void mock.module("@modelcontextprotocol/sdk/client/sse.js", () => ({
  SSEClientTransport: class MockSSE {
    async start() {
      throw new Error("Mock SSE transport cannot connect")
    }
  },
}))

void mock.module("@modelcontextprotocol/sdk/client/index.js", () => ({
  Client: class MockClient {
    setRequestHandler() {}
    setNotificationHandler() {}
    getServerCapabilities() {
      return { tools: {} }
    }
    async connect(transport: { start: () => Promise<void> }) {
      await transport.start()
    }
    async close() {}
  },
}))

void mock.module("@modelcontextprotocol/sdk/client/auth.js", () => ({
  UnauthorizedError: MockUnauthorizedError,
}))

beforeEach(() => {
  startGate = undefined
  transportStarts = 0
})

// Import modules after mocking
const { MCP } = await import("../../src/mcp/index")
const { EventV2Bridge } = await import("../../src/event-v2-bridge")
const { Config } = await import("../../src/config/config")
const { McpAuth } = await import("../../src/mcp/auth")
const { FSUtil } = await import("@opencode-ai/core/fs-util")
const { CrossSpawnSpawner } = await import("@opencode-ai/core/cross-spawn-spawner")
const mcpTest = testEffect(
  MCP.layer.pipe(
    Layer.provide(McpAuth.defaultLayer),
    Layer.provideMerge(EventV2Bridge.defaultLayer),
    Layer.provide(Config.defaultLayer),
    Layer.provide(CrossSpawnSpawner.defaultLayer),
    Layer.provide(FSUtil.defaultLayer),
  ),
)

const config = (name: string) => ({
  mcp: {
    [name]: {
      type: "remote" as const,
      url: "https://example.com/mcp",
    },
  },
})

describe("mcp init", () => {
  mcpTest.instance(
    "the settings-page snapshot returns immediately while a configured server connects in the background",
    () =>
      MCP.Service.use((mcp) =>
        Effect.gen(function* () {
          armStartGate()

          // The gated transport start can never complete before the release
          // below, so a completed read proves the snapshot did not wait for
          // the connect — one slow server cannot block the settings page. The
          // still-connecting server is absent from the response: the detail
          // contract's status field is optional and the plugin renders a
          // null-status row as its connecting state.
          const early = yield* mcp.statusSnapshot()
          expect(early["gated-server"]).toBeUndefined()

          startGate!.release()
          const status = yield* pollWithTimeout(
            Effect.map(mcp.statusSnapshot(), (s) =>
              s["gated-server"]?.status === "needs_auth" ? s["gated-server"] : undefined,
            ),
            "the background connect never converged to needs_auth",
            "5 seconds",
          )
          expect(status?.status).toBe("needs_auth")
        }),
      ),
    { config: config("gated-server") },
  )

  mcpTest.instance(
    "the settled read model blocks until the background connect finishes",
    () =>
      MCP.Service.use((mcp) =>
        Effect.gen(function* () {
          armStartGate()

          // CLI `mcp list` and the TUI/app status queries keep the
          // pre-async contract: the first reader pays the bootstrap. The
          // read must not complete while the connect is gated...
          const early = yield* mcp.status().pipe(
            Effect.timeoutOrElse({
              duration: "150 millis",
              orElse: () => Effect.succeed("blocked" as const),
            }),
          )
          expect(early).toBe("blocked")

          // ...and converges to the terminal status once it finishes.
          startGate!.release()
          const status = yield* pollWithTimeout(
            Effect.map(mcp.status(), (s) => s["gated-server"] ?? undefined),
            "the settled status never converged",
            "5 seconds",
          )
          expect(status?.status).toBe("needs_auth")
        }),
      ),
    { config: config("gated-server") },
  )

  mcpTest.instance(
    "a same-config add during the bootstrap window joins the in-flight connect instead of racing it",
    () =>
      MCP.Service.use((mcp) =>
        Effect.gen(function* () {
          armStartGate()

          // Trigger the instance init: the background connect is gated
          // in-flight.
          yield* mcp.statusSnapshot()
          yield* Effect.promise(() => startGate!.entered)

          // A same-name, same-config write while the bootstrap connect is in
          // flight joins its single flight (design doc §10.3): no second
          // transport start, and the write waits for the first attempt.
          const added = yield* mcp
            .add("gated-server", {
              type: "remote",
              url: "https://example.com/mcp",
            })
            .pipe(Effect.forkScoped)
          const early = yield* Fiber.await(added).pipe(
            Effect.timeoutOrElse({
              duration: "150 millis",
              orElse: () => Effect.succeed("still in flight" as const),
            }),
          )
          expect(early).toBe("still in flight")

          startGate!.release()
          const exit = yield* Fiber.await(added)
          expect(Exit.isSuccess(exit)).toBe(true)
          expect(transportStarts).toBe(1)
        }),
      ),
    { config: config("gated-server") },
  )
})
