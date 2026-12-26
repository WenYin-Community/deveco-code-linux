import path from "node:path"
import { pathToFileURL } from "node:url"
import { LayerNode } from "@opencode-ai/core/effect/layer-node"
import { type Tool } from "ai"
import { ConfigV1 } from "@opencode-ai/core/v1/config/config"
import { serviceUse } from "@opencode-ai/core/effect/service-use"
import { Client, type ClientOptions } from "@modelcontextprotocol/sdk/client/index.js"
import { StreamableHTTPClientTransport } from "@modelcontextprotocol/sdk/client/streamableHttp.js"
import { SSEClientTransport } from "@modelcontextprotocol/sdk/client/sse.js"
import { StdioClientTransport } from "@modelcontextprotocol/sdk/client/stdio.js"
import { UnauthorizedError } from "@modelcontextprotocol/sdk/client/auth.js"
import {
  ListRootsRequestSchema,
  type LoggingMessageNotification,
  LoggingMessageNotificationSchema,
  type Tool as MCPToolDef,
  ToolListChangedNotificationSchema,
} from "@modelcontextprotocol/sdk/types.js"
import { Config } from "@/config/config"
import { ConfigMCPV1 } from "@opencode-ai/core/v1/config/mcp"
import { NamedError } from "@opencode-ai/core/util/error"
import { InstallationVersion } from "@opencode-ai/core/installation/version"
import { withTimeout } from "@/util/timeout"
import { FSUtil } from "@opencode-ai/core/fs-util"
import { McpOAuthProvider, OAUTH_CALLBACK_PATH } from "./oauth-provider"
import { McpOAuthCallback } from "./oauth-callback"
import { McpAuth } from "./auth"
import { EventV2Bridge } from "@/event-v2-bridge"
import { EventV2 } from "@opencode-ai/core/event"
import { TuiEvent } from "@/server/tui-event"
import open from "open"
import { Cause, Effect, Exit, Layer, Context, Schema, Scope, Stream } from "effect"
import { EffectBridge } from "@/effect/bridge"
import { InstanceState } from "@/effect/instance-state"
import { ChildProcess, ChildProcessSpawner } from "effect/unstable/process"
import { CrossSpawnSpawner } from "@opencode-ai/core/cross-spawn-spawner"
import { McpCatalog } from "./catalog"
import { McpCoalesce } from "./coalesce"

const DEFAULT_TIMEOUT = 30_000
const CLIENT_OPTIONS = {
  capabilities: {
    // https://github.com/anomalyco/opencode/issues/11948
    // sampling: {},
    // https://github.com/anomalyco/opencode/issues/23066
    // elicitation: {},
    // https://github.com/anomalyco/opencode/issues/2308
    roots: {},
    // https://github.com/anomalyco/opencode/issues/28567
    // tasks: {},
  },
} satisfies ClientOptions

export const Resource = Schema.Struct({
  name: Schema.String,
  uri: Schema.String,
  description: Schema.optional(Schema.String),
  mimeType: Schema.optional(Schema.String),
  client: Schema.String,
}).annotate({ identifier: "McpResource" })
export type Resource = Schema.Schema.Type<typeof Resource>

export const ToolsChanged = EventV2.define({
  type: "mcp.tools.changed",
  schema: {
    server: Schema.String,
  },
})

export const BrowserOpenFailed = EventV2.define({
  type: "mcp.browser.open.failed",
  schema: {
    mcpName: Schema.String,
    url: Schema.String,
  },
})

export const Failed = NamedError.create("MCPFailed", {
  name: Schema.String,
})

export class NotFoundError extends Schema.TaggedErrorClass<NotFoundError>()("MCP.NotFoundError", {
  name: Schema.String,
}) {}

type MCPClient = Client

function createClient(directory: string) {
  const client = new Client({ name: "opencode", version: InstallationVersion }, CLIENT_OPTIONS)
  client.setRequestHandler(ListRootsRequestSchema, () =>
    Promise.resolve({ roots: [{ uri: pathToFileURL(directory).href }] }),
  )
  return client
}

const StatusConnected = Schema.Struct({ status: Schema.Literal("connected") }).annotate({
  identifier: "MCPStatusConnected",
})
const StatusDisabled = Schema.Struct({ status: Schema.Literal("disabled") }).annotate({
  identifier: "MCPStatusDisabled",
})
const StatusFailed = Schema.Struct({ status: Schema.Literal("failed"), error: Schema.String }).annotate({
  identifier: "MCPStatusFailed",
})
const StatusNeedsAuth = Schema.Struct({ status: Schema.Literal("needs_auth") }).annotate({
  identifier: "MCPStatusNeedsAuth",
})
const StatusNeedsClientRegistration = Schema.Struct({
  status: Schema.Literal("needs_client_registration"),
  error: Schema.String,
}).annotate({ identifier: "MCPStatusNeedsClientRegistration" })

export const Status = Schema.Union([
  StatusConnected,
  StatusDisabled,
  StatusFailed,
  StatusNeedsAuth,
  StatusNeedsClientRegistration,
]).annotate({ identifier: "MCPStatus", discriminator: "status" })
export type Status = Schema.Schema.Type<typeof Status>

// Transports for OAuth servers to allow finishing auth, keyed by the
// instance-scoped auth coalesce key (see authCoalesceKey): two projects
// running same-named servers must never overwrite each other's in-flight
// transport (review finding). The file-backed credential store (McpAuth →
// Global.Path data, name-keyed) is global by design — the same server name
// shares credentials across projects — so a concurrent cross-instance
// same-name auth degrades gracefully through the oauth-state mismatch check
// instead of corrupting stored state.
type TransportWithAuth = StreamableHTTPClientTransport | SSEClientTransport
const pendingOAuthTransports = new Map<string, TransportWithAuth>()

// Prompt cache types
type PromptInfo = Awaited<ReturnType<MCPClient["listPrompts"]>>["prompts"][number]
type ResourceInfo = Awaited<ReturnType<MCPClient["listResources"]>>["resources"][number]
type McpEntry = NonNullable<ConfigV1.Info["mcp"]>[string]

function isMcpConfigured(entry: McpEntry): entry is ConfigMCPV1.Info {
  return typeof entry === "object" && entry !== null && "type" in entry
}

function remoteURL(value: string) {
  if (URL.canParse(value)) return new URL(value)
}

interface CreateResult {
  mcpClient?: MCPClient
  status: Status
  defs?: MCPToolDef[]
}

interface AuthResult {
  authorizationUrl: string
  oauthState: string
  client?: MCPClient
}

// --- Effect Service ---

interface State {
  config: Record<string, ConfigMCPV1.Info>
  status: Record<string, Status>
  clients: Record<string, MCPClient>
  defs: Record<string, MCPToolDef[]>
  // Bootstrap connects still in flight, keyed by server name; the promise
  // resolves on every exit of the background connect (settled, defect,
  // interrupt). Kept module-internal on purpose: the transient state never
  // enters the Status union, so the public contract (openapi/SDK/app/TUI)
  // stays untouched. Any non-init path that settles a name (add, connect,
  // authenticate's storeClient, disconnect) deletes its entry, which is the
  // ownership signal the background connect's terminal write checks.
  connecting: Map<string, Promise<void>>
}

export interface Interface {
  readonly status: () => Effect.Effect<Record<string, Status>>
  // Settled-read variants: statusSnapshot returns immediately with only the
  // servers whose bootstrap connect already finished (settings page, via
  // GET /mcp/detail); statusOf reads one name without waiting (write-path
  // responses after PUT/enabled just settled that name synchronously).
  readonly statusSnapshot: () => Effect.Effect<Record<string, Status>>
  readonly statusOf: (name: string) => Effect.Effect<Status | undefined>
  readonly clients: () => Effect.Effect<Record<string, MCPClient>>
  readonly tools: () => Effect.Effect<Record<string, Tool>>
  readonly toolCollections: () => Effect.Effect<readonly ToolCollection[]>
  readonly prompts: () => Effect.Effect<Record<string, PromptInfo & { client: string }>>
  readonly resources: () => Effect.Effect<Record<string, ResourceInfo & { client: string }>>
  readonly add: (name: string, mcp: ConfigMCPV1.Info) => Effect.Effect<{ status: Record<string, Status> | Status }>
  readonly connect: (name: string) => Effect.Effect<void, NotFoundError>
  readonly disconnect: (name: string) => Effect.Effect<void, NotFoundError>
  readonly remove: (name: string) => Effect.Effect<void>
  readonly definitions: (
    name: string,
  ) => Effect.Effect<{ status: Status | undefined; defs: MCPToolDef[] }, NotFoundError>
  readonly getPrompt: (
    clientName: string,
    name: string,
    args?: Record<string, string>,
  ) => Effect.Effect<Awaited<ReturnType<MCPClient["getPrompt"]>> | undefined>
  readonly readResource: (
    clientName: string,
    resourceUri: string,
  ) => Effect.Effect<Awaited<ReturnType<MCPClient["readResource"]>> | undefined>
  readonly startAuth: (
    mcpName: string,
  ) => Effect.Effect<{ authorizationUrl: string; oauthState: string }, NotFoundError>
  readonly authStart: (
    mcpName: string,
  ) => Effect.Effect<{ authorizationUrl: string; oauthState: string }, NotFoundError>
  readonly authenticate: (mcpName: string) => Effect.Effect<Status, NotFoundError>
  readonly finishAuth: (mcpName: string, authorizationCode: string) => Effect.Effect<Status, NotFoundError>
  readonly removeAuth: (mcpName: string) => Effect.Effect<void>
  readonly supportsOAuth: (mcpName: string) => Effect.Effect<boolean, NotFoundError>
  readonly hasStoredTokens: (mcpName: string) => Effect.Effect<boolean>
  readonly getAuthStatus: (mcpName: string) => Effect.Effect<AuthStatus>
}

export interface ToolCollection {
  readonly client: string
  readonly tools: Record<string, Tool>
}

export class Service extends Context.Service<Service, Interface>()("@opencode/MCP") {}

export const use = serviceUse(Service)

export const layer = Layer.effect(
  Service,
  Effect.gen(function* () {
    const spawner = yield* ChildProcessSpawner.ChildProcessSpawner
    const auth = yield* McpAuth.Service
    const events = yield* EventV2Bridge.Service

    type Transport = StdioClientTransport | StreamableHTTPClientTransport | SSEClientTransport

    /**
     * Connect a client via the given transport with resource safety:
     * on failure the transport is closed; on success the caller owns it.
     */
    const connectTransport = Effect.fn("MCP.connectTransport")(function* (transport: Transport, timeout: number) {
      const directory = yield* InstanceState.directory
      return yield* Effect.acquireUseRelease(
        Effect.succeed(transport),
        (t) =>
          Effect.tryPromise({
            try: () => {
              const client = createClient(directory)
              return withTimeout(client.connect(t), timeout).then(() => client)
            },
            catch: (e) => (e instanceof Error ? e : new Error(String(e))),
          }),
        (t, exit) => (Exit.isFailure(exit) ? Effect.tryPromise(() => t.close()).pipe(Effect.ignore) : Effect.void),
      )
    })

    const DISABLED_RESULT: CreateResult = { status: { status: "disabled" } }

    const connectRemote = Effect.fn("MCP.connectRemote")(function* (
      key: string,
      mcp: ConfigMCPV1.Info & { type: "remote" },
    ) {
      const oauthDisabled = mcp.oauth === false
      const oauthConfig = typeof mcp.oauth === "object" ? mcp.oauth : undefined
      const transportKey = yield* authCoalesceKey(key)
      const url = remoteURL(mcp.url)
      if (!url) {
        return {
          client: undefined as MCPClient | undefined,
          status: { status: "failed" as const, error: `Invalid MCP URL for "${key}"` },
        }
      }
      let authProvider: McpOAuthProvider | undefined

      if (!oauthDisabled) {
        authProvider = new McpOAuthProvider(
          key,
          mcp.url,
          {
            clientId: oauthConfig?.clientId,
            clientSecret: oauthConfig?.clientSecret,
            scope: oauthConfig?.scope,
            callbackPort: oauthConfig?.callbackPort,
            redirectUri: oauthConfig?.redirectUri,
          },
          {
            onRedirect: async () => {},
          },
          auth,
        )
      }

      const transports: Array<{ name: string; transport: TransportWithAuth }> = [
        {
          name: "StreamableHTTP",
          transport: new StreamableHTTPClientTransport(url, {
            authProvider,
            requestInit: mcp.headers ? { headers: mcp.headers } : undefined,
          }),
        },
        {
          name: "SSE",
          transport: new SSEClientTransport(url, {
            authProvider,
            requestInit: mcp.headers ? { headers: mcp.headers } : undefined,
          }),
        },
      ]

      const connectTimeout = mcp.timeout ?? DEFAULT_TIMEOUT
      let lastStatus: Status | undefined

      for (const { name, transport } of transports) {
        const result = yield* connectTransport(transport, connectTimeout).pipe(
          Effect.map((client) => ({ client, transportName: name })),
          Effect.catch((error) => {
            const lastError = error instanceof Error ? error : new Error(String(error))
            // Registration check FIRST, regardless of the error type: SDK 1.29
            // throws a plain Error("Incompatible auth server: does not support
            // dynamic client registration") for a server without RFC 7591
            // support — not an UnauthorizedError, and the message contains
            // neither "OAuth" nor "Unauthorized", so the isAuthError gate below
            // would drop it to plain failed (manual verification: the row showed
            // 未连接 instead of 需要补充认证配置). Gated on authProvider so a
            // non-OAuth transport whose error merely mentions these substrings
            // stays a plain failure (review finding).
            if (authProvider && (lastError.message.includes("registration") || lastError.message.includes("client_id"))) {
              lastStatus = {
                status: "needs_client_registration" as const,
                error: "Server does not support dynamic client registration. Please provide clientId in config.",
              }
              return events
                .publish(TuiEvent.ToastShow, {
                  title: "MCP Authentication Required",
                  message: `Server "${key}" requires a pre-registered client ID. Add clientId to your config.`,
                  variant: "warning",
                  duration: 8000,
                })
                .pipe(Effect.ignore, Effect.as(undefined))
            }

            const isAuthError =
              error instanceof UnauthorizedError || (authProvider && lastError.message.includes("OAuth"))

            if (isAuthError) {
              pendingOAuthTransports.set(transportKey, transport)
              lastStatus = { status: "needs_auth" as const }
              return events
                .publish(TuiEvent.ToastShow, {
                  title: "MCP Authentication Required",
                  message: `Server "${key}" requires authentication. Run: deveco mcp auth ${key}`,
                  variant: "warning",
                  duration: 8000,
                })
                .pipe(Effect.ignore, Effect.as(undefined))
            }

            lastStatus = { status: "failed" as const, error: lastError.message }
            return Effect.void
          }),
        )
        if (result) return { client: result.client, status: { status: "connected" } as Status }
        // If this was an auth error, stop trying other transports
        if (lastStatus?.status === "needs_auth" || lastStatus?.status === "needs_client_registration") break
      }

      return {
        client: undefined as MCPClient | undefined,
        status: (lastStatus ?? { status: "failed", error: "Unknown error" }) as Status,
      }
    })

    const connectLocal = Effect.fn("MCP.connectLocal")(function* (
      key: string,
      mcp: ConfigMCPV1.Info & { type: "local" },
    ) {
      const [cmd, ...args] = mcp.command
      const baseDir = yield* InstanceState.directory
      const cwd = mcp.cwd ? path.resolve(baseDir, mcp.cwd) : baseDir
      const transport = new StdioClientTransport({
        stderr: "pipe",
        command: cmd,
        args,
        cwd,
        env: {
          ...process.env,
          ...(cmd === "opencode" ? { BUN_BE_BUN: "1" } : {}),
          ...mcp.environment,
        },
      })

      const connectTimeout = mcp.timeout ?? DEFAULT_TIMEOUT
      return yield* connectTransport(transport, connectTimeout).pipe(
        Effect.map((client): { client: MCPClient | undefined; status: Status } => ({
          client,
          status: { status: "connected" },
        })),
        Effect.catch((error): Effect.Effect<{ client: MCPClient | undefined; status: Status }> => {
          const msg = error instanceof Error ? error.message : String(error)
          return Effect.succeed({ client: undefined, status: { status: "failed", error: msg } })
        }),
      )
    })

    const create = Effect.fn("MCP.create")(
      function* (key: string, mcp: ConfigMCPV1.Info) {
        if (mcp.enabled === false) {
          return DISABLED_RESULT
        }

        const { client: mcpClient, status } =
          mcp.type === "remote"
            ? yield* connectRemote(key, mcp as ConfigMCPV1.Info & { type: "remote" })
            : yield* connectLocal(key, mcp as ConfigMCPV1.Info & { type: "local" })

        if (!mcpClient) {
          if (status.status !== "connected" && status.status !== "disabled") {
            // The transport error is otherwise invisible: it only lives in the
            // status the settings page polls, never reaches any log line.
            yield* Effect.logWarning("server unavailable", {
              key,
              type: mcp.type,
              status: status.status,
              ...(status.status === "failed" ? { error: status.error } : {}),
            })
          }
          return { status } satisfies CreateResult
        }

        return yield* Effect.gen(function* () {
          const listed = mcpClient.getServerCapabilities()?.tools ? yield* McpCatalog.defs(mcpClient, mcp.timeout) : []
          if (!listed) {
            return yield* Effect.fail(new Error("Failed to get tools"))
          }
          return { mcpClient, status, defs: listed } satisfies CreateResult
        }).pipe(
          Effect.catchCause((cause) =>
            Effect.tryPromise(() => mcpClient.close()).pipe(Effect.ignore, Effect.andThen(Effect.failCause(cause))),
          ),
        )
      },
      Effect.map((result): CreateResult => result),
      Effect.catchCause((cause) => {
        if (Cause.hasInterruptsOnly(cause)) return Effect.interrupt
        const error = Cause.squash(cause)
        return Effect.succeed<CreateResult>({
          status: { status: "failed", error: error instanceof Error ? error.message : String(error) },
        })
      }),
    )
    const cfgSvc = yield* Config.Service

    const descendants = Effect.fnUntraced(
      function* (pid: number) {
        if (process.platform === "win32") return [] as number[]
        const pids: number[] = []
        const queue = [pid]
        for (let index = 0; index < queue.length; index++) {
          const current = queue[index]
          const handle = yield* spawner.spawn(ChildProcess.make("pgrep", ["-P", String(current)], { stdin: "ignore" }))
          const text = yield* Stream.mkString(Stream.decodeText(handle.stdout))
          yield* handle.exitCode
          for (const tok of text.split("\n")) {
            const cpid = parseInt(tok, 10)
            if (!isNaN(cpid) && !pids.includes(cpid)) {
              pids.push(cpid)
              queue.push(cpid)
            }
          }
        }
        return pids
      },
      Effect.scoped,
      Effect.catch(() => Effect.succeed([] as number[])),
    )

    function watch(s: State, name: string, client: MCPClient, bridge: EffectBridge.Shape, timeout?: number) {
      client.onclose = () => {
        if (s.clients[name] !== client) return
        delete s.clients[name]
        delete s.defs[name]
        s.status[name] = { status: "failed", error: "Connection closed" }
        bridge.fork(
          Effect.logWarning("MCP connection closed", { server: name }).pipe(
            Effect.andThen(events.publish(ToolsChanged, { server: name })),
            Effect.ignore,
          ),
        )
      }

      client.setNotificationHandler(LoggingMessageNotificationSchema, (notification) =>
        bridge.promise(serverLog(name, notification.params)),
      )

      if (!client.getServerCapabilities()?.tools) return
      client.setNotificationHandler(ToolListChangedNotificationSchema, async () => {
        if (s.clients[name] !== client || s.status[name]?.status !== "connected") return

        const listed = await bridge.promise(McpCatalog.defs(client, timeout))
        if (!listed) return
        if (s.clients[name] !== client || s.status[name]?.status !== "connected") return

        s.defs[name] = listed
        await bridge.promise(events.publish(ToolsChanged, { server: name }).pipe(Effect.ignore))
      })
    }

    function serverLog(name: string, params: LoggingMessageNotification["params"]) {
      const fields = { server: name, logger: params.logger, level: params.level, data: params.data }
      switch (params.level) {
        case "debug":
          return Effect.logDebug("MCP server log", fields)
        case "info":
        case "notice":
          return Effect.logInfo("MCP server log", fields)
        case "warning":
          return Effect.logWarning("MCP server log", fields)
        case "error":
        case "critical":
        case "alert":
        case "emergency":
          return Effect.logError("MCP server log", fields)
      }
    }

    // Identity for the oauth flow's in-memory state (single-flight key,
    // generation counter, pending transports, callback reverse index):
    // instance-scoped so two projects' same-named servers never touch each
    // other's flow. Declared before `state` because the instance finalizer
    // closes over it — a later declaration would be a TDZ hazard if the layer
    // build failed or tore down between the two (review finding).
    const authKeyFor = (directory: string, name: string) => `mcp-auth:${directory}:${name}`

    const state = yield* InstanceState.make<State>(
      Effect.fn("MCP.state")(function* () {
        const cfg = yield* cfgSvc.get()
        const config = cfg.mcp ?? {}
        const directory = yield* InstanceState.directory
        const entryScope = yield* Scope.Scope
        const s: State = {
          config: {},
          status: {},
          clients: {},
          defs: {},
          connecting: new Map(),
        }
        // Set when the entry's finalizer runs: a background connect that
        // completes after dispose closes its client instead of storing it on
        // the dead state.
        let disposed = false

        // The settings page loads as soon as the instance state exists — one
        // slow or unreachable server must not block the whole page behind the
        // bootstrap (observed as an endless 499 herd: the bootstrap outlasted
        // the page's 35s read timeout, and every retried request re-paid the
        // full bootstrap). Enabled servers therefore connect in fibers scoped
        // to the cache entry and tracked in s.connecting. The settled read
        // model (status/tools — CLI, TUI/app, the session tool loop) blocks on
        // s.connecting, preserving the old synchronous-init behavior; only the
        // settings page's snapshot reads (detail route) return immediately and
        // converge through the 2s poll. A dispose interrupts the in-flight
        // connects along with the rest of the entry.
        yield* Effect.forEach(
          Object.entries(config),
          ([key, mcp]) =>
            Effect.gen(function* () {
              if (!isMcpConfigured(mcp)) {
                yield* Effect.logError("Ignoring MCP config entry without type", { key })
                return
              }

              if (mcp.enabled === false) {
                s.status[key] = { status: "disabled" }
                return
              }

              let settle!: () => void
              const settled = new Promise<void>((resolve) => (settle = resolve))
              s.connecting.set(key, settled)
              yield* Effect.forkIn(entryScope)(backgroundConnect(key, mcp, s, settled, settle, () => disposed))
            }),
          { concurrency: "unbounded" },
        )

        yield* Effect.addFinalizer(() =>
          Effect.gen(function* () {
            disposed = true
            const clients = Object.values(s.clients)
            s.clients = {}
            s.defs = {}
            yield* Effect.forEach(
              clients,
              (client) =>
                Effect.gen(function* () {
                  const pid = client.transport instanceof StdioClientTransport ? client.transport.pid : null
                  if (typeof pid === "number") {
                    const pids = yield* descendants(pid)
                    for (const dpid of pids) {
                      try {
                        process.kill(dpid, "SIGTERM")
                      } catch {}
                    }
                  }
                  yield* Effect.tryPromise(() => client.close()).pipe(Effect.ignore)
                }),
              { concurrency: "unbounded" },
            )
            // Drop only this instance's pending auth transports: the map is
            // process-global with instance-scoped keys, so a plain clear()
            // would also kill another project's in-flight auth flow.
            for (const k of pendingOAuthTransports.keys()) {
              if (k.startsWith(authKeyFor(directory, ""))) pendingOAuthTransports.delete(k)
            }
          }),
        )

        return s
      }),
    )

    function closeClient(s: State, name: string) {
      const client = s.clients[name]
      delete s.clients[name]
      delete s.defs[name]
      if (!client) return Effect.void
      return Effect.tryPromise(() => client.close()).pipe(Effect.ignore)
    }

    const storeClient = Effect.fnUntraced(function* (
      s: State,
      name: string,
      client: MCPClient,
      listed: MCPToolDef[],
      timeout?: number,
      stale?: () => boolean,
    ) {
      const bridge = yield* EffectBridge.make()
      // The store decision is the synchronous write block below. A stale
      // guard re-reads the generation HERE, with no I/O left between the
      // check and the writes, so a removeAuth landing anywhere earlier (the
      // defs listing, the oauthState clear's file lock) still loses the
      // store instead of slipping inside it (review finding). The cancelled
      // connection is closed and the entry re-removed: the cancelling
      // removeAuth already removed it, this only catches what the SDK
      // re-wrote in between.
      if (stale && stale()) {
        yield* Effect.tryPromise(() => client.close()).pipe(Effect.ignore)
        yield* auth.remove(name).pipe(Effect.ignore)
        return { status: "failed", error: "Authorization cancelled" } satisfies Status
      }
      const previous = s.clients[name]
      s.status[name] = { status: "connected" }
      s.clients[name] = client
      s.defs[name] = listed
      // Settling the name takes ownership away from a bootstrap connect still
      // in flight for it: that connect's terminal write checks this map and
      // discards its result instead of clobbering the newer one.
      s.connecting.delete(name)
      watch(s, name, client, bridge, timeout)
      if (previous) yield* Effect.tryPromise(() => previous.close()).pipe(Effect.ignore)
      return s.status[name]
    })

    // Settled read model: the CLI (mcp list), the TUI/app status queries and
    // the session tool loop block until every bootstrap connect finished —
    // the pre-async behavior where the first reader paid the full bootstrap.
    const settledState = Effect.fnUntraced(function* () {
      const s = yield* InstanceState.get(state)
      const pending = [...s.connecting.values()]
      if (pending.length > 0) yield* Effect.promise(() => Promise.all(pending))
      return s
    })

    // Entries still bootstrap-connecting are omitted: status() sees none left
    // after settledState, while the settings page's statusSnapshot() keeps
    // them out of the response (the detail contract's status field is
    // optional and the plugin renders a null-status row as its connecting
    // state). The ?? disabled fallback stays reserved for hand-edited config
    // entries (the file-new/runtime-old case, design doc §15).
    function statusMap(s: State, config: Record<string, McpEntry>) {
      const result: Record<string, Status> = {}
      for (const [key, mcp] of Object.entries(config)) {
        if (!isMcpConfigured(mcp)) continue
        if (s.connecting.has(key)) continue
        result[key] = s.status[key] ?? { status: "disabled" }
      }
      for (const key of Object.keys(s.config)) {
        if (s.connecting.has(key)) continue
        result[key] = s.status[key] ?? { status: "disabled" }
      }
      return result
    }

    const status = Effect.fn("MCP.status")(function* () {
      const s = yield* settledState()
      const cfg = yield* cfgSvc.get()
      return statusMap(s, cfg.mcp ?? {})
    })

    // Snapshot read for the settings page (GET /mcp/detail): returns
    // immediately with whatever already settled; the page's 2s poll converges
    // per server as the bootstrap connects finish.
    const statusSnapshot = Effect.fn("MCP.statusSnapshot")(function* () {
      const s = yield* InstanceState.get(state)
      const cfg = yield* cfgSvc.get()
      return statusMap(s, cfg.mcp ?? {})
    })

    // Single-name settled read for write-path responses (PUT/enabled): the
    // write itself just settled the name synchronously, so a full status()
    // would needlessly wait for OTHER servers' bootstrap connects.
    const statusOf = Effect.fn("MCP.statusOf")(function* (name: string) {
      const s = yield* InstanceState.get(state)
      return s.status[name]
    })

    const clients = Effect.fn("MCP.clients")(function* () {
      const s = yield* InstanceState.get(state)
      return s.clients
    })

    const createAndStore = Effect.fn("MCP.createAndStore")(function* (name: string, mcp: ConfigMCPV1.Info, stale?: () => boolean) {
      const s = yield* InstanceState.get(state)
      const result = yield* create(name, mcp)

      // A cancel landing anywhere during create's connect (seconds-wide —
      // the exchange finished, the user cancelled, the connection went
      // through with the pre-cancel tokens anyway) must not store what it
      // produced: bail before ANY state write, close the fresh connection,
      // and re-remove the entry the cancelling removeAuth already removed —
      // a failed connect re-ran the 401 dance, which re-writes the verifier
      // and re-registers the transport after the cancel. storeClient's own
      // guard covers the last synchronous hop.
      if (stale && stale()) {
        const fresh = result.mcpClient
        if (fresh) yield* Effect.tryPromise(() => fresh.close()).pipe(Effect.ignore)
        yield* auth.remove(name).pipe(Effect.ignore)
        const transportKey = yield* authCoalesceKey(name)
        pendingOAuthTransports.delete(transportKey)
        return { status: "failed", error: "Authorization cancelled" } satisfies Status
      }

      if (!result.mcpClient) {
        s.status[name] = result.status
        s.connecting.delete(name)
        yield* closeClient(s, name)
        delete s.clients[name]
        // No live client means no trustworthy tool list: drop the cached
        // definitions too, or GET /mcp/:name/tools keeps serving a stale list
        // after the server is disabled or failed to connect ("Empty while
        // not connected", review finding).
        delete s.defs[name]
        return result.status
      }

      return yield* storeClient(s, name, result.mcpClient, result.defs!, mcp.timeout, stale)
    })

    // The single-flight table is process-global while MCP state is per-instance
    // (InstanceState keys by directory): scope the key by the instance directory
    // so same-instance dedup keeps working (design doc §10.3) and two projects
    // operating the same server name no longer join each other's in-flight
    // attempt, which silently dropped the second instance's state update.
    const coalesceKey = Effect.fnUntraced(function* (name: string) {
      return `mcp:${yield* InstanceState.directory}:${name}`
    })

    // authenticate gets its own single-flight namespace, still instance-scoped:
    // sharing the lifecycle key would serialize a same-name DELETE/PUT/connect
    // behind a potentially 5-minute browser wait (review finding), while a
    // bare-name key would let two instances join each other's in-flight auth.
    // The same identity keys the in-memory oauth flow state (generation
    // counter, pending transports, callback reverse index); only the
    // file-backed credential store stays name-global (see
    // pendingOAuthTransports). authKeyFor itself is declared before `state`
    // (see there).
    const authCoalesceKey = Effect.fnUntraced(function* (name: string) {
      return authKeyFor(yield* InstanceState.directory, name)
    })

    // Background bootstrap connect for one configured server, forked from the
    // instance init (see the state initializer). Serialized with
    // add/connect/disconnect/remove of the same name through the per-instance
    // single-flight table (design doc §10.3): a PUT landing inside the
    // bootstrap window queues behind this connect and then replaces the
    // client, instead of racing a duplicate. The terminal write is
    // ownership-checked against s.connecting — another path settling the name
    // first (add, authenticate's storeClient, disconnect, remove) deletes the
    // entry and this attempt then discards its result. The check and the
    // writes are one synchronous step: authenticate runs in a separate
    // single-flight namespace and may interleave at yield points.
    const backgroundConnect = (
      key: string,
      mcp: ConfigMCPV1.Info,
      s: State,
      settled: Promise<void>,
      settle: () => void,
      isDisposed: () => boolean,
    ) =>
      Effect.gen(function* () {
        // A non-init path settled this name before the fiber got scheduled
        // (e.g. a PUT completed first): the queued connect is stale.
        if (s.connecting.get(key) !== settled) return
        const coKey = yield* coalesceKey(key)
        const bridge = yield* EffectBridge.make()
        const flight = yield* Effect.exit(
          Effect.promise(() =>
            McpCoalesce.singleFlight(coKey, JSON.stringify(mcp), () =>
              bridge.promise(
                Effect.gen(function* () {
                  const result = yield* create(key, mcp)
                  if (isDisposed() || s.connecting.get(key) !== settled) {
                    yield* Effect.tryPromise(() => result.mcpClient?.close() ?? Promise.resolve()).pipe(Effect.ignore)
                    return
                  }
                  if (!result.mcpClient) {
                    s.status[key] = result.status
                    delete s.clients[key]
                    delete s.defs[key]
                    s.connecting.delete(key)
                    return
                  }
                  s.status[key] = { status: "connected" }
                  s.clients[key] = result.mcpClient
                  s.defs[key] = result.defs!
                  s.connecting.delete(key)
                  watch(s, key, result.mcpClient, bridge, mcp.timeout)
                }),
              ),
            ),
          ),
        )
        if (Exit.isFailure(flight)) {
          // A defect would otherwise leave the name unsettled forever and
          // hang the settled read model, which waits on s.connecting.
          const error = Cause.squash(flight.cause)
          if (!isDisposed() && s.connecting.get(key) === settled) {
            s.status[key] = { status: "failed", error: error instanceof Error ? error.message : String(error) }
          }
          yield* Effect.logWarning("MCP background connect failed", {
            key,
            error: error instanceof Error ? error.message : String(error),
          })
        }
      }).pipe(
        // Every exit path (settled, defect, dispose-interrupt) releases the
        // waiter and the in-flight entry, in that order: delete before
        // resolve so a resumed reader never skips the just-settled name.
        Effect.onExit(() =>
          Effect.sync(() => {
            if (s.connecting.get(key) === settled) s.connecting.delete(key)
            settle()
          }),
        ),
      )

    // Generation counter for the oauth flow, keyed by the instance-scoped auth
    // key: the layer itself is process-global, so a bare-name map would let one
    // project's removeAuth cancel another project's in-flight authenticate for
    // the same server name (review finding). removeAuth bumps it; an in-flight
    // authenticate re-reads it after startAuth — a cancel landing while
    // startAuth is still running has nothing registered for cancelPending to
    // reject yet, so this counter is the only signal the flow can see at that
    // checkpoint.
    const oauthGenerations = new Map<string, number>()

    const add = Effect.fn("MCP.add")(function* (name: string, mcp: ConfigMCPV1.Info) {
      // Single-flight per server name (design doc §10.3): a duplicate in-flight
      // add with the same config joins the first attempt instead of racing it.
      // EffectBridge preserves the request context (InstanceRef) across the
      // promise boundary.
      const key = yield* coalesceKey(name)
      const bridge = yield* EffectBridge.make()
      yield* Effect.promise(() =>
        McpCoalesce.singleFlight(key, JSON.stringify(mcp), () =>
          bridge.promise(
            Effect.gen(function* () {
              const s = yield* InstanceState.get(state)
              s.config[name] = mcp
              return yield* createAndStore(name, mcp)
            }),
          ),
        ),
      )
      const s = yield* InstanceState.get(state)
      return { status: s.status }
    })

    const connect = Effect.fn("MCP.connect")(function* (name: string) {
      const mcp = yield* requireMcpConfig(name)
      const target = { ...mcp, enabled: true }
      const key = yield* coalesceKey(name)
      const bridge = yield* EffectBridge.make()
      yield* Effect.promise(() =>
        McpCoalesce.singleFlight(key, JSON.stringify(target), () =>
          bridge.promise(createAndStore(name, target)),
        ),
      )
    })

    const disconnect = Effect.fn("MCP.disconnect")(function* (name: string) {
      yield* requireMcpConfig(name)
      // Serialized with in-flight add/connect/remove of the same name via the
      // per-instance single-flight table (distinct "disconnect" payload), so
      // disabling can never close a connection another request is still
      // building — the flip waits for the in-flight attempt, then applies.
      const key = yield* coalesceKey(name)
      const bridge = yield* EffectBridge.make()
      yield* Effect.promise(() =>
        McpCoalesce.singleFlight(key, "disconnect", () =>
          bridge.promise(
            Effect.gen(function* () {
              const s = yield* InstanceState.get(state)
              yield* closeClient(s, name)
              delete s.clients[name]
              // Same staleness rule as the disabled path: a disconnected server
              // serves no tools (tools endpoint returns empty until reconnect).
              delete s.defs[name]
              s.status[name] = { status: "disabled" }
              // Disabling settles the name: an in-flight bootstrap connect for
              // it must not store a client afterwards.
              s.connecting.delete(name)
            }),
          ),
        ),
      )
    })

    // Runtime-side removal for DELETE /mcp/:name. Serialized against in-flight
    // add/connect of the same name so a delete never closes a connection that
    // another request is still building (design doc §10.3).
    const remove = Effect.fn("MCP.remove")(function* (name: string) {
      const key = yield* coalesceKey(name)
      const bridge = yield* EffectBridge.make()
      yield* Effect.promise(() =>
        McpCoalesce.singleFlight(key, "remove", () =>
          bridge.promise(
            Effect.gen(function* () {
              const s = yield* InstanceState.get(state)
              yield* closeClient(s, name)
              delete s.clients[name]
              delete s.defs[name]
              delete s.status[name]
              delete s.config[name]
              // Removing the entry settles the name for any bootstrap connect
              // still in flight: its ownership check discards the result.
              s.connecting.delete(name)
            }),
          ),
        ),
      )
    })

    function requestTimeout(s: State, name: string, configured: McpEntry | undefined, fallback?: number) {
      const staticTimeout = configured && isMcpConfigured(configured) ? configured.timeout : undefined
      return s.config[name]?.timeout ?? staticTimeout ?? fallback
    }

    const toolCollections = Effect.fn("MCP.toolCollections")(function* () {
      const result: ToolCollection[] = []
      const s = yield* settledState()

      const cfg = yield* cfgSvc.get()
      const config = cfg.mcp ?? {}
      const defaultTimeout = cfg.experimental?.mcp_timeout

      for (const [clientName, client] of Object.entries(s.clients)) {
        if (s.status[clientName]?.status !== "connected") continue
        const mcpConfig = config[clientName]
        const listed = s.defs[clientName]
        if (!listed) {
          yield* Effect.logWarning("missing cached tools for connected server", { clientName })
          continue
        }
        const timeout = requestTimeout(s, clientName, mcpConfig, defaultTimeout)
        const tools: Record<string, Tool> = {}
        for (const mcpTool of listed) {
          const key = McpCatalog.toolKey(clientName, mcpTool.name)
          tools[key] = McpCatalog.convertTool(mcpTool, client, timeout)
        }
        result.push({ client: clientName, tools })
      }
      return result
    })

    const tools = Effect.fn("MCP.tools")(function* () {
      const result: Record<string, Tool> = {}
      for (const collection of yield* toolCollections()) {
        Object.assign(result, collection.tools)
      }
      return result
    })

    const definitions = Effect.fn("Mcp.definitions")(function* (name: string) {
      const s = yield* InstanceState.get(state)
      // The tools endpoint is settings-page-facing: wait for THIS server's
      // bootstrap connect only (bounded by its own connect timeout), not for
      // every server's — a slow unrelated server must not hold the response.
      const pending = s.connecting.get(name)
      if (pending) yield* Effect.promise(() => pending)
      const status = s.status[name]
      const defs = s.defs[name]
      if (!status && !defs && !s.config[name]) {
        const cfg = yield* cfgSvc.get()
        const entry = cfg.mcp?.[name]
        if (!entry || !isMcpConfigured(entry)) return yield* new NotFoundError({ name })
      }
      return { status, defs: defs ?? [] }
    })

    function collectFromConnected<T extends { name: string }>(
      s: State,
      listFn: (c: Client, timeout?: number) => Promise<T[]>,
      label: string,
    ) {
      return Effect.gen(function* () {
        const cfg = yield* cfgSvc.get()
        return yield* Effect.forEach(
          Object.entries(s.clients).filter(([name]) => s.status[name]?.status === "connected"),
          ([clientName, client]) =>
            McpCatalog.fetch(
              clientName,
              client,
              (c) => listFn(c, requestTimeout(s, clientName, cfg.mcp?.[clientName], cfg.experimental?.mcp_timeout)),
              label,
            ).pipe(Effect.map((items) => Object.entries(items ?? {}))),
          { concurrency: "unbounded" },
        ).pipe(Effect.map((results) => Object.fromEntries<T & { client: string }>(results.flat())))
      })
    }

    const prompts = Effect.fn("MCP.prompts")(function* () {
      return yield* collectFromConnected(yield* settledState(), McpCatalog.prompts, "prompts")
    })

    const resources = Effect.fn("MCP.resources")(function* () {
      return yield* collectFromConnected(yield* settledState(), McpCatalog.resources, "resources")
    })

    const withClient = Effect.fnUntraced(function* <A>(
      clientName: string,
      fn: (client: MCPClient, timeout?: number) => Promise<A>,
      label: string,
      meta?: Record<string, unknown>,
    ) {
      const s = yield* InstanceState.get(state)
      // Same single-name settle as definitions: during this server's bootstrap
      // connect the client does not exist yet, and before the async bootstrap
      // these reads never observed that window (review finding). Bounded by
      // the server's own connect timeout, not by the other servers'.
      const pending = s.connecting.get(clientName)
      if (pending) yield* Effect.promise(() => pending)
      const client = s.clients[clientName]
      if (!client) {
        yield* Effect.logWarning(`client not found for ${label}`, { clientName })
        return undefined
      }
      const cfg = yield* cfgSvc.get()
      return yield* Effect.tryPromise({
        try: () => fn(client, requestTimeout(s, clientName, cfg.mcp?.[clientName], cfg.experimental?.mcp_timeout)),
        catch: (error) => error,
      }).pipe(
        Effect.tapError((error) =>
          Effect.logError(`failed to ${label}`, {
            clientName,
            ...meta,
            error: error instanceof Error ? error.message : String(error),
          }),
        ),
        Effect.orElseSucceed(() => undefined),
      )
    })

    const getPrompt = Effect.fn("MCP.getPrompt")(function* (
      clientName: string,
      name: string,
      args?: Record<string, string>,
    ) {
      return yield* withClient(
        clientName,
        (client, timeout) => client.getPrompt({ name, arguments: args }, { timeout }),
        "getPrompt",
        { promptName: name },
      )
    })

    const readResource = Effect.fn("MCP.readResource")(function* (clientName: string, resourceUri: string) {
      return yield* withClient(
        clientName,
        (client, timeout) => client.readResource({ uri: resourceUri }, { timeout }),
        "readResource",
        { resourceUri },
      )
    })

    const getMcpConfig = Effect.fnUntraced(function* (mcpName: string) {
      const s = yield* InstanceState.get(state)
      if (s.config[mcpName]) return s.config[mcpName]

      const cfg = yield* cfgSvc.get()
      const mcpConfig = cfg.mcp?.[mcpName]
      if (!mcpConfig || !isMcpConfigured(mcpConfig)) return undefined
      return mcpConfig
    })

    const requireMcpConfig = Effect.fnUntraced(function* (mcpName: string) {
      const mcpConfig = yield* getMcpConfig(mcpName)
      if (!mcpConfig) return yield* new NotFoundError({ name: mcpName })
      return mcpConfig
    })

    // holdsLease: the authenticate flow acquires the callback-server lease
    // (beginAuthFlow) BEFORE calling this, so its ensureRunning must report the
    // lease as its own — the port-conflict check then only counts OTHER flows.
    // Without it the flow would always conflict with itself and could never
    // rebind away from a listener the manual auth flow left behind (review
    // finding). The manual route enters with the default false.
    const startAuthAttempt = Effect.fn("MCP.startAuth")(function* (mcpName: string, holdsLease = false) {
      const mcpConfig = yield* requireMcpConfig(mcpName)
      if (mcpConfig.type !== "remote") throw new Error(`MCP server ${mcpName} is not a remote server`)
      if (mcpConfig.oauth === false) throw new Error(`MCP server ${mcpName} has OAuth explicitly disabled`)
      const url = remoteURL(mcpConfig.url)
      if (!url) throw new Error(`Invalid MCP URL for "${mcpName}"`)

      // OAuth config is optional - if not provided, we'll use auto-discovery
      const oauthConfig = typeof mcpConfig.oauth === "object" ? mcpConfig.oauth : undefined

      // Resolve effective redirect URI: explicit redirectUri > callbackPort shorthand > default
      const effectiveRedirectUri =
        oauthConfig?.redirectUri ??
        (oauthConfig?.callbackPort ? `http://127.0.0.1:${oauthConfig.callbackPort}${OAUTH_CALLBACK_PATH}` : undefined)

      // Start the callback server with custom redirectUri if configured.
      // With single-flight on authenticate, this runs only when no previous
      // flow for this name is still in flight — the shared callback server
      // is either already ours (running) or was stopped by the previous
      // flow's cancelPending in removeAuth (DELETE auth), so ensureRunning
      // rebinds it.
      yield* Effect.promise(() => McpOAuthCallback.ensureRunning(effectiveRedirectUri, holdsLease ? 1 : 0))

      const oauthState = Array.from(crypto.getRandomValues(new Uint8Array(32)))
        .map((b) => b.toString(16).padStart(2, "0"))
        .join("")
      yield* auth.updateOAuthState(mcpName, oauthState)
      let capturedUrl: URL | undefined
      const authProvider = new McpOAuthProvider(
        mcpName,
        mcpConfig.url,
        {
          clientId: oauthConfig?.clientId,
          clientSecret: oauthConfig?.clientSecret,
          scope: oauthConfig?.scope,
          redirectUri: effectiveRedirectUri,
        },
        {
          onRedirect: async (url) => {
            capturedUrl = url
          },
        },
        auth,
      )

      const transport = new StreamableHTTPClientTransport(url, {
        authProvider,
        requestInit: mcpConfig.headers ? { headers: mcpConfig.headers } : undefined,
      })
      const directory = yield* InstanceState.directory
      const transportKey = yield* authCoalesceKey(mcpName)

      return yield* Effect.tryPromise({
        try: () => {
          const client = createClient(directory)
          return client
            .connect(transport)
            .then(() => ({ authorizationUrl: "", oauthState, client }) satisfies AuthResult)
        },
        catch: (error) => error,
      }).pipe(
        Effect.catch((error) => {
          if (error instanceof UnauthorizedError && capturedUrl) {
            pendingOAuthTransports.set(transportKey, transport)
            return Effect.succeed({ authorizationUrl: capturedUrl.toString(), oauthState } satisfies AuthResult)
          }
          return Effect.die(error)
        }),
      )
    })

    const startAuth = Effect.fn("MCP.startAuth")(function* (mcpName: string, holdsLease = false) {
      return yield* startAuthAttempt(mcpName, holdsLease).pipe(
        // A start that fails or dies mid-connect (a network error after the
        // oauthState write and the listener bind, a callback-port conflict,
        // an invalid server) must not leave its own residue behind: the
        // failed flow owns nothing anymore, so clear the state it wrote and
        // release the listener no other flow holds (review finding). Only
        // the flow's own state is cleared — a sibling flow's live
        // codeVerifier and tokens stay untouched; the cancel terminals own
        // the full re-remove.
        Effect.onExit((exit) =>
          Exit.isSuccess(exit)
            ? Effect.void
            : Effect.gen(function* () {
                yield* auth.clearOAuthState(mcpName).pipe(Effect.ignore)
                McpOAuthCallback.stopIfIdle()
              }).pipe(Effect.ignore),
        ),
      )
    })

    // Manual-flow entry for POST /mcp/:name/auth: startAuth plus the cleanups
    // the raw result must not leak (PR #1784 review). startAuth itself serves
    // the auto flow (authenticateInner), which owns its result — including the
    // direct-connect client; the HTTP /auth response owns its own.
    // - A removeAuth landing while startAuth is in flight has nothing
    //   registered for cancelPending to reject yet — the generation bump is
    //   the only record, so the flow aborts here instead of leaving the
    //   cancelled flow's transport registration and oauthState behind.
    // - The direct-connect branch (existing credentials satisfy the start —
    //   they are shared per server name, so a just-finished flow or another
    //   project's auth can do it) returns an empty authorizationUrl with an
    //   unconsumed client: the client is closed (the plugin reruns
    //   authenticate, whose own direct connect is the one that gets stored)
    //   and the oauthState startAuth wrote for a flow that never needed one
    //   is cleared.
    // - Both cleanup paths also stop the idle callback listener the flow's
    //   startAuth bound: the flow holds no lease and registers no pending,
    //   so this terminal is the last one that can close it (the
    //   finishAuth/removeAuth hygiene, see McpOAuthCallback.stopIfIdle).
    // Both report authorizationUrl "" — the plugin treats that as "no new
    // authorization needed"; a cancelled flow's result is already silent on
    // its side.
    //
    // The whole start-with-cleanup unit serializes against the auto flow
    // through the same per-authKey single-flight namespace: a different
    // payload string WAITS for the in-flight entry and then runs its own work
    // (see McpCoalesce.singleFlight) — only a same-payload duplicate would
    // join. Without this, an authStart whose startAuth outlives its own
    // removeAuth would land its transport registration and then its cleanup
    // AFTER a restarted flow already wrote its oauthState and registered its
    // transport — clobbering and then wiping the new flow's data, so its
    // finishAuth dies with "No pending OAuth flow" (review finding).
    //
    // The generation is snapshotted at ADMISSION, before the queue, and both
    // of the inner's checks read that snapshot: a removeAuth landing while
    // the request WAITS behind an in-flight flow must still cancel it —
    // sampling at execution time would read the post-cancel generation, and
    // the queued start would run as if never cancelled, delivering a live
    // flow nobody is left to finish (review finding).
    //
    // The payload carries that admission generation: a restart after a
    // cancel is a NEW generation, so it queues behind the dying flow instead
    // of joining its failure, while same-generation duplicates (a double
    // click, a retry the plugin fires before any cancel) join the in-flight
    // start and share the ONE flow — no second start overwriting the first's
    // oauthState and transport, no dead first URL (review finding).
    const authStart = Effect.fn("MCP.authStart")(function* (mcpName: string) {
      const authKey = yield* authCoalesceKey(mcpName)
      const admitted = oauthGenerations.get(authKey) ?? 0
      const bridge = yield* EffectBridge.make()
      return yield* Effect.tryPromise({
        try: () => McpCoalesce.singleFlight(authKey, `authStart:${admitted}`, () => bridge.promise(authStartInner(mcpName, admitted))),
        catch: (error) => (error instanceof NotFoundError ? error : new Error(String(error))),
      }).pipe(
        Effect.catch((error) => (error instanceof NotFoundError ? Effect.fail(error) : Effect.die(error))),
      )
    })

    const authStartInner = Effect.fn("MCP.authStart")(function* (mcpName: string, admitted: number) {
      const authKey = yield* authCoalesceKey(mcpName)
      // Cancelled between admission and execution — a removeAuth landed while
      // this start sat in the queue. Abort BEFORE startAuth binds the
      // listener, writes the oauthState or registers the transport: the
      // cancelled request must leave nothing behind at all.
      if ((oauthGenerations.get(authKey) ?? 0) !== admitted) return { authorizationUrl: "", oauthState: "" }
      const result = yield* startAuth(mcpName)
      const cancelled = (oauthGenerations.get(authKey) ?? 0) !== admitted
      if (result.authorizationUrl && !cancelled) return result
      const client = "client" in result ? result.client : undefined
      yield* Effect.tryPromise(() => client?.close() ?? Promise.resolve()).pipe(Effect.ignore)
      // A cancelled terminal re-removes the WHOLE entry: the SDK's provider
      // can re-write the codeVerifier, clientInfo or refreshed tokens it
      // danced with AFTER the cancelling removeAuth already removed them (the
      // store upserts a removed entry back to life), and a field clear cannot
      // catch those. The direct-connect terminal keeps the server's valid
      // shared credentials and clears only the oauthState its start wrote
      // (review finding).
      if (cancelled) {
        yield* auth.remove(mcpName)
        pendingOAuthTransports.delete(authKey)
      } else {
        yield* auth.clearOAuthState(mcpName)
      }
      // No lease held, no pending registered: this terminal is the one that
      // closes the listener the flow's startAuth bound — a direct-connect
      // start leaves it idle on its port forever otherwise, and a cancel
      // whose removeAuth landed before the bind never saw it (same hygiene
      // as the finishAuth/removeAuth terminals).
      McpOAuthCallback.stopIfIdle()
      return { authorizationUrl: "", oauthState: "" }
    })

    const authenticate = Effect.fn("MCP.authenticate")(function* (mcpName: string) {
      // Single-flight per server name (design doc §10.3): a duplicate
      // authenticate while one is in flight joins the first result instead of
      // racing it — the prescribed mechanism for "插件提前超时误判重试".
      // This replaces the earlier supersede approach, which cancelled the
      // in-flight flow mid-wait and introduced the 竞态时序 the hard
      // constraints (§17) prohibit. The payload carries the admission
      // generation, so a retry joins only within its own generation: a
      // restart after a cancel is a NEW generation and queues behind the
      // dying flow instead of joining it and inheriting its
      // "Authorization cancelled" (review finding). tryPromise keeps typed
      // failures typed: an unknown server fails with NotFoundError (the
      // route maps it to 404) instead of the bridge rejection dying as a
      // defect / HTTP 500 (review finding); anything unexpected stays a
      // defect.
      const key = yield* authCoalesceKey(mcpName)
      // Admission snapshot like authStart's: a removeAuth landing while this
      // request WAITS behind an in-flight flow must still cancel it once the
      // queue grants the slot.
      const admitted = oauthGenerations.get(key) ?? 0
      const bridge = yield* EffectBridge.make()
      return yield* Effect.tryPromise({
        try: () =>
          McpCoalesce.singleFlight(key, `authenticate:${admitted}`, () => bridge.promise(authenticateInner(key, mcpName, admitted))),
        catch: (error) => (error instanceof NotFoundError ? error : new Error(String(error))),
      }).pipe(
        Effect.catch((error) => (error instanceof NotFoundError ? Effect.fail(error) : Effect.die(error))),
      )
    })

    const authenticateInner = Effect.fn("MCP.authenticateInner")(function* (authKey: string, mcpName: string, admitted: number) {
      // Hold the callback-server lease for the whole flow: pendingAuths alone
      // cannot keep the listener alive between ensureRunning and the wait
      // registration, and another flow completing in that gap would stop it
      // out from under this one (review finding). endAuthFlow releases on any
      // exit of this body.
      McpOAuthCallback.beginAuthFlow()
      return yield* Effect.gen(function* () {
        // Cancelled between admission and execution — a removeAuth landed
        // while this request sat queued behind another flow. Abort before the
        // lease-holding body starts a browser flow for a request the user
        // already cancelled.
        if ((oauthGenerations.get(authKey) ?? 0) !== admitted) {
          return { status: "failed", error: "Authorization cancelled" } satisfies Status
        }
        // The lease above is this flow's own: report it to startAuth so the
        // port-conflict check counts only OTHER flows (see startAuth).
        const started = yield* startAuth(mcpName, true).pipe(Effect.exit)
        if (Exit.isFailure(started)) {
          const error = Cause.squash(started.cause)
          // Unknown servers keep the typed 404; ensureRunning failures (a
          // callback-port conflict with an active flow, bind errors) become a
          // graceful failed status instead of a defect (review finding).
          if (error instanceof NotFoundError) return yield* error
          return {
            status: "failed",
            error: `OAuth flow failed to start: ${error instanceof Error ? error.message : String(error)}`,
          } satisfies Status
        }
        const result = started.value
        // A cancel (removeAuth) that landed while startAuth was still in flight
        // never reached waitForCallback, so cancelPending had nothing to reject —
        // the generation is the only record of it. Abort here instead of opening
        // the browser and waiting out the full 5-minute window (review finding).
        if ((oauthGenerations.get(authKey) ?? 0) !== admitted) {
          const staleClient = "client" in result ? result.client : undefined
          yield* Effect.tryPromise(() => staleClient?.close() ?? Promise.resolve()).pipe(Effect.ignore)
          // Re-remove the WHOLE entry, not just the state: the provider's
          // dance during startAuth can re-write the codeVerifier, clientInfo
          // or refreshed tokens after the cancelling removeAuth already
          // removed them, and the store upserts a removed entry back to
          // life (review finding).
          yield* auth.remove(mcpName)
          // startAuth registered the transport before the cancel landed; drop
          // it so a later /auth/callback cannot pick up the stale flow
          // (review finding).
          pendingOAuthTransports.delete(authKey)
          return { status: "failed", error: "Authorization cancelled" } satisfies Status
        }
        if (!result.authorizationUrl) {
          const client = "client" in result ? result.client : undefined
          const mcpConfig = yield* requireMcpConfig(mcpName).pipe(
            Effect.tapError(() => Effect.tryPromise(() => client?.close() ?? Promise.resolve()).pipe(Effect.ignore)),
          )

          const listed = client
            ? client.getServerCapabilities()?.tools
              ? yield* McpCatalog.defs(client, mcpConfig.timeout)
              : []
            : undefined
          if (!client || !listed) {
            yield* Effect.tryPromise(() => client?.close() ?? Promise.resolve()).pipe(Effect.ignore)
            return { status: "failed", error: "Failed to get tools" } satisfies Status
          }

          const s = yield* InstanceState.get(state)
          yield* auth.clearOAuthState(mcpName)
          // A removeAuth can land anywhere earlier — during the defs listing
          // (a real network round trip) or while the oauthState clear waits on
          // the auth file lock — so the generation is validated once more
          // INSIDE storeClient, in the synchronous segment right before the
          // writes: no I/O left between the check and the store where a
          // cancel could slip through (review finding).
          return yield* storeClient(s, mcpName, client, listed, mcpConfig.timeout, () =>
            (oauthGenerations.get(authKey) ?? 0) !== admitted,
          )
        }

        // The reverse index in oauth-callback is keyed by the auth key (instance
        // scoped), so cancelPending from this instance only targets this
        // instance's flow.
        const callbackPromise = McpOAuthCallback.waitForCallback(result.oauthState, authKey)
        // The flow only attaches its rejection handler below, after the
        // browser-open step: a cancel (or timeout, or stop()) landing inside
        // that window would reject the pending with no handler yet attached —
        // an unhandled promise rejection. This no-op handler marks the promise
        // handled up front; the real handler below still receives the
        // rejection (multiple handlers on one promise each fire).
        void callbackPromise.catch(() => {})

        yield* Effect.tryPromise(() => open(result.authorizationUrl)).pipe(
          Effect.flatMap((subprocess) =>
            Effect.callback<void, Error>((resume) => {
              const timer = setTimeout(() => resume(Effect.void), 500)
              subprocess.on("error", (err) => {
                clearTimeout(timer)
                resume(Effect.fail(err))
              })
              subprocess.on("exit", (code) => {
                if (code !== null && code !== 0) {
                  clearTimeout(timer)
                  resume(Effect.fail(new Error(`Browser open failed with exit code ${code}`)))
                }
              })
            }),
          ),
          Effect.catch(() => {
            return events.publish(BrowserOpenFailed, { mcpName, url: result.authorizationUrl }).pipe(Effect.ignore)
          }),
        )

        // The wait resolves with the code, or rejects when the flow is cancelled
        // (取消认证 → DELETE auth), invalidated by removeAuth, times out, or the
        // provider reported an error at the callback. A cancelled authentication
        // is not a server error — the Exit keeps the rejection as a graceful
        // failed status carrying the real reason: Effect.promise would die as a
        // defect and show up as HTTP 500, and a hardcoded message would hide the
        // provider's error (review finding).
        const codeResult = yield* Effect.exit(
          Effect.tryPromise({
            try: () => callbackPromise,
            catch: (error) => (error instanceof Error ? error : new Error(String(error))),
          }),
        )
        if (Exit.isFailure(codeResult)) {
          yield* auth.clearOAuthState(mcpName)
          const error = Cause.squash(codeResult.cause)
          return {
            status: "failed",
            error: error instanceof Error ? error.message : String(error),
          } satisfies Status
        }
        const code = codeResult.value

        const storedState = yield* auth.getOAuthState(mcpName)
        if (storedState !== result.oauthState) {
          yield* auth.clearOAuthState(mcpName)
          return { status: "failed", error: "OAuth state mismatch - potential CSRF attack" } satisfies Status
        }
        yield* auth.clearOAuthState(mcpName)
        return yield* finishAuth(mcpName, code)
      }).pipe(Effect.onExit(() => Effect.sync(() => McpOAuthCallback.endAuthFlow())))
    })

    const finishAuth = Effect.fn("MCP.finishAuth")(function* (mcpName: string, authorizationCode: string) {
      return yield* finishAuthFlow(mcpName, authorizationCode).pipe(
        // Manual auth flows hold no startup lease and register no pending, so
        // nothing else ends their listener: close it when no flow still needs
        // it. The auto flow still holds its own lease at this point, making
        // this a no-op until authenticateInner exits (review finding).
        Effect.onExit(() => Effect.sync(() => McpOAuthCallback.stopIfIdle())),
      )
    })

    const finishAuthFlow = Effect.fnUntraced(function* (mcpName: string, authorizationCode: string) {
      yield* requireMcpConfig(mcpName)
      const authKey = yield* authCoalesceKey(mcpName)
      // Snapshot the generation: a removeAuth landing DURING the token
      // exchange already removed the credentials, and the SDK's provider
      // callbacks write fresh tokens as part of the exchange — the cancel must
      // win, so the post-exchange check re-removes them (review finding).
      const generation = oauthGenerations.get(authKey) ?? 0
      const transport = pendingOAuthTransports.get(authKey)
      if (!transport) {
        // A concurrent removeAuth took the transport, or the flow was
        // cancelled during startAuth and cleaned up: a graceful failure, not
        // a defect (HTTP 500) (review finding).
        return { status: "failed", error: `No pending OAuth flow for MCP server: ${mcpName}` } satisfies Status
      }

      const result = yield* Effect.exit(
        Effect.tryPromise({
          try: () => transport.finishAuth(authorizationCode).then(() => true as const),
          catch: (error) => (error instanceof Error ? error : new Error(String(error))),
        }),
      )
      if (Exit.isFailure(result)) {
        const error = Cause.squash(result.cause)
        return {
          status: "failed",
          error: error instanceof Error ? error.message : String(error),
        } satisfies Status
      }

      if ((oauthGenerations.get(authKey) ?? 0) !== generation) {
        // The exchange wrote tokens after removeAuth removed them — drop them
        // again so the cancelled flow leaves no credentials behind.
        pendingOAuthTransports.delete(authKey)
        yield* auth.remove(mcpName)
        return { status: "failed", error: "Authorization cancelled" } satisfies Status
      }

      yield* auth.clearCodeVerifier(mcpName)
      pendingOAuthTransports.delete(authKey)

      const mcpConfig = yield* requireMcpConfig(mcpName)

      // The exchange wrote fresh tokens and this completion still has to run
      // a full create connect (seconds): a removeAuth landing in that window
      // must still win — createAndStore validates the generation after the
      // connect and refuses to store what the cancelled flow produced
      // (review finding).
      return yield* createAndStore(mcpName, mcpConfig, () => (oauthGenerations.get(authKey) ?? 0) !== generation)
    })

    const removeAuth = Effect.fn("MCP.removeAuth")(function* (mcpName: string) {
      // Invalidate any in-flight authenticate for this instance's entry of the
      // name: a cancel landing during startAuth has nothing registered yet, so
      // the generation bump is what the flow's post-startAuth checkpoint reads
      // (see authenticateInner).
      const authKey = yield* authCoalesceKey(mcpName)
      oauthGenerations.set(authKey, (oauthGenerations.get(authKey) ?? 0) + 1)
      yield* auth.remove(mcpName)
      McpOAuthCallback.cancelPending(authKey)
      pendingOAuthTransports.delete(authKey)
      // Same manual-flow listener hygiene as finishAuth: cancelPending only
      // stops when a pending existed, and the manual flow never registered
      // one (review finding).
      McpOAuthCallback.stopIfIdle()
    })

    const supportsOAuth = Effect.fn("MCP.supportsOAuth")(function* (mcpName: string) {
      const mcpConfig = yield* requireMcpConfig(mcpName)
      return mcpConfig.type === "remote" && mcpConfig.oauth !== false
    })

    const hasStoredTokens = Effect.fn("MCP.hasStoredTokens")(function* (mcpName: string) {
      const entry = yield* auth.get(mcpName)
      return !!entry?.tokens
    })

    const getAuthStatus = Effect.fn("MCP.getAuthStatus")(function* (mcpName: string) {
      const entry = yield* auth.get(mcpName)
      if (!entry?.tokens) return "not_authenticated"
      const expired = yield* auth.isTokenExpired(mcpName)
      return expired ? "expired" : "authenticated"
    })

    return Service.of({
      status,
      statusSnapshot,
      statusOf,
      clients,
      tools,
      toolCollections,
      prompts,
      resources,
      add,
      connect,
      disconnect,
      remove,
      definitions,
      getPrompt,
      readResource,
      startAuth,
      authStart,
      authenticate,
      finishAuth,
      removeAuth,
      supportsOAuth,
      hasStoredTokens,
      getAuthStatus,
    })
  }),
)

export type AuthStatus = "authenticated" | "expired" | "not_authenticated"

// --- Per-service runtime ---

export const defaultLayer = layer.pipe(
  Layer.provide(McpAuth.defaultLayer),
  Layer.provide(EventV2Bridge.defaultLayer),
  Layer.provide(Config.defaultLayer),
  Layer.provide(CrossSpawnSpawner.defaultLayer),
  Layer.provide(FSUtil.defaultLayer),
)

export const node = LayerNode.make(layer, [CrossSpawnSpawner.node, McpAuth.node, EventV2Bridge.node, Config.node])

export * as MCP from "."
