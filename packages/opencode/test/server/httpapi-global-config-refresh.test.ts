import { Global } from "@opencode-ai/core/global"
import { afterEach, describe, expect } from "bun:test"
import { Effect, Fiber } from "effect"
import { Server } from "../../src/server/server"
import { resetDatabase } from "../fixture/db"
import { disposeAllInstances, tmpdir } from "../fixture/fixture"
import { it } from "../lib/effect"
import { waitGlobalBusEvent } from "./global-bus"

function app() {
  return Server.Default().app
}

const call = (path: string, init?: RequestInit) => Effect.promise(() => Promise.resolve(app().request(path, init)))

function waitDisposed(directory: string) {
  return waitGlobalBusEvent({
    message: "timed out waiting for instance disposal",
    predicate: (event) => event.payload.type === "server.instance.disposed" && event.directory === directory,
  })
}

// The provider-domain refresh runs detached (bridge.fork), so a read issued
// right after the response races the invalidation; waiting for config.updated
// makes the read-after-write assertions deterministic.
function waitConfigRefreshed(directory: string) {
  return waitGlobalBusEvent({
    message: "timed out waiting for the config refresh",
    predicate: (event) => event.payload.type === "config.updated" && event.directory === directory,
  })
}

// A refresh must not dispose the instance; prove the absence by giving the
// (unwanted) disposed event a short window before checking.
const noDisposeWithin = (directory: string, ms: number) =>
  Effect.race(
    waitDisposed(directory).pipe(Effect.map(() => "disposed" as const)),
    Effect.sleep(ms).pipe(Effect.map(() => "no-dispose" as const)),
  )

const tmpdirEffect = (options: Parameters<typeof tmpdir>[0]) =>
  Effect.acquireRelease(
    Effect.promise(() => tmpdir(options)),
    (tmp) => Effect.promise(() => tmp[Symbol.asyncDispose]()),
  )

// PATCH /global/config writes the shared global config file; point it at an
// isolated temp dir so these tests only ever read what they wrote.
const withIsolatedGlobalConfig = Effect.gen(function* () {
  const global = yield* Effect.acquireRelease(
    Effect.promise(() => tmpdir()),
    (tmp) => Effect.promise(() => tmp[Symbol.asyncDispose]()),
  )
  const previous = Global.Path.config
  Global.Path.config = global.path
  yield* Effect.addFinalizer(() =>
    Effect.sync(() => {
      Global.Path.config = previous
    }),
  )
})

afterEach(async () => {
  await disposeAllInstances()
  await resetDatabase()
})

describe("global config refresh-vs-dispose HttpApi", () => {
  // A patch confined to the provider domain must take the light refresh path:
  // the loaded instance re-reads the global config (the patched provider
  // becomes visible through it) and no disposal event may fire.
  it.live(
    "a provider-domain patch refreshes instances without disposing them",
    () =>
      Effect.gen(function* () {
        const project = yield* tmpdirEffect({ config: { formatter: false, lsp: false } })
        const directory = project.path
        const headers = { "x-deveco-directory": directory }
        yield* withIsolatedGlobalConfig

        // Boot the instance (and its config state) before the patch.
        expect((yield* call("/config", { headers })).status).toBe(200)

        const refreshed = yield* waitConfigRefreshed(directory).pipe(Effect.forkScoped({ startImmediately: true }))
        const response = yield* call("/global/config", {
          method: "PATCH",
          headers: { "content-type": "application/json" },
          body: JSON.stringify({
            provider: {
              "test-refresh-provider": {
                name: "Test Refresh",
                npm: "@ai-sdk/openai-compatible",
                models: { "refresh-model": { name: "Refresh Model" } },
                options: { apiKey: "test-key", baseURL: "http://localhost:1/v1" },
              },
            },
          }),
        })
        expect(response.status).toBe(200)
        yield* Fiber.join(refreshed)

        const after = yield* call("/config", { headers })
        expect(after.status).toBe(200)
        const info = (yield* Effect.promise(() => after.json())) as {
          provider?: Record<string, { models?: Record<string, { name?: string }> }>
        }
        expect(info.provider?.["test-refresh-provider"]?.models?.["refresh-model"]?.name).toBe("Refresh Model")
        expect(yield* noDisposeWithin(directory, 500)).toBe("no-dispose")
      }),
    30_000,
  )

  // Control for the boundary above: a patch carrying any key outside the
  // provider domain flips the same route onto the full-dispose path, so the
  // refresh decision cannot silently widen to keys with non-config consumers.
  it.live(
    "a patch with keys outside the provider domain disposes instances",
    () =>
      Effect.gen(function* () {
        const project = yield* tmpdirEffect({ config: { formatter: false, lsp: false } })
        const directory = project.path
        const headers = { "x-deveco-directory": directory }
        yield* withIsolatedGlobalConfig

        expect((yield* call("/config", { headers })).status).toBe(200)

        const disposed = yield* waitDisposed(directory).pipe(Effect.forkScoped({ startImmediately: true }))
        const response = yield* call("/global/config", {
          method: "PATCH",
          headers: { "content-type": "application/json" },
          body: JSON.stringify({
            provider: {
              "test-dispose-provider": {
                name: "Test Dispose",
                npm: "@ai-sdk/openai-compatible",
                models: { "dispose-model": { name: "Dispose Model" } },
                options: { apiKey: "test-key", baseURL: "http://localhost:1/v1" },
              },
            },
            username: "dispose-path-user",
          }),
        })
        expect(response.status).toBe(200)
        yield* Fiber.join(disposed)
      }),
    30_000,
  )
})
