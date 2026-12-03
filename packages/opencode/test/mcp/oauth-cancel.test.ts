import { expect, mock, beforeEach } from "bun:test"
import { EventEmitter } from "events"
import { Effect, Exit, Fiber, Layer } from "effect"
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
let defsGate: Gate | undefined

// Direct-connect mode: when set, the transport's start() succeeds without
// the OAuth dance — the startAuth direct-connect branch (existing
// credentials satisfy the connect).
let connectSucceeds = false

// Connect-failure mode: when set, the transport's start() throws a plain
// network error after the listener bind and the oauthState write — the
// startAuth die path.
let connectError = false

// Clients closed by the flow-under-test's cleanup paths.
const closedClients: object[] = []

function armStartGate() {
  startGate = makeGate()
}

// Drop the gate after the parked flow captured it: later flows' start() sails
// through, so the test can sequence "new flow fully settles, THEN the old
// one returns" deterministically (review sequence).
function disarmStartGate() {
  startGate = undefined
}

function armFinishGate() {
  finishGate = makeGate()
}

function armDefsGate() {
  defsGate = makeGate()
}

// Mock the transport constructors
void mock.module("@modelcontextprotocol/sdk/client/streamableHttp.js", () => ({
  StreamableHTTPClientTransport: class MockStreamableHTTP {
    authProvider: ProviderLike | undefined
    constructor(url: URL, options?: { authProvider?: ProviderLike }) {
      this.authProvider = options?.authProvider
    }
    async start() {
      const gate = startGate
      if (gate) {
        gate.signal()
        await gate.released
      }
      if (connectError) throw new Error("connect ECONNREFUSED (mock)")
      if (connectSucceeds) return
      // Simulate the SDK OAuth redirect dance, then the auth error. The
      // verifier save is what the real SDK does mid-dance: a flow released
      // after a cancel re-writes the entry the cancelling removeAuth already
      // removed — the store upserts it back to life.
      if (this.authProvider?.redirectToAuthorization) {
        await this.authProvider.saveCodeVerifier?.("late-verifier")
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

// The subset of McpOAuthProvider the mock transport drives.
interface ProviderLike {
  redirectToAuthorization?: (url: URL) => Promise<void>
  saveCodeVerifier?: (codeVerifier: string) => Promise<void>
}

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
    setNotificationHandler() {}

    async connect(transport: { start: () => Promise<void> }) {
      await transport.start()
    }

    async close() {
      closedClients.push(this)
    }

    getServerCapabilities() {
      return { tools: {} }
    }

    // Gateable tool listing so a test can cancel the flow while the
    // direct-connect branch runs its defs round trip.
    async listTools() {
      const gate = defsGate
      if (gate) {
        gate.signal()
        await gate.released
      }
      return { tools: [{ name: "test_tool", inputSchema: { type: "object", properties: {} } }] }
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
  defsGate = undefined
  connectSucceeds = false
  connectError = false
  closedClients.length = 0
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
  "removeAuth during the manual authStart aborts the flow without residue",
  () =>
    Effect.gen(function* () {
      yield* withCallbackStop

      const outcome = yield* MCP.Service.use((mcp) =>
        Effect.gen(function* () {
          yield* mcp.add("manual-cancel-server", {
            type: "remote",
            url: "https://example.com/mcp",
            oauth: { callbackPort: 18016 },
          })

          // Park the manual start, then cancel mid-startAuth: removeAuth's
          // generation bump is the only record — the parked start has not
          // registered the flow's transport yet, so cancelPending has
          // nothing to reject.
          armStartGate()
          const flow = yield* mcp.authStart("manual-cancel-server").pipe(Effect.forkChild)

          yield* Effect.promise(() => startGate!.entered)
          yield* mcp.removeAuth("manual-cancel-server")
          startGate!.release()

          const result = yield* awaitWithTimeout(
            Fiber.join(flow),
            "Timed out waiting for the cancelled manual authStart",
            "5 seconds",
          )
          // The abort reports "no authorization needed", not the cancelled
          // flow's URL — the plugin side is already silent for a cancelled
          // flow, and its empty-URL path reruns the auto flow.
          expect(result.authorizationUrl).toBe("")
          expect(result.oauthState).toBe("")
          // No residue: the cancelled flow's transport registration and
          // oauthState are gone, so a late finishAuth is the graceful no-flow
          // failure instead of picking up the stale flow.
          const late = yield* mcp.finishAuth("manual-cancel-server", "code")
          expect(late.status).toBe("failed")
          expect(late).toHaveProperty("error", "No pending OAuth flow for MCP server: manual-cancel-server")
          const state = yield* McpAuth.Service.use((a) => a.getOAuthState("manual-cancel-server")).pipe(
            Effect.provide(McpAuth.defaultLayer),
          )
          expect(state).toBeUndefined()
          // No listener lingers either: the terminal leaves the callback
          // server down once no other flow needs it.
          expect(McpOAuthCallback.isRunning()).toBe(false)
        }),
      )
      return outcome
    }),
  { config: { mcp: {} } },
)

mcpTest.instance(
  "the manual authStart direct-connect branch closes its client and clears the oauthState",
  () =>
    Effect.gen(function* () {
      yield* withCallbackStop

      const outcome = yield* MCP.Service.use((mcp) =>
        Effect.gen(function* () {
          yield* mcp.add("manual-direct-server", {
            type: "remote",
            url: "https://example.com/mcp",
            oauth: { callbackPort: 18017 },
          })

          // Existing credentials satisfy the start: the connect succeeds
          // without the OAuth dance and startAuth returns the empty-URL
          // direct-connect branch with an unconsumed client.
          connectSucceeds = true
          const result = yield* mcp.authStart("manual-direct-server")

          expect(result.authorizationUrl).toBe("")
          // The unconsumed direct-connect client was closed, not leaked
          // through the HTTP response (the plugin reruns authenticate, whose
          // own direct connect is the one that gets stored).
          expect(closedClients).toHaveLength(1)
          // The oauthState startAuth wrote for a flow that never needed one
          // is cleared — asserted directly so removing the clear fails the
          // test (review finding), not just the client close.
          const state = yield* McpAuth.Service.use((a) => a.getOAuthState("manual-direct-server")).pipe(
            Effect.provide(McpAuth.defaultLayer),
          )
          expect(state).toBeUndefined()
          // The listener this start bound (no lease held it, no pending
          // registered) is closed at the terminal like the finishAuth and
          // removeAuth hygiene — asserted directly so removing the
          // stopIfIdle fails the test, not just the client close.
          expect(McpOAuthCallback.isRunning()).toBe(false)
        }),
      )
      return outcome
    }),
  { config: { mcp: {} } },
)

mcpTest.instance(
  "a manual authStart restart after a cancel survives the late old start",
  () =>
    Effect.gen(function* () {
      yield* withCallbackStop

      const outcome = yield* MCP.Service.use((mcp) =>
        Effect.gen(function* () {
          yield* mcp.add("manual-race-server", {
            type: "remote",
            url: "https://example.com/mcp",
            oauth: { callbackPort: 18018 },
          })

          // The old manual start parks inside its startAuth...
          armStartGate()
          const oldGate = startGate!
          const oldFlow = yield* mcp.authStart("manual-race-server").pipe(Effect.forkChild)
          yield* Effect.promise(() => oldGate.entered)
          // The parked flow captured the gate; drop it so the restart below
          // runs to completion instead of parking behind the same one.
          disarmStartGate()

          // ...the user cancels (removeAuth completes, the plugin may restart
          // immediately) and DOES restart — the new manual start queues
          // behind the still-parked old one through the shared single-flight
          // serialization, so the old flow's late registration and cleanup
          // cannot interleave after the new flow already settled.
          yield* mcp.removeAuth("manual-race-server")
          const newFlow = yield* mcp.authStart("manual-race-server").pipe(Effect.forkChild)

          // Give the restart a beat to settle its own start: under the
          // serialization it simply queues behind the old flow (which the
          // release below then lets finish, cleanup included); without the
          // serialization it completes — writing its oauthState and
          // registering its transport — so the late old start's registration
          // and cleanup land ON TOP of a settled new flow, exactly the review
          // sequence.
          yield* Effect.sleep("500 millis")

          // The old start finally returns, landing its own registration and
          // cleanup AFTER the restart — without the serialization it clobbered
          // and then wiped the new flow's oauthState and transport (review
          // finding).
          oldGate.release()

          const oldResult = yield* awaitWithTimeout(
            Fiber.join(oldFlow),
            "Timed out waiting for the old manual authStart",
            "5 seconds",
          )
          expect(oldResult.authorizationUrl).toBe("")

          // The restart ran only after the old flow fully settled: it owns a
          // real flow with its own URL and stored state.
          const newResult = yield* awaitWithTimeout(
            Fiber.join(newFlow),
            "Timed out waiting for the restarted manual authStart",
            "5 seconds",
          )
          expect(newResult.authorizationUrl).toContain("auth.example.com")
          const state = yield* McpAuth.Service.use((a) => a.getOAuthState("manual-race-server")).pipe(
            Effect.provide(McpAuth.defaultLayer),
          )
          expect(state).toBe(newResult.oauthState)

          // And its transport survived the old flow's late cleanup: a
          // finishAuth reaches the exchange instead of "No pending OAuth
          // flow" (the mock connect afterwards fails on its own terms —
          // only the no-pending message is the residue signature).
          const finished = yield* mcp.finishAuth("manual-race-server", "code")
          expect("error" in finished ? String(finished.error) : "").not.toContain("No pending OAuth flow")
          // The listener the old flow's terminal released and the restart
          // rebound is down again once the restarted flow settles.
          expect(McpOAuthCallback.isRunning()).toBe(false)
        }),
      )
      return outcome
    }),
  { config: { mcp: {} } },
)

mcpTest.instance(
  "a cancel landing while a restart is queued kills it before it starts",
  () =>
    Effect.gen(function* () {
      yield* withCallbackStop

      const outcome = yield* MCP.Service.use((mcp) =>
        Effect.gen(function* () {
          yield* mcp.add("queued-cancel-server", {
            type: "remote",
            url: "https://example.com/mcp",
            oauth: { callbackPort: 18019 },
          })

          // The old manual start parks inside its startAuth...
          armStartGate()
          const oldGate = startGate!
          const oldFlow = yield* mcp.authStart("queued-cancel-server").pipe(Effect.forkChild)
          yield* Effect.promise(() => oldGate.entered)
          disarmStartGate()

          // ...the user cancels and DOES restart — the restart queues behind
          // the still-parked old flow through the shared single-flight
          // serialization...
          yield* mcp.removeAuth("queued-cancel-server")
          const queuedFlow = yield* mcp.authStart("queued-cancel-server").pipe(Effect.forkChild)
          yield* Effect.sleep("500 millis")

          // ...then cancels the restart too, while it is still waiting in
          // the queue. When the old flow settles and the queued restart
          // finally runs, its admission predates that cancel — it must abort
          // BEFORE startAuth instead of sampling the post-cancel generation
          // at execution time and delivering a live flow for a request the
          // user cancelled (review finding).
          yield* mcp.removeAuth("queued-cancel-server")
          oldGate.release()

          const oldResult = yield* awaitWithTimeout(
            Fiber.join(oldFlow),
            "Timed out waiting for the cancelled old manual authStart",
            "5 seconds",
          )
          expect(oldResult.authorizationUrl).toBe("")

          const queuedResult = yield* awaitWithTimeout(
            Fiber.join(queuedFlow),
            "Timed out waiting for the cancelled queued authStart",
            "5 seconds",
          )
          // No URL, and no residue: the queued restart never bound the
          // listener, wrote the oauthState or registered a transport.
          expect(queuedResult.authorizationUrl).toBe("")
          expect(queuedResult.oauthState).toBe("")
          const late = yield* mcp.finishAuth("queued-cancel-server", "code")
          expect(late).toHaveProperty("error", "No pending OAuth flow for MCP server: queued-cancel-server")
          const state = yield* McpAuth.Service.use((a) => a.getOAuthState("queued-cancel-server")).pipe(
            Effect.provide(McpAuth.defaultLayer),
          )
          expect(state).toBeUndefined()
          expect(McpOAuthCallback.isRunning()).toBe(false)
        }),
      )
      return outcome
    }),
  { config: { mcp: {} } },
)

mcpTest.instance(
  "a cancel landing while an authenticate is queued behind a manual start kills it too",
  () =>
    Effect.gen(function* () {
      yield* withCallbackStop

      const outcome = yield* MCP.Service.use((mcp) =>
        Effect.gen(function* () {
          yield* mcp.add("queued-cancel-auto-server", {
            type: "remote",
            url: "https://example.com/mcp",
            oauth: { callbackPort: 18020 },
          })

          // A manual start parks inside its startAuth; the auto authenticate
          // queues behind it through the shared single-flight serialization.
          armStartGate()
          const oldGate = startGate!
          const oldFlow = yield* mcp.authStart("queued-cancel-auto-server").pipe(Effect.forkChild)
          yield* Effect.promise(() => oldGate.entered)
          disarmStartGate()

          yield* mcp.removeAuth("queued-cancel-auto-server")
          const queuedFlow = yield* mcp.authenticate("queued-cancel-auto-server").pipe(Effect.forkChild)
          yield* Effect.sleep("500 millis")

          // The queued authenticate is cancelled while still waiting: like
          // the manual restart above, it must abort before its body starts a
          // browser flow for a request the user already cancelled.
          yield* mcp.removeAuth("queued-cancel-auto-server")
          oldGate.release()

          const oldResult = yield* awaitWithTimeout(
            Fiber.join(oldFlow),
            "Timed out waiting for the cancelled old manual authStart",
            "5 seconds",
          )
          expect(oldResult.authorizationUrl).toBe("")

          const queuedResult = yield* awaitWithTimeout(
            Fiber.join(queuedFlow),
            "Timed out waiting for the cancelled queued authenticate",
            "5 seconds",
          )
          expect(queuedResult.status).toBe("failed")
          expect(queuedResult).toHaveProperty("error", "Authorization cancelled")
          // The aborted authenticate never reached the browser step.
          expect(openCalledWith).toBeUndefined()
          expect(McpOAuthCallback.isRunning()).toBe(false)
        }),
      )
      return outcome
    }),
  { config: { mcp: {} } },
)

mcpTest.instance(
  "a cancel landing while a direct-connect authenticate lists tools loses the store",
  () =>
    Effect.gen(function* () {
      yield* withCallbackStop

      const outcome = yield* MCP.Service.use((mcp) =>
        Effect.gen(function* () {
          yield* mcp.add("direct-cancel-server", {
            type: "remote",
            url: "https://example.com/mcp",
            oauth: { callbackPort: 18021 },
          })

          // Existing credentials satisfy the connect; the flow parks inside
          // the defs listing that precedes the store.
          connectSucceeds = true
          armDefsGate()
          const flow = yield* mcp.authenticate("direct-cancel-server").pipe(Effect.forkChild)
          yield* Effect.promise(() => defsGate!.entered)

          // The user cancels while the listing runs: the connection must not
          // be stored afterwards — the cancel wins over the late store, the
          // in-memory twin of finishAuthFlow's post-exchange re-remove.
          yield* mcp.removeAuth("direct-cancel-server")
          defsGate!.release()

          const result = yield* awaitWithTimeout(
            Fiber.join(flow),
            "Timed out waiting for the cancelled direct-connect authenticate",
            "5 seconds",
          )
          expect(result.status).toBe("failed")
          expect(result).toHaveProperty("error", "Authorization cancelled")
          // The cancelled connection was closed, not stored.
          expect(closedClients).toHaveLength(1)
          const state = yield* McpAuth.Service.use((a) => a.getOAuthState("direct-cancel-server")).pipe(
            Effect.provide(McpAuth.defaultLayer),
          )
          expect(state).toBeUndefined()
          expect(McpOAuthCallback.isRunning()).toBe(false)
        }),
      )
      return outcome
    }),
  { config: { mcp: {} } },
)

mcpTest.instance(
  "an authenticate restart after a cancel starts its own flow instead of inheriting the dying one's failure",
  () =>
    Effect.gen(function* () {
      yield* withCallbackStop

      const outcome = yield* MCP.Service.use((mcp) =>
        Effect.gen(function* () {
          yield* mcp.add("auto-restart-server", {
            type: "remote",
            url: "https://example.com/mcp",
            oauth: { callbackPort: 18023 },
          })

          // The dying authenticate parks inside its startAuth...
          armStartGate()
          const oldGate = startGate!
          const dyingFlow = yield* mcp.authenticate("auto-restart-server").pipe(Effect.forkChild)
          yield* Effect.promise(() => oldGate.entered)
          disarmStartGate()

          // ...the user cancels, then restarts: the restart is admitted at
          // the post-cancel generation.
          yield* mcp.removeAuth("auto-restart-server")
          const restart = yield* mcp.authenticate("auto-restart-server").pipe(Effect.forkChild)
          yield* Effect.sleep("500 millis")

          oldGate.release()

          const dyingResult = yield* awaitWithTimeout(
            Fiber.join(dyingFlow),
            "Timed out waiting for the cancelled authenticate",
            "5 seconds",
          )
          expect(dyingResult.status).toBe("failed")
          expect(dyingResult).toHaveProperty("error", "Authorization cancelled")

          // The restart carries the post-cancel generation in its single
          // flight payload, so it must run its OWN flow and reach the
          // browser step — a same-payload join would inherit the dying
          // flow's "Authorization cancelled" and never open anything
          // (review finding).
          yield* pollWithTimeout(
            Effect.sync(() => (openCalledWith ? openCalledWith : undefined)),
            "the restarted authenticate inherited the dying flow's failure and never opened a browser",
            "5 seconds",
          )

          // Settle the restarted flow's callback wait before teardown.
          yield* mcp.removeAuth("auto-restart-server")
        }),
      )
      return outcome
    }),
  { config: { mcp: {} } },
)

mcpTest.instance(
  "same-generation manual starts join into one flow",
  () =>
    Effect.gen(function* () {
      yield* withCallbackStop

      const outcome = yield* MCP.Service.use((mcp) =>
        Effect.gen(function* () {
          yield* mcp.add("double-start-server", {
            type: "remote",
            url: "https://example.com/mcp",
            oauth: { callbackPort: 18024 },
          })

          // The first start parks inside its startAuth; the duplicate is
          // admitted at the SAME generation (no cancel between them).
          armStartGate()
          const firstGate = startGate!
          const first = yield* mcp.authStart("double-start-server").pipe(Effect.forkChild)
          yield* Effect.promise(() => firstGate.entered)
          disarmStartGate()
          const second = yield* mcp.authStart("double-start-server").pipe(Effect.forkChild)
          yield* Effect.sleep("500 millis")

          firstGate.release()

          const firstResult = yield* awaitWithTimeout(
            Fiber.join(first),
            "Timed out waiting for the first manual authStart",
            "5 seconds",
          )
          const secondResult = yield* awaitWithTimeout(
            Fiber.join(second),
            "Timed out waiting for the duplicate manual authStart",
            "5 seconds",
          )
          expect(firstResult.authorizationUrl).toContain("auth.example.com")
          // The duplicate joined the in-flight start: ONE flow with ONE
          // oauthState and transport — not a second start overwriting the
          // first's and leaving its URL dead (review finding).
          expect(secondResult.authorizationUrl).toBe(firstResult.authorizationUrl)
          expect(secondResult.oauthState).toBe(firstResult.oauthState)
          const finished = yield* mcp.finishAuth("double-start-server", "code")
          expect("error" in finished ? String(finished.error) : "").not.toContain("No pending OAuth flow")
          expect(McpOAuthCallback.isRunning()).toBe(false)
        }),
      )
      return outcome
    }),
  { config: { mcp: {} } },
)

mcpTest.instance(
  "a startAuth that dies mid-connect leaves no state and no listener behind",
  () =>
    Effect.gen(function* () {
      yield* withCallbackStop

      const outcome = yield* MCP.Service.use((mcp) =>
        Effect.gen(function* () {
          yield* mcp.add("die-start-server", {
            type: "remote",
            url: "https://example.com/mcp",
            oauth: { callbackPort: 18025 },
          })

          // A plain network error after the listener bind and the oauthState
          // write: startAuth dies, and the die path must still clear its own
          // residue (review finding).
          connectError = true
          const outcome = yield* mcp.authStart("die-start-server").pipe(Effect.exit)
          expect(Exit.isSuccess(outcome)).toBe(false)

          const state = yield* McpAuth.Service.use((a) => a.getOAuthState("die-start-server")).pipe(
            Effect.provide(McpAuth.defaultLayer),
          )
          expect(state).toBeUndefined()
          expect(McpOAuthCallback.isRunning()).toBe(false)
        }),
      )
      return outcome
    }),
  { config: { mcp: {} } },
)

mcpTest.instance(
  "a cancelled flow's terminal re-removes the entry the SDK dance resurrects",
  () =>
    Effect.gen(function* () {
      yield* withCallbackStop

      const outcome = yield* MCP.Service.use((mcp) =>
        Effect.gen(function* () {
          yield* mcp.add("resurrect-server", {
            type: "remote",
            url: "https://example.com/mcp",
            oauth: { callbackPort: 18026 },
          })

          // The flow parks inside its startAuth; the cancel removes the
          // whole entry, and the release lets the (real provider's) dance
          // re-write the code verifier AFTER the cancel — the store upserts
          // the removed entry back to life.
          armStartGate()
          const flow = yield* mcp.authStart("resurrect-server").pipe(Effect.forkChild)
          yield* Effect.promise(() => startGate!.entered)
          yield* mcp.removeAuth("resurrect-server")
          startGate!.release()

          const result = yield* awaitWithTimeout(
            Fiber.join(flow),
            "Timed out waiting for the cancelled manual authStart",
            "5 seconds",
          )
          expect(result.authorizationUrl).toBe("")
          // The cancelled terminal re-removes the WHOLE entry — a plain
          // oauthState clear would leave the resurrected verifier (and any
          // late token refresh) behind (review finding).
          const entry = yield* McpAuth.Service.use((a) => a.get("resurrect-server")).pipe(
            Effect.provide(McpAuth.defaultLayer),
          )
          expect(entry).toBeUndefined()
          expect(McpOAuthCallback.isRunning()).toBe(false)
        }),
      )
      return outcome
    }),
  { config: { mcp: {} } },
)

mcpTest.instance(
  "a cancel landing while finishAuth's completion connect runs loses the store",
  () =>
    Effect.gen(function* () {
      yield* withCallbackStop

      const outcome = yield* MCP.Service.use((mcp) =>
        Effect.gen(function* () {
          yield* mcp.add("complete-cancel-server", {
            type: "remote",
            url: "https://example.com/mcp",
            oauth: { callbackPort: 18027 },
          })

          // A manual flow completes the browser dance; the completion's
          // create connect succeeds with the pre-cancel tokens.
          const started = yield* mcp.authStart("complete-cancel-server")
          expect(started.authorizationUrl).toContain("auth.example.com")
          connectSucceeds = true

          armStartGate()
          const completionGate = startGate!
          const flow = yield* mcp.finishAuth("complete-cancel-server", "code").pipe(Effect.forkChild)
          yield* Effect.promise(() => completionGate.entered)

          // The user cancels while the completion connect is still in
          // flight: the connection it produces must not be stored.
          yield* mcp.removeAuth("complete-cancel-server")
          completionGate.release()

          const result = yield* awaitWithTimeout(
            Fiber.join(flow),
            "Timed out waiting for the cancelled finishAuth",
            "5 seconds",
          )
          expect(result.status).toBe("failed")
          expect(result).toHaveProperty("error", "Authorization cancelled")
          // The fresh connection was closed, not stored, and the row keeps
          // its pre-flow status.
          expect(closedClients).toHaveLength(1)
          const entry = yield* McpAuth.Service.use((a) => a.get("complete-cancel-server")).pipe(
            Effect.provide(McpAuth.defaultLayer),
          )
          expect(entry).toBeUndefined()
          const st = yield* mcp.status()
          expect(st["complete-cancel-server"]?.status).toBe("needs_auth")
          expect(McpOAuthCallback.isRunning()).toBe(false)
        }),
      )
      return outcome
    }),
  { config: { mcp: {} } },
)

mcpTest.instance(
  "a cancel landing while the completion's connect re-runs the dance wipes what it resurrects",
  () =>
    Effect.gen(function* () {
      yield* withCallbackStop

      const outcome = yield* MCP.Service.use((mcp) =>
        Effect.gen(function* () {
          yield* mcp.add("complete-dance-server", {
            type: "remote",
            url: "https://example.com/mcp",
            oauth: { callbackPort: 18028 },
          })

          const started = yield* mcp.authStart("complete-dance-server")
          expect(started.authorizationUrl).toContain("auth.example.com")

          // The completion's connect re-runs the 401 dance (the cancel had
          // removed the fresh tokens): the dance re-writes the verifier and
          // re-registers a transport AFTER the cancel.
          armStartGate()
          const completionGate = startGate!
          const flow = yield* mcp.finishAuth("complete-dance-server", "code").pipe(Effect.forkChild)
          yield* Effect.promise(() => completionGate.entered)
          yield* mcp.removeAuth("complete-dance-server")
          completionGate.release()

          const result = yield* awaitWithTimeout(
            Fiber.join(flow),
            "Timed out waiting for the cancelled finishAuth",
            "5 seconds",
          )
          // The cancelled completion reports cancelled, and its terminal
          // re-removes what the late dance resurrected instead of leaving
          // the entry (and the pending transport) behind.
          expect(result.status).toBe("failed")
          expect(result).toHaveProperty("error", "Authorization cancelled")
          const entry = yield* McpAuth.Service.use((a) => a.get("complete-dance-server")).pipe(
            Effect.provide(McpAuth.defaultLayer),
          )
          expect(entry).toBeUndefined()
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

