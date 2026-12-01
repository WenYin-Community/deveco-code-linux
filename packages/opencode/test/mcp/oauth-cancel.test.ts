import { expect, mock, beforeEach } from "bun:test"
import { EventEmitter } from "events"
import { Effect, Fiber, Layer } from "effect"
import { awaitWithTimeout, pollWithTimeout, testEffect } from "../lib/effect"

// Track open() calls — a flow cancelled mid-startAuth must never reach it
let openCalledWith: string | undefined

void mock.module("open", () => ({
  default: async (url: string) => {
    openCalledWith = url
    return new EventEmitter()
  },
}))

// Mock UnauthorizedError to match the SDK's class
class MockUnauthorizedError extends Error {
  constructor() {
    super("Unauthorized")
    this.name = "UnauthorizedError"
  }
}

// Gate the transport's start() and finishAuth(): the mock signals entry and
// parks until the test releases it, so a removeAuth can land while the flow
// is in the vulnerable window.
interface Gate {
  entered: Promise<void>
  released: Promise<void>
  signal: () => void
  release: () => void
}

function makeGate(): Gate {
  let signal!: () => void
  let release!: () => void
  const entered = new Promise<void>((resolve) => (signal = resolve))
  const released = new Promise<void>((resolve) => (release = resolve))
  return { entered, released, signal, release }
}

let startGate: Gate | undefined
let finishGate: Gate | undefined

function armStartGate() {
  startGate = makeGate()
}

function armFinishGate() {
  finishGate = makeGate()
}

// Mock the transport constructors
void mock.module("@modelcontextprotocol/sdk/client/streamableHttp.js", () => ({
  StreamableHTTPClientTransport: class MockStreamableHTTP {
    authProvider: { redirectToAuthorization?: (url: URL) => Promise<void> } | undefined
    constructor(url: URL, options?: { authProvider?: { redirectToAuthorization?: (url: URL) => Promise<void> } }) {
      this.authProvider = options?.authProvider
    }
    async start() {
      const gate = startGate
      if (gate) {
        gate.signal()
        await gate.released
      }
      // Simulate the SDK OAuth redirect dance, then the auth error
      if (this.authProvider?.redirectToAuthorization) {
        await this.authProvider.redirectToAuthorization(new URL("https://auth.example.com/authorize?client_id=test"))
      }
      throw new MockUnauthorizedError()
    }
    async finishAuth(_code: string) {
      const gate = finishGate
      if (gate) {
        gate.signal()
        await gate.released
      }
    }
  },
}))

void mock.module("@modelcontextprotocol/sdk/client/sse.js", () => ({
  SSEClientTransport: class MockSSE {
    async start() {
      throw new Error("Mock SSE transport cannot connect")
    }
  },
}))

// Mock the MCP SDK Client to trigger the OAuth flow
void mock.module("@modelcontextprotocol/sdk/client/index.js", () => ({
  Client: class MockClient {
    setRequestHandler() {}

    async connect(transport: { start: () => Promise<void> }) {
      await transport.start()
    }

    getServerCapabilities() {
      return { tools: {} }
    }
  },
}))

// Mock UnauthorizedError in the auth module so instanceof checks work
void mock.module("@modelcontextprotocol/sdk/client/auth.js", () => ({
  UnauthorizedError: MockUnauthorizedError,
}))

beforeEach(() => {
  openCalledWith = undefined
  startGate = undefined
  finishGate = undefined
})

// Import modules after mocking
const { MCP } = await import("../../src/mcp/index")
const { EventV2Bridge } = await import("../../src/event-v2-bridge")
const { Config } = await import("../../src/config/config")
const { McpAuth } = await import("../../src/mcp/auth")
const { McpOAuthCallback } = await import("../../src/mcp/oauth-callback")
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

const withCallbackStop = Effect.addFinalizer(() => Effect.promise(() => McpOAuthCallback.stop()).pipe(Effect.ignore))

mcpTest.instance(
  "removeAuth during startAuth cancels the flow without opening the browser",
  () =>
    Effect.gen(function* () {
      yield* withCallbackStop

      const outcome = yield* MCP.Service.use((mcp) =>
        Effect.gen(function* () {
          const added = yield* mcp.add("test-oauth-cancel", {
            type: "remote",
            url: "https://example.com/mcp",
          })
          const before = added.status as Record<string, { status: string }>
          expect(before["test-oauth-cancel"]?.status).toBe("needs_auth")

          // Park the authenticate's transport start, then cancel mid-startAuth
          armStartGate()
          const flow = yield* mcp.authenticate("test-oauth-cancel").pipe(Effect.forkChild)

          yield* Effect.promise(() => startGate!.entered)
          yield* mcp.removeAuth("test-oauth-cancel")
          startGate!.release()

          const result = yield* awaitWithTimeout(
            Fiber.join(flow),
            "Timed out waiting for the cancelled authenticate",
            "5 seconds",
          )
          expect(result.status).toBe("failed")
          expect(result).toHaveProperty("error", "Authorization cancelled")
          expect(openCalledWith).toBeUndefined()
          // The cancelled flow cleaned up its transport: a follow-up
          // finishAuth is a graceful failure instead of picking up the stale
          // flow (or dying as a 500 defect).
          const late = yield* mcp.finishAuth("test-oauth-cancel", "code")
          expect(late.status).toBe("failed")
          expect(late).toHaveProperty("error", "No pending OAuth flow for MCP server: test-oauth-cancel")
        }),
      )
      return outcome
    }),
  { config: { mcp: {} } },
)

mcpTest.instance(
  "removeAuth during the finishAuth token exchange cancels the completion",
  () =>
    Effect.gen(function* () {
      yield* withCallbackStop

      const outcome = yield* MCP.Service.use((mcp) =>
        Effect.gen(function* () {
          const added = yield* mcp.add("test-oauth-finish", {
            type: "remote",
            url: "https://example.com/mcp",
          })
          const before = added.status as Record<string, { status: string }>
          expect(before["test-oauth-finish"]?.status).toBe("needs_auth")

          // Park the token exchange, then cancel mid-exchange
          armFinishGate()
          const flow = yield* mcp.finishAuth("test-oauth-finish", "code").pipe(Effect.forkChild)

          yield* Effect.promise(() => finishGate!.entered)
          yield* mcp.removeAuth("test-oauth-finish")
          finishGate!.release()

          const result = yield* awaitWithTimeout(
            Fiber.join(flow),
            "Timed out waiting for the cancelled finishAuth",
            "5 seconds",
          )
          expect(result.status).toBe("failed")
          expect(result).toHaveProperty("error", "Authorization cancelled")
        }),
      )
      return outcome
    }),
  { config: { mcp: {} } },
)

mcpTest.instance(
  "the manual auth flow closes its callback listener at finishAuth",
  () =>
    Effect.gen(function* () {
      yield* withCallbackStop

      const outcome = yield* MCP.Service.use((mcp) =>
        Effect.gen(function* () {
          yield* mcp.add("manual-flow-server", {
            type: "remote",
            url: "https://example.com/mcp",
            oauth: { callbackPort: 18014 },
          })

          // The manual flow (POST /mcp/:name/auth + callback): startAuth binds
          // the listener but registers no pending and holds no lease.
          const started = yield* mcp.startAuth("manual-flow-server")
          expect(started.authorizationUrl).toContain("auth.example.com")
          expect(McpOAuthCallback.isRunning()).toBe(true)

          // Only the finishAuth terminal closes the leftover listener —
          // without it the callback server outlives the flow (review finding).
          const finished = yield* mcp.finishAuth("manual-flow-server", "code")
          expect(finished.status).toBe("needs_auth")
          expect(McpOAuthCallback.isRunning()).toBe(false)
        }),
      )
      return outcome
    }),
  { config: { mcp: {} } },
)

mcpTest.instance(
  "an authenticate flow rebinds a listener the manual auth flow left behind",
  () =>
    Effect.gen(function* () {
      yield* withCallbackStop

      const outcome = yield* MCP.Service.use((mcp) =>
        Effect.gen(function* () {
          // An abandoned manual flow on port 18014: its listener lingers with
          // no pending and no lease.
          yield* mcp.add("lingering-server", {
            type: "remote",
            url: "https://example.com/mcp",
            oauth: { callbackPort: 18014 },
          })
          yield* mcp.startAuth("lingering-server")
          expect(McpOAuthCallback.isRunning()).toBe(true)

          // A different-port authenticate must not count its OWN startup lease
          // as an active conflict: it stops the leftover listener, rebinds,
          // and reaches the browser step instead of failing until process
          // restart (review finding).
          yield* mcp.add("rebind-server", {
            type: "remote",
            url: "https://example.com/mcp",
            oauth: { callbackPort: 18015 },
          })
          const flow = yield* mcp.authenticate("rebind-server").pipe(Effect.forkChild)
          yield* pollWithTimeout(
            Effect.sync(() => (openCalledWith ? openCalledWith : undefined)),
            "the rebind authenticate never opened the browser: the leftover manual listener blocked it",
            "5 seconds",
          )

          yield* mcp.removeAuth("rebind-server")
          const result = yield* awaitWithTimeout(
            Fiber.join(flow),
            "Timed out waiting for the cancelled authenticate",
            "5 seconds",
          )
          expect(result.status).toBe("failed")
          expect(result).toHaveProperty("error", "Authorization cancelled")
          expect(McpOAuthCallback.isRunning()).toBe(false)
        }),
      )
      return outcome
    }),
  { config: { mcp: {} } },
)

