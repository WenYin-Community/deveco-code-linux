import { describe, expect } from "bun:test"
import fs from "node:fs/promises"
import path from "node:path"
import { Context, Effect, Layer } from "effect"
import { Global } from "@opencode-ai/core/global"
import { HttpApiApp } from "../../src/server/routes/instance/httpapi/server"
import { McpPaths } from "../../src/server/routes/instance/httpapi/groups/mcp"
import { Server } from "../../src/server/server"
import { resetDatabase } from "../fixture/db"
import { TestInstance } from "../fixture/fixture"
import { testEffect } from "../lib/effect"

const context = Context.empty() as Context.Context<unknown>
const testStateLayer = Layer.effectDiscard(
  Effect.gen(function* () {
    yield* Effect.promise(() => resetDatabase())
    yield* Effect.addFinalizer(() => Effect.promise(() => resetDatabase()).pipe(Effect.ignore))
  }),
)
const it = testEffect(testStateLayer)

function app() {
  return Server.Default().app
}
type TestApp = ReturnType<typeof app>
type TestHandler = ReturnType<typeof HttpApiApp.webHandler>

const request = Effect.fnUntraced(function* (
  handler: TestHandler,
  route: string,
  directory: string,
  init?: RequestInit,
) {
  const headers = new Headers(init?.headers)
  headers.set("x-deveco-directory", directory)
  return yield* Effect.promise(() =>
    Promise.resolve(
      handler.handler(
        new Request(`http://localhost${route}`, {
          ...init,
          headers,
        }),
        context,
      ),
    ),
  )
})

const json = <A>(response: Response) => Effect.promise(() => response.json() as Promise<A>)

const readResponse = Effect.fnUntraced(function* (input: { app: TestApp; path: string; headers: HeadersInit }) {
  const response = yield* Effect.promise(() =>
    Promise.resolve(input.app.request(input.path, { method: "POST", headers: input.headers })),
  )
  return {
    status: response.status,
    body: yield* Effect.promise(() => response.text()),
  }
})

describe("mcp HttpApi", () => {
  it.instance(
    "serves status endpoint",
    () =>
      Effect.gen(function* () {
        const tmp = yield* TestInstance
        const handler = HttpApiApp.webHandler()
        const response = yield* request(handler, McpPaths.status, tmp.directory)

        expect(response.status).toBe(200)
        const body = yield* json<{ demo: { status: string } }>(response)
        expect(body.demo).toEqual({ status: "disabled" })
      }),
    {
      config: {
        mcp: {
          demo: {
            type: "local",
            command: ["echo", "demo"],
            enabled: false,
          },
        },
      },
    },
  )

  it.instance(
    "serves add, connect, and disconnect endpoints",
    () =>
      Effect.gen(function* () {
        const tmp = yield* TestInstance
        const handler = HttpApiApp.webHandler()
        const added = yield* request(handler, McpPaths.status, tmp.directory, {
          method: "POST",
          headers: { "content-type": "application/json" },
          body: JSON.stringify({
            name: "added",
            config: {
              type: "local",
              command: ["echo", "added"],
              enabled: false,
            },
          }),
        })
        expect(added.status).toBe(200)
        expect(yield* json(added)).toMatchObject({ added: { status: "disabled" } })

        const addedDisconnected = yield* request(handler, "/mcp/added/disconnect", tmp.directory, { method: "POST" })
        expect(addedDisconnected.status).toBe(200)
        expect(yield* json(addedDisconnected)).toBe(true)

        const connected = yield* request(handler, "/mcp/demo/connect", tmp.directory, { method: "POST" })
        expect(connected.status).toBe(200)
        expect(yield* json(connected)).toBe(true)

        const disconnected = yield* request(handler, "/mcp/demo/disconnect", tmp.directory, { method: "POST" })
        expect(disconnected.status).toBe(200)
        expect(yield* json(disconnected)).toBe(true)
      }),
    {
      config: {
        mcp: {
          demo: {
            type: "local",
            command: ["echo", "demo"],
            enabled: false,
          },
        },
      },
    },
  )

  it.instance(
    "serves deterministic OAuth endpoints",
    () =>
      Effect.gen(function* () {
        const tmp = yield* TestInstance
        const handler = HttpApiApp.webHandler()
        const start = yield* request(handler, "/mcp/demo/auth", tmp.directory, { method: "POST" })
        expect(start.status).toBe(400)

        const authenticate = yield* request(handler, "/mcp/demo/auth/authenticate", tmp.directory, { method: "POST" })
        expect(authenticate.status).toBe(400)

        const removed = yield* request(handler, "/mcp/demo/auth", tmp.directory, { method: "DELETE" })
        expect(removed.status).toBe(200)
        expect(yield* json(removed)).toEqual({ success: true })
      }),
    {
      config: {
        mcp: {
          demo: {
            type: "local",
            command: ["echo", "demo"],
            enabled: false,
          },
        },
      },
    },
  )

  it.instance(
    "returns unsupported OAuth error responses",
    () =>
      Effect.gen(function* () {
        const tmp = yield* TestInstance
        const dir = tmp.directory
        const headers = { "x-deveco-directory": dir }

        yield* Effect.forEach(["/mcp/demo/auth", "/mcp/demo/auth/authenticate"], (path) =>
          Effect.gen(function* () {
            const response = yield* readResponse({ app: app(), path, headers })

            expect(response).toEqual({
              status: 400,
              body: JSON.stringify({ error: "MCP server demo does not support OAuth" }),
            })
          }),
        )
      }),
    {
      config: {
        formatter: false,
        lsp: false,
        mcp: {
          demo: {
            type: "local",
            command: ["echo", "demo"],
            enabled: false,
          },
        },
      },
    },
  )

  it.instance(
    "returns typed not found errors for missing MCP servers",
    () =>
      Effect.gen(function* () {
        const tmp = yield* TestInstance
        const handler = HttpApiApp.webHandler()

        for (const input of [
          { method: "POST", route: "/mcp/missing/auth" },
          { method: "POST", route: "/mcp/missing/auth/authenticate" },
          { method: "POST", route: "/mcp/missing/auth/callback", body: JSON.stringify({ code: "code" }) },
          { method: "POST", route: "/mcp/missing/connect" },
          { method: "POST", route: "/mcp/missing/disconnect" },
        ]) {
          const response = yield* request(handler, input.route, tmp.directory, {
            method: input.method,
            headers: input.body ? { "content-type": "application/json" } : undefined,
            body: input.body,
          })

          expect(response.status).toBe(404)
          expect(yield* json(response)).toEqual({
            _tag: "McpServerNotFoundError",
            name: "missing",
            message: "MCP server not found: missing",
          })
        }

        // v1.14 removed the existence guard from DELETE auth: the retention
        // decision promises credential cleanup stays reachable after the
        // server is deleted, so removeAuth is a safe no-op for unknown names.
        const deleteAuth = yield* request(handler, "/mcp/missing/auth", tmp.directory, { method: "DELETE" })
        expect(deleteAuth.status).toBe(200)
        expect(yield* json(deleteAuth)).toEqual({ success: true })
      }),
    { config: { mcp: {} } },
  )

  it.instance(
    "put with project scope applies the entry to the runtime immediately",
    () =>
      Effect.gen(function* () {
        const tmp = yield* TestInstance
        const handler = HttpApiApp.webHandler()
        const response = yield* request(handler, McpPaths.server.replace(":name", "proj-new"), tmp.directory, {
          method: "PUT",
          headers: { "content-type": "application/json" },
          body: JSON.stringify({
            config: { type: "local", command: ["echo", "proj"], enabled: true },
            scope: "project",
          }),
        })
        expect(response.status).toBe(200)
        const body = yield* json<{ status: string }>(response)
        // The project-scope write changed the effective entry itself, so the
        // runtime applies it right away. The old flat shadow guard skipped the
        // apply and fell back to the "disabled" placeholder; the applied
        // state is "connected" under the test-suite SDK mocks and "failed"
        // against a real transport — either way, not the fallback.
        expect(body.status).not.toBe("disabled")
      }),
    { config: { mcp: {} } },
  )

  it.instance(
    "put with global scope leaves a project-shadowed client untouched",
    () =>
      Effect.gen(function* () {
        const tmp = yield* TestInstance
        const handler = HttpApiApp.webHandler()
        const globalFile = path.join(Global.Path.config, "deveco.jsonc")
        try {
          const response = yield* request(handler, McpPaths.server.replace(":name", "srv"), tmp.directory, {
            method: "PUT",
            headers: { "content-type": "application/json" },
            body: JSON.stringify({ config: { type: "local", command: ["echo", "new"], enabled: true } }),
          })
          expect(response.status).toBe(200)
          const body = yield* json<{ status: string }>(response)
          // The fixture config lands in <dir>/deveco.json — a project-layer
          // file — so "srv" is project-shadowed: the global file write went
          // through, but the folded-scheme guard keeps the shadowed client's
          // state (disabled) instead of connecting with the new config.
          expect(body.status).toBe("disabled")
        } finally {
          yield* Effect.promise(() => fs.rm(globalFile, { force: true }))
        }
      }),
    { config: { mcp: { srv: { type: "local", command: ["echo", "proj"], enabled: false } } } },
  )

  it.instance(
    "remove with project scope reconciles the runtime to the remaining global entry",
    () =>
      Effect.gen(function* () {
        const tmp = yield* TestInstance
        const handler = HttpApiApp.webHandler()
        const globalFile = path.join(Global.Path.config, "deveco.json")
        try {
          yield* Effect.promise(() =>
            fs.writeFile(
              globalFile,
              JSON.stringify({ mcp: { gs: { type: "local", command: ["echo", "global"], enabled: true } } }),
            ),
          )
          const removed = yield* request(
            handler,
            `${McpPaths.server.replace(":name", "gs")}?scope=project`,
            tmp.directory,
            { method: "DELETE" },
          )
          expect(removed.status).toBe(200)
          expect(yield* json(removed)).toBe(true)

          // The project copy is gone …
          const projectFile = JSON.parse(
            yield* Effect.promise(() => fs.readFile(path.join(tmp.directory, "deveco.json"), "utf-8")),
          )
          expect(projectFile.mcp?.gs).toBeUndefined()
          // … and the runtime reconciled to the remaining global entry: it
          // re-applied the global config (connected under the test-suite SDK
          // mocks, failed against a real transport) instead of dropping the
          // server entirely — the old code cleared the runtime state and
          // status() degraded to the "disabled" placeholder.
          const status = yield* request(handler, McpPaths.status, tmp.directory)
          const body = yield* json<Record<string, { status: string }>>(status)
          expect(body.gs.status).not.toBe("disabled")
        } finally {
          yield* Effect.promise(() => fs.rm(globalFile, { force: true }))
        }
      }),
    { config: { mcp: { gs: { type: "local", command: ["echo", "proj"], enabled: true } } } },
  )

  it.instance(
    "serves detail with merged config, scope, and masked secrets",
    () =>
      Effect.gen(function* () {
        const tmp = yield* TestInstance
        const handler = HttpApiApp.webHandler()
        const response = yield* request(handler, McpPaths.detail, tmp.directory)

        expect(response.status).toBe(200)
        const body = yield* json<{
          servers: Record<string, { scope: string; overridden: boolean; config: Record<string, unknown>; status?: { status: string } }>
        }>(response)
        // The fixture config lands in <dir>/deveco.json — a project-layer file.
        expect(body.servers.demo.scope).toBe("project")
        expect(body.servers.demo.overridden).toBe(false)
        // Key-named sensitive values are masked; the plugin un-masks via reveal.
        expect(body.servers.demo.config.environment).toEqual({ MY_TOKEN: "****" })
        expect(body.servers.demo.status).toEqual({ status: "disabled" })
      }),
    {
      config: {
        mcp: {
          demo: {
            type: "local",
            command: ["echo", "demo"],
            enabled: false,
            environment: { MY_TOKEN: "secret-value" },
          },
        },
      },
    },
  )

  it.instance(
    "serves the tools list shape and 404 for unknown names",
    () =>
      Effect.gen(function* () {
        const tmp = yield* TestInstance
        const handler = HttpApiApp.webHandler()

        const missing = yield* request(handler, McpPaths.tools.replace(":name", "never"), tmp.directory)
        expect(missing.status).toBe(404)

        const response = yield* request(handler, McpPaths.tools.replace(":name", "demo"), tmp.directory)
        expect(response.status).toBe(200)
        const body = yield* json<{ name: string; status: { status: string }; tools: unknown[]; total: number }>(response)
        // "Empty while not connected": the disabled server never listed tools.
        expect(body.name).toBe("demo")
        expect(body.status).toEqual({ status: "disabled" })
        expect(body.tools).toEqual([])
        expect(body.total).toBe(0)
      }),
    { config: { mcp: { demo: { type: "local", command: ["echo", "demo"], enabled: false } } } },
  )

  it.instance(
    "flips enablement on a global file entry and reports the runtime status",
    () =>
      Effect.gen(function* () {
        const tmp = yield* TestInstance
        const handler = HttpApiApp.webHandler()
        const globalFile = path.join(Global.Path.config, "deveco.json")
        try {
          yield* Effect.promise(() =>
            fs.writeFile(
              globalFile,
              JSON.stringify({ mcp: { gs: { type: "local", command: ["echo", "gs"], enabled: false } } }),
            ),
          )

          const missing = yield* request(handler, McpPaths.enabled.replace(":name", "ghost"), tmp.directory, {
            method: "PUT",
            headers: { "content-type": "application/json" },
            body: JSON.stringify({ enabled: true }),
          })
          expect(missing.status).toBe(404)

          const response = yield* request(handler, McpPaths.enabled.replace(":name", "gs"), tmp.directory, {
            method: "PUT",
            headers: { "content-type": "application/json" },
            body: JSON.stringify({ enabled: true }),
          })
          expect(response.status).toBe(200)
          const body = yield* json<{ status: string }>(response)
          // Applied to the runtime: "connected" under the test-suite SDK mocks,
          // "failed" against a real transport — either way, not the fallback.
          expect(body.status).not.toBe("disabled")
          const entry = JSON.parse(yield* Effect.promise(() => fs.readFile(globalFile, "utf-8")))
          expect(entry.mcp.gs.enabled).toBe(true)
        } finally {
          yield* Effect.promise(() => fs.rm(globalFile, { force: true }))
        }
      }),
  )

  it.instance(
    "concurrent put and delete converge to a consistent state",
    () =>
      Effect.gen(function* () {
        const tmp = yield* TestInstance
        const handler = HttpApiApp.webHandler()
        const config = { type: "local", command: ["echo", "race"], enabled: true }
        try {
          // Effect.all defaults to sequential execution — the requests must
          // actually overlap for this test to have discriminative power
          // against the unsynchronized window.
          yield* Effect.all(
            [
              request(handler, McpPaths.server.replace(":name", "race"), tmp.directory, {
                method: "PUT",
                headers: { "content-type": "application/json" },
                body: JSON.stringify({ config }),
              }),
              request(handler, McpPaths.server.replace(":name", "race"), tmp.directory, { method: "DELETE" }),
            ],
            { concurrency: "unbounded" },
          )

          const detail = yield* request(handler, McpPaths.detail, tmp.directory)
          const detailBody = yield* json<{ servers: Record<string, unknown> }>(detail)
          const status = yield* request(handler, McpPaths.status, tmp.directory)
          const statusBody = yield* json<Record<string, unknown>>(status)
          // Whatever the interleaving, the runtime must agree with the files:
          // the management sequence serializes per (instance, name), so the
          // runtime can never end up applying an older write than the one
          // that last landed on disk (review finding).
          expect("race" in detailBody.servers).toBe("race" in statusBody)
        } finally {
          yield* Effect.promise(() => fs.rm(path.join(Global.Path.config, "deveco.jsonc"), { force: true }))
        }
      }),
  )

  it.instance(
    "concurrent global and project puts with the same config both land in their files",
    () =>
      Effect.gen(function* () {
        const tmp = yield* TestInstance
        const handler = HttpApiApp.webHandler()
        const config = { type: "local", command: ["echo", "both"], enabled: true }
        const globalFile = path.join(Global.Path.config, "deveco.jsonc")
        try {
          // The requests must actually overlap: with sequential execution the
          // first flight settles before the second arrives and the join bug
          // becomes invisible.
          yield* Effect.all(
            [
              request(handler, McpPaths.server.replace(":name", "both"), tmp.directory, {
                method: "PUT",
                headers: { "content-type": "application/json" },
                body: JSON.stringify({ config, scope: "global" }),
              }),
              request(handler, McpPaths.server.replace(":name", "both"), tmp.directory, {
                method: "PUT",
                headers: { "content-type": "application/json" },
                body: JSON.stringify({ config, scope: "project" }),
              }),
            ],
            { concurrency: "unbounded" },
          )

          const globalEntry = JSON.parse(yield* Effect.promise(() => fs.readFile(globalFile, "utf-8")))
          expect(globalEntry.mcp.both).toEqual(config)
          // The merged view proves both copies exist: a project-level
          // same-name entry marks the global row overridden. A same-payload
          // join (the old bug) skipped one scope's file write while still
          // reporting success.
          const detail = yield* request(handler, McpPaths.detail, tmp.directory)
          const body = yield* json<{ servers: Record<string, { scope: string; overridden: boolean }> }>(detail)
          expect(body.servers.both.scope).toBe("global")
          expect(body.servers.both.overridden).toBe(true)
        } finally {
          yield* Effect.promise(() => fs.rm(globalFile, { force: true }))
        }
      }),
  )

  it.instance(
    "concurrent puts with different configs keep the files and runtime in agreement",
    () =>
      Effect.gen(function* () {
        const tmp = yield* TestInstance
        const handler = HttpApiApp.webHandler()
        const globalFile = path.join(Global.Path.config, "deveco.jsonc")
        try {
          // Overlapping requests: the serialized management sequence must keep
          // the runtime serving the winner's config under real contention.
          yield* Effect.all(
            [
              request(handler, McpPaths.server.replace(":name", "flags"), tmp.directory, {
                method: "PUT",
                headers: { "content-type": "application/json" },
                body: JSON.stringify({ config: { type: "local", command: ["echo", "on"], enabled: true } }),
              }),
              request(handler, McpPaths.server.replace(":name", "flags"), tmp.directory, {
                method: "PUT",
                headers: { "content-type": "application/json" },
                body: JSON.stringify({ config: { type: "local", command: ["echo", "off"], enabled: false } }),
              }),
            ],
            { concurrency: "unbounded" },
          )

          const detail = yield* request(handler, McpPaths.detail, tmp.directory)
          const detailBody = yield* json<{ servers: Record<string, { config: { enabled?: boolean } }> }>(detail)
          const status = yield* request(handler, McpPaths.status, tmp.directory)
          const statusBody = yield* json<Record<string, { status: string }>>(status)
          // Config consistency, not just presence: whichever write won, the
          // runtime serves exactly what the files say — an enabled entry never
          // reports disabled and vice versa (an unsynchronized window would
          // leave the runtime applying the loser's config).
          expect(detailBody.servers.flags.config.enabled).toBe(statusBody.flags.status !== "disabled")
        } finally {
          yield* Effect.promise(() => fs.rm(globalFile, { force: true }))
        }
      }),
  )
})
