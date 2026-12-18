import { afterEach, describe, expect } from "bun:test"
import path from "path"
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

afterEach(async () => {
  await disposeAllInstances()
  await resetDatabase()
})

describe("instance refresh-config HttpApi", () => {
  it.live(
    "refreshes config caches without disposing the instance",
    () =>
      Effect.gen(function* () {
        const tmp = yield* tmpdirEffect({ config: { formatter: false, lsp: false } })
        const directory = tmp.path
        const headers = { "x-deveco-directory": directory }

        // Load the instance (and its config state) before changing the file.
        const initial = yield* call("/config", { headers })
        expect(initial.status).toBe(200)

        // Change the instance config on disk, then refresh through the light
        // endpoint instead of disposing the instance: the next read must
        // reflect the change and no disposal event may fire.
        yield* Effect.promise(() =>
          Bun.write(
            path.join(directory, "deveco.json"),
            JSON.stringify({
              $schema: "https://opencode.ai/config.json",
              formatter: false,
              lsp: false,
              username: "refresh-config-user",
            }),
          ),
        )
        const refreshed = yield* call("/instance/refresh-config", { method: "POST", headers })
        expect(refreshed.status).toBe(200)

        const after = yield* call("/config", { headers })
        expect(after.status).toBe(200)
        expect(yield* Effect.promise(() => after.json())).toMatchObject({ username: "refresh-config-user" })
        expect(yield* noDisposeWithin(directory, 500)).toBe("no-dispose")
      }),
    30_000,
  )

  it.live(
    "refresh-config is idempotent and repeatable while an instance is live",
    () =>
      Effect.gen(function* () {
        const tmp = yield* tmpdirEffect({ config: { formatter: false, lsp: false } })
        const directory = tmp.path
        const headers = { "x-deveco-directory": directory }
        expect((yield* call("/config", { headers })).status).toBe(200)

        for (let i = 0; i < 2; i++) {
          const response = yield* call("/instance/refresh-config", { method: "POST", headers })
          expect(response.status).toBe(200)
        }

        expect((yield* call("/config", { headers })).status).toBe(200)
        expect(yield* noDisposeWithin(directory, 500)).toBe("no-dispose")
      }),
    30_000,
  )

  // Control for the two assertions above: the full dispose still emits
  // server.instance.disposed, so the "no-dispose" expectations cannot pass
  // merely because the event listener is broken.
  it.live(
    "still emits server.instance.disposed for a full dispose",
    () =>
      Effect.gen(function* () {
        const tmp = yield* tmpdirEffect({ config: { formatter: false, lsp: false } })
        const directory = tmp.path
        const headers = { "x-deveco-directory": directory }
        expect((yield* call("/config", { headers })).status).toBe(200)

        const disposed = yield* waitDisposed(directory).pipe(Effect.forkScoped({ startImmediately: true }))
        const response = yield* call("/instance/dispose", { method: "POST", headers })
        expect(response.status).toBe(200)
        yield* Fiber.join(disposed)
      }),
    30_000,
  )
})
