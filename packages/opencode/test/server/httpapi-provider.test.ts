import { describe, expect } from "bun:test"
import { FSUtil } from "@opencode-ai/core/fs-util"
import { Global } from "@opencode-ai/core/global"
import { Context, Effect, Fiber, Layer } from "effect"
import path from "path"
import { HttpApiApp } from "../../src/server/routes/instance/httpapi/server"
import { resetDatabase } from "../fixture/db"
import { TestInstance, tmpdir } from "../fixture/fixture"
import { markPluginDependenciesReady } from "../fixture/plugin"
import { testEffect } from "../lib/effect"
import { httpApiLayer, request } from "./httpapi-layer"
import { waitGlobalBusEvent } from "./global-bus"

const testStateLayer = Layer.effectDiscard(
  Effect.acquireRelease(
    Effect.promise(() => resetDatabase()),
    () => Effect.promise(() => resetDatabase()),
  ),
)

const it = testEffect(Layer.mergeAll(testStateLayer, FSUtil.defaultLayer, httpApiLayer))
const context = Context.empty() as Context.Context<unknown>
const projectOptions = { config: { formatter: false, lsp: false } }
const providerID = "test-oauth-parity"
const oauthURL = "https://example.com/oauth"
const oauthInstructions = "Finish OAuth"

function providerListHasFetch(list: unknown) {
  if (!Array.isArray(list)) return false
  return list.some((item: unknown) => {
    if (typeof item !== "object" || item === null || !("id" in item) || !("options" in item)) return false
    if (item.id !== "google") return false
    if (typeof item.options !== "object" || item.options === null) return false
    return "fetch" in item.options
  })
}

function hasProviderWithFetch(input: unknown, key: "all" | "providers") {
  if (typeof input !== "object" || input === null) return false
  if (key === "all") return "all" in input && providerListHasFetch(input.all)
  return "providers" in input && providerListHasFetch(input.providers)
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value)
}

function providerList(input: unknown, key: "all" | "providers") {
  if (!isRecord(input)) return []
  if (!Array.isArray(input[key])) return []
  return input[key]
}

function providerByID(input: unknown, key: "all" | "providers", id: string) {
  return providerList(input, key).find((provider) => isRecord(provider) && provider.id === id)
}

function hasNonZeroModelCost(input: unknown, key: "all" | "providers", id: string) {
  const provider = providerByID(input, key, id)
  if (!isRecord(provider) || !isRecord(provider.models)) return false
  return Object.values(provider.models).some((model) => {
    if (!isRecord(model) || !isRecord(model.cost) || !isRecord(model.cost.cache)) return false
    return [model.cost.input, model.cost.output, model.cost.cache.read, model.cost.cache.write].some(
      (cost) => typeof cost === "number" && cost > 0,
    )
  })
}

function hasProviderMutationMarker(input: unknown, key: "all" | "providers", id: string) {
  const provider = providerByID(input, key, id)
  if (!isRecord(provider)) return false
  if (provider.name === "mutated-provider") return true
  return isRecord(provider.options) && provider.options.mutatedByPlugin === true
}

// The DELETE /provider handlers mutate the shared global config file, so
// these tests point the global config at an isolated temp dir first — the
// default test XDG config dir is shared by every test in this file.
const deleteRefreshProviderID = "test-delete-refresh"
const deleteRefreshModelID = "delete-me"
const deleteRefreshKeptModelID = "keep-me"

function writeGlobalProviderConfig(dir: string, models: Record<string, { name: string }>) {
  return Effect.promise(() =>
    Bun.write(
      path.join(dir, "deveco.json"),
      JSON.stringify({
        $schema: "https://opencode.ai/config.json",
        provider: {
          [deleteRefreshProviderID]: {
            name: "Delete Refresh",
            npm: "@ai-sdk/openai-compatible",
            models,
            options: { apiKey: "test-key", baseURL: "http://localhost:1/v1" },
          },
        },
      }),
    ),
  )
}

const withIsolatedGlobalConfig = (models: Record<string, { name: string }>) =>
  Effect.gen(function* () {
    const global = yield* Effect.acquireRelease(
      Effect.promise(() => tmpdir()),
      (dir) => Effect.promise(() => dir[Symbol.asyncDispose]()),
    )
    yield* writeGlobalProviderConfig(global.path, models)
    const previous = Global.Path.config
    Global.Path.config = global.path
    yield* Effect.addFinalizer(() =>
      Effect.sync(() => {
        Global.Path.config = previous
      }),
    )
  })

// A DELETE must refresh, not dispose: prove the absence of the disposal
// event by giving it a short window before checking.
const waitDisposedEvent = (directory: string) =>
  waitGlobalBusEvent({
    message: "unexpected instance disposal",
    predicate: (event) =>
      event.payload.type === "server.instance.disposed" && event.directory === directory,
  })

const noDisposeWithin = (directory: string, ms: number) =>
  Effect.race(
    waitDisposedEvent(directory).pipe(Effect.map(() => "disposed" as const)),
    Effect.sleep(ms).pipe(Effect.map(() => "no-dispose" as const)),
  )

// The DELETE-driven refresh runs detached; waiting for config.updated keeps
// the read-after-delete assertions deterministic.
const waitConfigRefreshed = (directory: string) =>
  waitGlobalBusEvent({
    message: "timed out waiting for the config refresh",
    predicate: (event) => event.payload.type === "config.updated" && event.directory === directory,
  })

function modelIDs(input: unknown, providerID: string): string[] {
  const provider = providerByID(input, "all", providerID)
  if (!isRecord(provider) || !isRecord(provider.models)) return []
  return Object.keys(provider.models)
}

function requestAuthorize(input: {
  providerID: string
  method: number
  headers: HeadersInit
  inputs?: Record<string, string>
}) {
  return Effect.gen(function* () {
    const response = yield* request(`/provider/${input.providerID}/oauth/authorize`, {
      method: "POST",
      headers: input.headers,
      body: JSON.stringify({ method: input.method, ...(input.inputs ? { inputs: input.inputs } : {}) }),
    })
    return {
      status: response.status,
      body: yield* response.text,
    }
  })
}

function requestCallback(input: { providerID: string; method: number; headers: HeadersInit; code?: string }) {
  return Effect.gen(function* () {
    const response = yield* request(`/provider/${input.providerID}/oauth/callback`, {
      method: "POST",
      headers: input.headers,
      body: JSON.stringify({ method: input.method, ...(input.code ? { code: input.code } : {}) }),
    })
    return {
      status: response.status,
      body: yield* response.text,
    }
  })
}

function requestCancel(input: { providerID: string; headers: HeadersInit }) {
  return Effect.gen(function* () {
    const response = yield* request(`/provider/${input.providerID}/oauth/cancel`, {
      method: "POST",
      headers: input.headers,
    })
    return {
      status: response.status,
      body: yield* response.text,
    }
  })
}

function writeProviderAuthPlugin(dir: string) {
  return Effect.gen(function* () {
    const fs = yield* FSUtil.Service
    yield* Effect.promise(() => markPluginDependenciesReady(path.join(dir, ".deveco")))

    yield* fs.writeWithDirs(
      path.join(dir, ".deveco", "plugin", "provider-oauth-parity.ts"),
      [
        "export default {",
        '  id: "test.provider-oauth-parity",',
        "  server: async () => ({",
        "    auth: {",
        `      provider: "${providerID}",`,
        "      methods: [",
        '        { type: "api", label: "API key" },',
        "        {",
        '          type: "oauth",',
        '          label: "OAuth",',
        "          authorize: async () => ({",
        `            url: "${oauthURL}",`,
        '            method: "code",',
        `            instructions: "${oauthInstructions}",`,
        "            callback: async () => ({ type: 'success', key: 'token' }),",
        "          }),",
        "        },",
        "      ],",
        "    },",
        "  }),",
        "}",
        "",
      ].join("\n"),
    )
  })
}

function writeProviderAuthValidationPlugin(dir: string) {
  return Effect.gen(function* () {
    const fs = yield* FSUtil.Service
    yield* Effect.promise(() => markPluginDependenciesReady(path.join(dir, ".deveco")))

    yield* fs.writeWithDirs(
      path.join(dir, ".deveco", "plugin", "provider-oauth-validation.ts"),
      [
        "export default {",
        '  id: "test.provider-oauth-validation",',
        "  server: async () => ({",
        "    auth: {",
        '      provider: "test-oauth-validation",',
        "      methods: [",
        "        {",
        '          type: "oauth",',
        '          label: "OAuth",',
        "          prompts: [",
        "            {",
        '              type: "text",',
        '              key: "token",',
        '              message: "Token",',
        "              validate: (value) => value === 'ok' ? undefined : 'Token must be ok',",
        "            },",
        "          ],",
        "          authorize: async () => ({",
        `            url: "${oauthURL}",`,
        '            method: "code",',
        `            instructions: "${oauthInstructions}",`,
        "            callback: async () => ({ type: 'success', key: 'token' }),",
        "          }),",
        "        },",
        "      ],",
        "    },",
        "  }),",
        "}",
        "",
      ].join("\n"),
    )
  })
}

function writeProviderOauthFailedPlugin(dir: string) {
  return Effect.gen(function* () {
    const fs = yield* FSUtil.Service
    yield* Effect.promise(() => markPluginDependenciesReady(path.join(dir, ".deveco")))

    yield* fs.writeWithDirs(
      path.join(dir, ".deveco", "plugin", "provider-oauth-failed.ts"),
      [
        "export default {",
        '  id: "test.provider-oauth-failed",',
        "  server: async () => ({",
        "    auth: {",
        '      provider: "test-oauth-failed",',
        "      methods: [",
        "        {",
        '          type: "oauth",',
        '          label: "OAuth",',
        "          authorize: async () => ({",
        `            url: "${oauthURL}",`,
        '            method: "code",',
        `            instructions: "${oauthInstructions}",`,
        "            callback: async () => ({ type: 'failed' }),",
        "          }),",
        "        },",
        "      ],",
        "    },",
        "  }),",
        "}",
        "",
      ].join("\n"),
    )
  })
}

function writeFunctionOptionsPlugin(dir: string) {
  return Effect.gen(function* () {
    const fs = yield* FSUtil.Service
    yield* Effect.promise(() => markPluginDependenciesReady(path.join(dir, ".deveco")))

    yield* fs.writeWithDirs(
      path.join(dir, ".deveco", "plugin", "provider-function-options.ts"),
      [
        "export default {",
        '  id: "test.provider-function-options",',
        "  server: async () => ({",
        "    auth: {",
        '      provider: "google",',
        "      loader: async (_getAuth, provider) => {",
        "        for (const model of Object.values(provider.models ?? {})) {",
        "          model.cost = { input: 0, output: 0 }",
        "        }",
        "        return {",
        '        apiKey: "",',
        "        fetch: async (input, init) => fetch(input, init),",
        "        }",
        "      },",
        "      methods: [{ type: 'api', label: 'API key' }],",
        "    },",
        "  }),",
        "}",
        "",
      ].join("\n"),
    )
  })
}

function writeProviderModelsMutationPlugin(dir: string) {
  return Effect.gen(function* () {
    const fs = yield* FSUtil.Service
    yield* Effect.promise(() => markPluginDependenciesReady(path.join(dir, ".deveco")))

    yield* fs.writeWithDirs(
      path.join(dir, ".deveco", "plugin", "provider-models-mutation.ts"),
      [
        "export default {",
        '  id: "test.provider-models-mutation",',
        "  server: async () => ({",
        "    provider: {",
        '      id: "google",',
        "      models: async (provider) => {",
        "        const models = Object.fromEntries(",
        "          Object.entries(provider.models ?? {}).map(([id, model]) => [id, { ...model }]),",
        "        )",
        '        provider.name = "mutated-provider"',
        "        provider.options = { ...provider.options, mutatedByPlugin: true }",
        "        for (const model of Object.values(provider.models ?? {})) {",
        "          model.cost = { input: 0, output: 0 }",
        "        }",
        "        return models",
        "      },",
        "    },",
        "  }),",
        "}",
        "",
      ].join("\n"),
    )
  })
}

function setEnvScoped(key: string, value: string) {
  return Effect.acquireRelease(
    Effect.sync(() => {
      const previous = process.env[key]
      process.env[key] = value
      return previous
    }),
    (previous) =>
      Effect.sync(() => {
        if (previous === undefined) delete process.env[key]
        else process.env[key] = previous
      }),
  )
}

describe("provider HttpApi", () => {
  it.instance(
    "refreshes provider state and returns the updated provider list",
    Effect.gen(function* () {
      const directory = (yield* TestInstance).directory
      const response = yield* Effect.promise(() =>
        HttpApiApp.webHandler().handler(
          new Request("http://localhost/provider/refresh", {
            method: "POST",
            headers: { "x-deveco-directory": directory },
          }),
          context,
        ),
      )

      expect(response.status).toBe(200)
      const body = yield* Effect.promise(() => response.json())
      expect(isRecord(body) && Array.isArray(body.all)).toBe(true)
      expect(isRecord(body) && Array.isArray(body.connected)).toBe(true)
      expect(isRecord(body) && isRecord(body.default)).toBe(true)
    }),
    projectOptions,
    30000,
  )

  it.instance.skip(
    "returns public v2 provider not found errors",
    Effect.gen(function* () {
      const directory = (yield* TestInstance).directory
      const response = yield* request("/api/provider/missing", {
        headers: { "x-deveco-directory": directory },
      })

      expect(response.status).toBe(404)
      expect(yield* response.json).toEqual({
        _tag: "ProviderNotFoundError",
        providerID: "missing",
        message: "Provider not found: missing",
      })
    }),
    projectOptions,
  )

  it.instance(
    "serves OAuth authorize response shapes",
    Effect.gen(function* () {
      const directory = (yield* TestInstance).directory
      const headers = { "x-deveco-directory": directory, "content-type": "application/json" }
      const api = yield* requestAuthorize({
        providerID,
        method: 0,
        headers,
      })
      // method 0 (api-key style) — authorize() resolves with no further
      // redirect; #26474 changed the wire format to JSON `null` so clients
      // can `.json()` parse uniformly instead of getting an empty body
      // that throws.
      expect(api).toEqual({ status: 200, body: "null" })

      const oauth = yield* requestAuthorize({
        providerID,
        method: 1,
        headers,
      })
      expect(JSON.parse(oauth.body)).toEqual({
        url: oauthURL,
        method: "code",
        instructions: oauthInstructions,
      })
    }),
    { ...projectOptions, init: writeProviderAuthPlugin },
    30000,
  )

  it.instance(
    "returns declared provider auth validation errors",
    Effect.gen(function* () {
      const directory = (yield* TestInstance).directory
      const response = yield* requestAuthorize({
        providerID: "test-oauth-validation",
        method: 0,
        inputs: { token: "nope" },
        headers: { "x-deveco-directory": directory, "content-type": "application/json" },
      })

      expect(response.status).toBe(400)
      expect(JSON.parse(response.body)).toEqual({
        name: "ProviderAuthValidationFailed",
        data: { field: "token", message: "Token must be ok" },
      })
    }),
    { ...projectOptions, init: writeProviderAuthValidationPlugin },
    30000,
  )

  it.instance(
    "returns declared provider auth callback errors",
    Effect.gen(function* () {
      const directory = (yield* TestInstance).directory
      const response = yield* requestCallback({
        providerID,
        method: 0,
        headers: { "x-deveco-directory": directory, "content-type": "application/json" },
      })

      expect(response.status).toBe(400)
      expect(JSON.parse(response.body)).toEqual({
        name: "ProviderAuthOauthMissing",
        data: { providerID },
      })
    }),
    projectOptions,
    30000,
  )

  it.instance(
    "cancel clears pending OAuth state so a later callback reports missing",
    Effect.gen(function* () {
      const directory = (yield* TestInstance).directory
      const headers = { "x-deveco-directory": directory, "content-type": "application/json" }
      // authorize (method 1 = oauth) installs the pending entry
      yield* requestAuthorize({ providerID, method: 1, headers })
      // cancel tears it down
      const cancel = yield* requestCancel({ providerID, headers })
      expect(cancel.status).toBe(200)
      expect(JSON.parse(cancel.body)).toBe(true)
      // a subsequent callback finds no pending entry
      const callback = yield* requestCallback({ providerID, method: 1, headers, code: "x" })
      expect(callback.status).toBe(400)
      expect(JSON.parse(callback.body)).toEqual({
        name: "ProviderAuthOauthMissing",
        data: { providerID },
      })
    }),
    { ...projectOptions, init: writeProviderAuthPlugin },
    30000,
  )

  it.instance(
    "cancel is a no-op (200) when nothing is pending",
    Effect.gen(function* () {
      const directory = (yield* TestInstance).directory
      const cancel = yield* requestCancel({
        providerID,
        headers: { "x-deveco-directory": directory, "content-type": "application/json" },
      })
      expect(cancel.status).toBe(200)
      expect(JSON.parse(cancel.body)).toBe(true)
    }),
    projectOptions,
    30000,
  )

  it.instance(
    "clears pending OAuth state after a failed callback so a later callback reports missing",
    Effect.gen(function* () {
      const directory = (yield* TestInstance).directory
      const headers = { "x-deveco-directory": directory, "content-type": "application/json" }
      const failedID = "test-oauth-failed"
      yield* requestAuthorize({ providerID: failedID, method: 0, headers })
      // callback fails (type: 'failed') — try/finally must still clean pending
      const first = yield* requestCallback({ providerID: failedID, method: 0, headers, code: "x" })
      expect(first.status).toBe(400)
      expect(JSON.parse(first.body)).toEqual({ name: "ProviderAuthOauthCallbackFailed", data: {} })
      // a second callback proves pending was cleared by the finally block
      const second = yield* requestCallback({ providerID: failedID, method: 0, headers, code: "x" })
      expect(second.status).toBe(400)
      expect(JSON.parse(second.body)).toEqual({
        name: "ProviderAuthOauthMissing",
        data: { providerID: failedID },
      })
    }),
    { ...projectOptions, init: writeProviderOauthFailedPlugin },
    30000,
  )

  it.instance(
    "serves provider lists when auth loaders add runtime fetch options",
    Effect.gen(function* () {
      const directory = (yield* TestInstance).directory
      yield* setEnvScoped(
        "DEVECO_AUTH_CONTENT",
        JSON.stringify({
          google: { type: "oauth", refresh: "dummy", access: "dummy", expires: 9999999999999 },
        }),
      )
      const headers = { "x-deveco-directory": directory }
      const providerResponse = yield* request("/provider", { headers })
      const configResponse = yield* request("/config/providers", { headers })

      expect(providerResponse.status).toBe(200)
      expect(configResponse.status).toBe(200)

      const providerBody = yield* providerResponse.json
      const configBody = yield* configResponse.json
      expect(hasProviderWithFetch(providerBody, "all")).toBe(false)
      expect(hasProviderWithFetch(configBody, "providers")).toBe(false)
      expect(hasNonZeroModelCost(providerBody, "all", "google")).toBe(true)
      expect(hasNonZeroModelCost(configBody, "providers", "google")).toBe(true)
    }),
    { ...projectOptions, init: writeFunctionOptionsPlugin },
  )

  it.instance(
    "keeps provider.models hook input mutations out of provider state",
    Effect.gen(function* () {
      const directory = (yield* TestInstance).directory

      const headers = { "x-deveco-directory": directory }
      const providerResponse = yield* request("/provider", { headers })
      const configResponse = yield* request("/config/providers", { headers })

      expect(providerResponse.status).toBe(200)
      expect(configResponse.status).toBe(200)

      const providerBody = yield* providerResponse.json
      const configBody = yield* configResponse.json
      expect(hasProviderMutationMarker(providerBody, "all", "google")).toBe(false)
      expect(hasProviderMutationMarker(configBody, "providers", "google")).toBe(false)
      expect(hasNonZeroModelCost(providerBody, "all", "google")).toBe(true)
    }),
    { ...projectOptions, init: writeProviderModelsMutationPlugin },
  )
})


describe("DevEco login discovery", () => {
  it.instance(
    "offers Huawei login without credentials or a model catalog, without marking it connected",
    Effect.gen(function* () {
      const directory = (yield* TestInstance).directory
      yield* setEnvScoped("DEVECO_AUTH_CONTENT", "{}")
      const response = yield* request("/provider", { headers: { "x-deveco-directory": directory } })
      expect(response.status).toBe(200)
      const body = yield* response.json
      expect(providerByID(body, "all", "deveco")).toMatchObject({ id: "deveco", name: "DevEco Code", models: {} })
      expect(isRecord(body) && Array.isArray(body.connected) && body.connected.includes("deveco")).toBe(false)
      expect(isRecord(body) && isRecord(body.default) && "deveco" in body.default).toBe(false)
      expect(providerList(body, "all").filter((item) => isRecord(item) && item.id === "deveco")).toHaveLength(1)
    }),
    projectOptions,
    30000,
  )
  for (const config of [{ disabled_providers: ["deveco"] }, { enabled_providers: ["openai"] }]) {
    it.instance(
      `respects provider restrictions for Huawei login: ${JSON.stringify(config)}`,
      Effect.gen(function* () {
        const directory = (yield* TestInstance).directory
        yield* setEnvScoped("DEVECO_AUTH_CONTENT", "{}")
        const response = yield* request("/provider", { headers: { "x-deveco-directory": directory } })
        expect(response.status).toBe(200)
        expect(providerByID(yield* response.json, "all", "deveco")).toBeUndefined()
      }),
      { config: { ...projectOptions.config, ...config } },
      30000,
    )
  }
})


describe("saved credential management", () => {
  it.instance(
    "lists metadata without secrets and removes only the selected credential",
    Effect.gen(function* () {
      const headers = { "content-type": "application/json" }
      const first = "auth-menu-test-key"
      const second = "auth-menu-test-oauth"
      yield* Effect.addFinalizer(() => Effect.gen(function* () {
        yield* request(`/auth/${first}`, { method: "DELETE" })
        yield* request(`/auth/${second}`, { method: "DELETE" })
      }).pipe(Effect.ignore))
      const saved = yield* request(`/auth/${first}`, {
        method: "PUT", headers, body: JSON.stringify({ type: "api", key: "test-secret-key" }),
      })
      expect(saved.status).toBe(200)
      const oauth = yield* request(`/auth/${second}`, {
        method: "PUT", headers,
        body: JSON.stringify({ type: "oauth", access: "test-secret-access", refresh: "test-secret-refresh", expires: 1 }),
      })
      expect(oauth.status).toBe(200)
      const response = yield* request("/auth")
      expect(response.status).toBe(200)
      const body = yield* response.json
      expect(body).toContainEqual({ providerID: first, type: "api", removable: true })
      expect(body).toContainEqual({ providerID: second, type: "oauth", removable: true })
      expect(JSON.stringify(body)).not.toContain("test-secret")
      const removed = yield* request(`/auth/${first}`, { method: "DELETE" })
      expect(removed.status).toBe(200)
      const remaining = yield* (yield* request("/auth")).json
      expect(remaining).not.toContainEqual({ providerID: first, type: "api", removable: true })
      expect(remaining).toContainEqual({ providerID: second, type: "oauth", removable: true })
    }),
    projectOptions,
    30000,
  )

  it.live(
    "deleting a provider refreshes the instance config without disposing it",
    Effect.gen(function* () {
      // No up-front instance load (unlike it.instance): the instance boots on
      // the first request below, inside the isolated-global-config window,
      // so its provider state actually contains the provider under test.
      const project = yield* Effect.acquireRelease(
        Effect.promise(() => tmpdir(projectOptions)),
        (dir) => Effect.promise(() => dir[Symbol.asyncDispose]()),
      )
      yield* withIsolatedGlobalConfig({ [deleteRefreshModelID]: { name: "Delete Model" } })
      const directory = project.path
      const headers = { "x-deveco-directory": directory }

      // Boot the instance and its provider state while the provider still
      // exists, so its later disappearance proves the caches were refreshed.
      const before = yield* request("/provider", { headers })
      expect(before.status).toBe(200)
      expect(providerByID(yield* before.json, "all", deleteRefreshProviderID)).toBeDefined()

      const refreshed = yield* waitConfigRefreshed(directory).pipe(Effect.forkScoped({ startImmediately: true }))
      const response = yield* request(`/provider/${deleteRefreshProviderID}`, { method: "DELETE", headers })
      expect(response.status).toBe(200)
      expect(yield* response.json).toBe(true)
      yield* Fiber.join(refreshed)

      // The deletion refreshed the config-derived caches: the next provider
      // read no longer lists the provider...
      const after = yield* request("/provider", { headers })
      expect(after.status).toBe(200)
      expect(providerByID(yield* after.json, "all", deleteRefreshProviderID)).toBeUndefined()

      // ...without disposing the instance (the pre-refresh behavior marked it
      // for disposal): give the unwanted disposal event a short window, then
      // confirm the instance keeps serving requests.
      expect(yield* noDisposeWithin(directory, 500)).toBe("no-dispose")
      expect((yield* request("/config", { headers })).status).toBe(200)

      // A second delete finds nothing left: changed stays false and no
      // refresh runs, so the response is false.
      const repeat = yield* request(`/provider/${deleteRefreshProviderID}`, { method: "DELETE", headers })
      expect(repeat.status).toBe(200)
      expect(yield* repeat.json).toBe(false)
    }),
    30000,
  )

  it.live(
    "deleting a provider model refreshes the instance config without disposing it",
    Effect.gen(function* () {
      const project = yield* Effect.acquireRelease(
        Effect.promise(() => tmpdir(projectOptions)),
        (dir) => Effect.promise(() => dir[Symbol.asyncDispose]()),
      )
      yield* withIsolatedGlobalConfig({
        [deleteRefreshKeptModelID]: { name: "Kept Model" },
        [deleteRefreshModelID]: { name: "Deleted Model" },
      })
      const directory = project.path
      const headers = { "x-deveco-directory": directory }

      const before = yield* request("/provider", { headers })
      expect(before.status).toBe(200)
      const beforeModels = modelIDs(yield* before.json, deleteRefreshProviderID)
      expect(beforeModels).toContain(deleteRefreshKeptModelID)
      expect(beforeModels).toContain(deleteRefreshModelID)

      const refreshed = yield* waitConfigRefreshed(directory).pipe(Effect.forkScoped({ startImmediately: true }))
      const response = yield* request(
        `/provider/${deleteRefreshProviderID}/models/${deleteRefreshModelID}`,
        { method: "DELETE", headers },
      )
      expect(response.status).toBe(200)
      expect(yield* response.json).toBe(true)
      yield* Fiber.join(refreshed)

      // The provider survives with its remaining model; the deleted model is
      // gone from the refreshed caches.
      const after = yield* request("/provider", { headers })
      expect(after.status).toBe(200)
      expect(providerByID(yield* after.json, "all", deleteRefreshProviderID)).toBeDefined()
      const afterModels = modelIDs(yield* after.json, deleteRefreshProviderID)
      expect(afterModels).toContain(deleteRefreshKeptModelID)
      expect(afterModels).not.toContain(deleteRefreshModelID)

      expect(yield* noDisposeWithin(directory, 500)).toBe("no-dispose")
      expect((yield* request("/config", { headers })).status).toBe(200)
    }),
    30000,
  )
})


it.instance("marks environment credential overrides as read-only", Effect.gen(function* () {
  yield* setEnvScoped("DEVECO_AUTH_CONTENT", JSON.stringify({ example: { type: "api", key: "secret" } }))
  const response = yield* request("/auth")
  expect(response.status).toBe(200)
  expect(yield* response.json).toEqual([{ providerID: "example", type: "api", removable: false }])
}), projectOptions, 30000)
