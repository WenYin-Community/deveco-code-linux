import { MCP } from "@/mcp"
import { McpConfigWriter } from "@/mcp/config-writer"
import { McpCoalesce } from "@/mcp/coalesce"
import { McpDetail } from "@/mcp/detail"
import { Config } from "@/config/config"
import { EffectBridge } from "@/effect/bridge"
import { Exit, Effect, Option, Schema } from "effect"
import { HttpApiBuilder, HttpApiError } from "effect/unstable/httpapi"
import * as InstanceState from "@/effect/instance-state"
import { InstanceHttpApi } from "../api"
import { McpConfigFileError, McpServerNotFoundError, McpValidationError } from "../errors"
import {
  AddPayload,
  AuthCallbackPayload,
  EnabledPayload,
  PutPayload,
  StatusMap,
  UnsupportedOAuthError,
} from "../groups/mcp"

export const mcpHandlers = HttpApiBuilder.group(InstanceHttpApi, "mcp", (handlers) =>
  Effect.gen(function* () {
    const mcp = yield* MCP.Service
    const configSvc = yield* Config.Service

    const status = Effect.fn("McpHttpApi.status")(function* () {
      return yield* mcp.status()
    })

    const add = Effect.fn("McpHttpApi.add")(function* (ctx: { payload: typeof AddPayload.Type }) {
      const result = (yield* mcp.add(ctx.payload.name, ctx.payload.config)).status
      return yield* Schema.decodeUnknownEffect(StatusMap)(
        "status" in result ? { [ctx.payload.name]: result } : result,
      ).pipe(Effect.mapError(() => new HttpApiError.BadRequest({})))
    })

    const authStart = Effect.fn("McpHttpApi.authStart")(function* (ctx: { params: { name: string } }) {
      return yield* Effect.gen(function* () {
        if (!(yield* mcp.supportsOAuth(ctx.params.name))) {
          return yield* new UnsupportedOAuthError({ error: `MCP server ${ctx.params.name} does not support OAuth` })
        }
        // The guarded manual-flow entry, not the raw startAuth (which serves
        // the auto flow's own bookkeeping): it aborts a flow cancelled
        // mid-startAuth via the generation checkpoint and closes the
        // unconsumed direct-connect client with its unused oauthState instead
        // of leaking both through the /auth response (PR #1784 review).
        return yield* mcp.authStart(ctx.params.name)
      }).pipe(
        Effect.catchTag("MCP.NotFoundError", (error) =>
          Effect.fail(new McpServerNotFoundError({ name: error.name, message: `MCP server not found: ${error.name}` })),
        ),
      )
    })

    const authCallback = Effect.fn("McpHttpApi.authCallback")(function* (ctx: {
      params: { name: string }
      payload: typeof AuthCallbackPayload.Type
    }) {
      return yield* mcp
        .finishAuth(ctx.params.name, ctx.payload.code)
        .pipe(
          Effect.catchTag("MCP.NotFoundError", (error) =>
            Effect.fail(
              new McpServerNotFoundError({ name: error.name, message: `MCP server not found: ${error.name}` }),
            ),
          ),
        )
    })

    const authAuthenticate = Effect.fn("McpHttpApi.authAuthenticate")(function* (ctx: { params: { name: string } }) {
      return yield* Effect.gen(function* () {
        if (!(yield* mcp.supportsOAuth(ctx.params.name))) {
          return yield* new UnsupportedOAuthError({ error: `MCP server ${ctx.params.name} does not support OAuth` })
        }
        return yield* mcp.authenticate(ctx.params.name)
      }).pipe(
        Effect.catchTag("MCP.NotFoundError", (error) =>
          Effect.fail(new McpServerNotFoundError({ name: error.name, message: `MCP server not found: ${error.name}` })),
        ),
      )
    })

    const authRemove = Effect.fn("McpHttpApi.authRemove")(function* (ctx: { params: { name: string } }) {
      // No existence guard: retained credentials must stay reachable through
      // this endpoint even after the server is deleted and instances rebuild
      // (the retention decision promises cleanup here); removeAuth is a safe
      // no-op for unknown names.
      yield* mcp.removeAuth(ctx.params.name)
      return { success: true as const }
    })

    const connect = Effect.fn("McpHttpApi.connect")(function* (ctx: { params: { name: string } }) {
      yield* mcp
        .connect(ctx.params.name)
        .pipe(
          Effect.catchTag("MCP.NotFoundError", (error) =>
            Effect.fail(
              new McpServerNotFoundError({ name: error.name, message: `MCP server not found: ${error.name}` }),
            ),
          ),
        )
      return true
    })

    const disconnect = Effect.fn("McpHttpApi.disconnect")(function* (ctx: { params: { name: string } }) {
      yield* mcp
        .disconnect(ctx.params.name)
        .pipe(
          Effect.catchTag("MCP.NotFoundError", (error) =>
            Effect.fail(
              new McpServerNotFoundError({ name: error.name, message: `MCP server not found: ${error.name}` }),
            ),
          ),
        )
      return true
    })

    const entryContext = Effect.fn("McpHttpApi.entryContext")(function* () {
      const ctx = yield* InstanceState.context
      return { directory: ctx.directory, worktree: ctx.worktree, projectID: ctx.project.id }
    })

    const mapConfigError = (error: unknown): McpConfigFileError =>
      error instanceof McpConfigWriter.ConfigFileError
        ? new McpConfigFileError({ message: error.message, file: error.file })
        : new McpConfigFileError({ message: `Failed to read config files: ${String(error)}`, file: "" })

    const notFound = (name: string) =>
      Effect.fail(new McpServerNotFoundError({ name, message: `MCP server not found: ${name}` }))

    const detail = Effect.fn("McpHttpApi.detail")(function* (ctx: { query: { reveal?: boolean } }) {
      const entry = yield* entryContext()
      const snapshot = yield* Effect.tryPromise({
        try: () => McpDetail.detail(entry, ctx.query.reveal === true),
        catch: mapConfigError,
      })
      // Snapshot read: the settings page polls this endpoint every 2s and must
      // never block behind a bootstrap connect (the 499 herd root cause).
      // Servers still connecting come back without a status — the contract
      // field is optional and the plugin renders that as its connecting state.
      return McpDetail.withStatus(snapshot, yield* mcp.statusSnapshot())
    })

    const put = Effect.fn("McpHttpApi.put")(function* (ctx: {
      params: { name: string }
      payload: typeof PutPayload.Type
    }) {
      const entry = yield* entryContext()
      const scope = ctx.payload.scope ?? "global"
      const validated = yield* McpConfigWriter.validate(
        ctx.params.name,
        ctx.payload.config,
        // Best-effort {file:...} anchor for the url check: the prospective
        // target file. An entry that already lives in another project file
        // would resolve relative placeholders against the wrong directory here
        // — accept or reject may be off for such entries. The exact file is
        // known right after the write below and anchors the runtime
        // substitution precisely.
        McpConfigWriter.targetFile(scope, entry),
      ).pipe(
        Effect.mapError(
          (error) => new McpValidationError({ message: error.message, issues: [...error.issues] }),
        ),
      )
      // The whole management sequence — file write, cache invalidation, folded
      // guard, runtime apply — serializes per (instance, name) in the
      // single-flight table: it is the only ordering guarantee between file
      // writes and runtime applies, so two concurrent PUT/DELETE for the same
      // name can no longer end with the runtime applying an older write than
      // the one on disk (review finding). The mcp-mgmt: namespace stays
      // distinct from the runtime's mcp: keys — the inner mcp.add takes the
      // runtime key and must never queue behind this slot.
      const key = `mcp-mgmt:${entry.directory}:${ctx.params.name}`
      const bridge = yield* EffectBridge.make()
      const exit = yield* Effect.promise(() =>
        // The payload carries the scope: two concurrent PUTs with the same
        // config but different scopes must serialize, not join — a join would
        // reuse the first flight's Exit and skip the second scope's file write
        // while still reporting success.
        McpCoalesce.singleFlight(key, `${scope}:${JSON.stringify(validated)}`, () =>
          bridge.promise(
            Effect.gen(function* () {
              const written = yield* Effect.tryPromise({
                try: () => McpConfigWriter.write(scope, entry, ctx.params.name, validated),
                catch: mapConfigError,
              })
              // Direct file writes bypass updateGlobal's cache invalidation; without
              // this a same-process instance rebuild would read the stale cached
              // global config and regress the MCP entry (design doc §10.3).
              yield* configSvc.invalidate()
              // Folded-scheme runtime guard, scope-aware: a global write must not
              // replace the client a project entry is serving — the file is still
              // written, other instances pick it up at rebuild (design doc
              // §10.1/§10.3). A project-scope write changes the effective entry
              // itself, so it applies to the runtime immediately.
              const shadowed =
                scope === "global" &&
                (yield* Effect.tryPromise({
                  try: () => McpConfigWriter.shadowedByProject(entry, ctx.params.name),
                  catch: mapConfigError,
                }))
              if (!shadowed) {
                // The runtime never substitutes env/file placeholders itself — apply the
                // substituted form anchored to the file the entry now lives in;
                // the file keeps the raw placeholders.
                const runtime = yield* Effect.promise(() => McpConfigWriter.substituteForRuntime(validated, written))
                yield* mcp.add(ctx.params.name, runtime)
              }
            }).pipe(Effect.exit),
          ),
        ),
      )
      yield* exit
      // The add above just settled THIS name synchronously: a single-name
      // read, so the response never waits for other servers' bootstrap
      // connects the way a full status() would.
      // The disabled fallback also fires for entries the write did not settle
      // (a shadowed global PUT skips the runtime apply; a still-connecting
      // project entry has no status yet): a transient until the 2s poll
      // converges — expressing "connecting" here would need the optional-status
      // contract change this PR deliberately avoids.
      return (yield* mcp.statusOf(ctx.params.name)) ?? { status: "disabled" as const }
    })

    const remove = Effect.fn("McpHttpApi.remove")(function* (ctx: {
      params: { name: string }
      query: { scope?: "global" | "project" }
    }) {
      const entry = yield* entryContext()
      const scope = ctx.query.scope ?? "global"
      const key = `mcp-mgmt:${entry.directory}:${ctx.params.name}`
      const bridge = yield* EffectBridge.make()
      const exit = yield* Effect.promise(() =>
        McpCoalesce.singleFlight(key, `remove:${scope}`, () =>
          bridge.promise(
            Effect.gen(function* () {
              yield* Effect.tryPromise({
                try: () => McpConfigWriter.remove(scope, entry, ctx.params.name),
                catch: mapConfigError,
              })
              yield* configSvc.invalidate()
              // Reconcile the runtime with the entry that is still effective after the
              // file removal (scope-aware, replaces the flat shadow check): nothing
              // remains → tear down; a pure global entry remains (the project layer of
              // a shadowed name was removed) → it takes effect now; a project-owned or
              // overridden entry remains → the current instance keeps serving the
              // project client untouched (folded scheme, design doc §10.1/§10.3).
              const effective = (yield* Effect.tryPromise({
                try: () => McpConfigWriter.readMerged(entry),
                catch: mapConfigError,
              }))[ctx.params.name]
              if (!effective) {
                yield* mcp.remove(ctx.params.name)
                return
              }
              if (effective.scope === "global" && !effective.overridden) {
                const decoded = yield* McpConfigWriter.validate(ctx.params.name, effective.config).pipe(Effect.option)
                if (Option.isSome(decoded)) {
                  const runtime = yield* Effect.promise(() => McpConfigWriter.substituteForRuntime(decoded.value))
                  yield* mcp.add(ctx.params.name, runtime)
                }
              }
            }).pipe(Effect.exit),
          ),
        ),
      )
      yield* exit
      return true
    })

    const setEnabled = Effect.fn("McpHttpApi.setEnabled")(function* (ctx: {
      params: { name: string }
      payload: typeof EnabledPayload.Type
    }) {
      const entry = yield* entryContext()
      const key = `mcp-mgmt:${entry.directory}:${ctx.params.name}`
      const bridge = yield* EffectBridge.make()
      const exit = yield* Effect.promise(() =>
        McpCoalesce.singleFlight(key, `enabled:${ctx.payload.enabled}`, () =>
          bridge.promise(
            Effect.gen(function* () {
              const updated = yield* Effect.tryPromise({
                try: () => McpConfigWriter.setEnabled("global", entry, ctx.params.name, ctx.payload.enabled),
                catch: (error) =>
                  error instanceof McpConfigWriter.EntryNotFoundError
                    ? new McpServerNotFoundError({ name: ctx.params.name, message: error.message })
                    : mapConfigError(error),
              })
              yield* configSvc.invalidate()
              // Apply the freshly-read file entry to the runtime — unless the name is
              // project-shadowed (folded-scheme guard, see put). A placeholder entry
              // (only `enabled`, no type) has nothing to connect or disconnect, so it
              // stays untouched at runtime and keeps its current status. The owning
              // file anchors {file:...} substitution.
              const decoded = yield* McpConfigWriter.validate(ctx.params.name, updated.entry, updated.file).pipe(
                Effect.option,
              )
              if (
                Option.isSome(decoded) &&
                !(yield* Effect.tryPromise({
                  try: () => McpConfigWriter.shadowedByProject(entry, ctx.params.name),
                  catch: mapConfigError,
                }))
              ) {
                const runtime = yield* Effect.promise(() =>
                  McpConfigWriter.substituteForRuntime(decoded.value, updated.file),
                )
                yield* mcp.add(ctx.params.name, runtime)
              }
            }).pipe(Effect.exit),
          ),
        ),
      )
      yield* exit
      // Same single-name read as put: the enable flip settled this name
      // synchronously; never wait for other servers' bootstrap connects.
      return (
        (yield* mcp.statusOf(ctx.params.name)) ??
        (ctx.payload.enabled
          ? ({ status: "failed", error: "Server has no runnable config" } as const)
          : ({ status: "disabled" } as const))
      )
    })

    const tools = Effect.fn("McpHttpApi.tools")(function* (ctx: { params: { name: string } }) {
      const found = yield* mcp.definitions(ctx.params.name).pipe(
        Effect.catchTag("MCP.NotFoundError", (error) => notFound(error.name)),
      )
      return yield* Effect.promise(() =>
        McpDetail.tools(ctx.params.name, found.defs, found.status ?? { status: "disabled" as const }),
      )
    })

    return handlers
      .handle("status", status)
      .handle("add", add)
      .handle("authStart", authStart)
      .handle("authCallback", authCallback)
      .handle("authAuthenticate", authAuthenticate)
      .handle("authRemove", authRemove)
      .handle("connect", connect)
      .handle("disconnect", disconnect)
      .handle("detail", detail)
      .handle("put", put)
      .handle("remove", remove)
      .handle("setEnabled", setEnabled)
      .handle("tools", tools)
  }),
)
