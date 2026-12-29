import { cmd } from "@/cli/cmd/cmd"
import { Rpc } from "@/util/rpc"
import { type rpc } from "../tui/worker"
import path from "path"
import { fileURLToPath } from "url"
import { UI } from "@/cli/ui"
import { errorMessage } from "@opencode-ai/tui/util/error"
import { withTimeout } from "@/util/timeout"
import { withNetworkOptions, resolveNetworkOptionsNoConfig, type NetworkOptions } from "@/cli/network"
import { Filesystem } from "@/util/filesystem"
import type { GlobalEvent } from "@opencode-ai/sdk/v2"
import type { EventSource } from "@opencode-ai/tui/context/sdk"
import { currentLanguage } from "@opencode-ai/tui/i18n"
import { CLIENT_LANGUAGE_HEADER } from "@/plugin/deveco/client-language"
import { writeHeapSnapshot } from "v8"
import {
  DEVECO_PROCESS_ROLE,
  DEVECO_RUN_ID,
  ensureRunID,
  sanitizedProcessEnv,
} from "@opencode-ai/core/util/opencode-process"
import { validateSession } from "../tui/validate-session"
import { findDevEcoHomes, isDevEcoHome, loadSavedDevEcoHome, resolveDevEcoHome, saveDevEcoHome } from "@/tool/lib/env"
import { trustPrompt } from "@/cli/trust"
import { win32InstallCtrlCGuard } from "@opencode-ai/tui/terminal-win32"
import { ensureMainlandChinaCliAccess } from "@/cli/deveco-region"
import { checkPendingUpgrade } from "@/cli/upgrade"

declare global {
  const DEVECO_WORKER_PATH: string
}

type RpcClient = ReturnType<typeof Rpc.client<typeof rpc>>

export function createWorkerFetch(client: RpcClient): typeof fetch {
  const fn = async (input: RequestInfo | URL, init?: RequestInit): Promise<Response> => {
    const request = new Request(input, init)
    const body = request.body ? await request.text() : undefined
    // Read per call: the user can switch language in the dialog without a restart.
    const language = currentLanguage()
    if (language && !request.headers.has(CLIENT_LANGUAGE_HEADER)) request.headers.set(CLIENT_LANGUAGE_HEADER, language)
    const result = await client.call("fetch", {
      url: request.url,
      method: request.method,
      headers: Object.fromEntries(request.headers.entries()),
      body,
    })
    return new Response(result.body, {
      status: result.status,
      headers: result.headers,
    })
  }
  return fn as typeof fetch
}

function createEventSource(client: RpcClient): EventSource {
  return {
    subscribe: async (handler) => {
      return client.on<GlobalEvent>("global.event", (e) => {
        handler(e)
      })
    },
  }
}

async function registerDevEcoTuiExtensionsForClient(client: RpcClient): Promise<void> {
  const { registerDevEcoTuiExtensions } = await import("@/cli/deveco-ui/register")
  registerDevEcoTuiExtensions({
    onToolImprovementEnabledChange: async (enabled) => {
      await client.call("setAnalyticsMagpieEnabled", { enabled }).catch(() => {})
    },
    onToolAnalyticsEnabledChange: async (enabled) => {
      await client.call("setAnalyticsEnabled", { enabled }).catch(() => {})
    },
  })
}

async function target() {
  if (typeof DEVECO_WORKER_PATH !== "undefined") return DEVECO_WORKER_PATH
  const dist = new URL("./cli/tui/worker.js", import.meta.url)
  if (await Filesystem.exists(fileURLToPath(dist))) return dist
  return new URL("../tui/worker.ts", import.meta.url)
}

async function input(value?: string) {
  const piped = process.stdin.isTTY ? undefined : await Bun.stdin.text()
  if (!value) return piped
  if (!piped) return value
  return piped + "\n" + value
}

export function resolveThreadDirectory(project?: string, envPWD = process.env.PWD, cwd = process.cwd()) {
  const root = Filesystem.resolve(envPWD ?? cwd)
  if (project) return Filesystem.resolve(path.isAbsolute(project) ? project : path.join(root, project))
  return Filesystem.resolve(cwd)
}

export function resolveModelsDevPath(value: string | undefined, cwd: string) {
  if (!value || path.isAbsolute(value)) return value
  return path.resolve(cwd, value)
}

async function ensureDevEcoHomeForTuiStartup() {
  const configured = process.env.DEVECO_HOME?.trim()
  if (configured) return

  const saved = await loadSavedDevEcoHome()
  if (saved) {
    process.env.DEVECO_HOME = saved
    return
  }
}

type TuiThreadArgs = NetworkOptions & {
  project?: string
  model?: string
  continue?: boolean
  session?: string
  fork?: boolean
  prompt?: string
  agent?: string
  auto?: boolean
  yolo?: boolean
  "dangerously-skip-permissions"?: boolean
}

type TuiTransport = {
  url: string
  fetch: typeof fetch | undefined
  events: EventSource | undefined
}

type TuiConfigValue = Awaited<ReturnType<(typeof import("@/config/tui"))["TuiConfig"]["get"]>>

async function createTuiWorker(directory: string) {
  const file = await target()
  const modelsPath = resolveModelsDevPath(process.env.DEVECO_MODELS_PATH, process.cwd())
  if (modelsPath !== undefined) process.env.DEVECO_MODELS_PATH = modelsPath
  try {
    process.chdir(directory)
  } catch {
    UI.error("Failed to change directory to " + directory)
    return undefined
  }
  const cwd = Filesystem.resolve(process.cwd())
  const worker = new Worker(file, {
    // Small-heap JSC config for the backend worker: GC runs more often in
    // exchange for a lower RSS ceiling on long-lived TUI sessions.
    smol: true,
    env: sanitizedProcessEnv({
      [DEVECO_PROCESS_ROLE]: "worker",
      [DEVECO_RUN_ID]: ensureRunID(),
    }),
  })
  const client = Rpc.client<typeof rpc>(worker)
  const reload = () => {
    client.call("reload", undefined).catch(() => {})
  }
  process.on("SIGUSR2", reload)

  let stopped = false
  const stop = async () => {
    if (stopped) return
    stopped = true
    process.off("SIGUSR2", reload)
    await withTimeout(client.call("shutdown", undefined), 5000).catch(() => {})
    worker.terminate()
  }
  return { client, cwd, stop }
}

async function createTuiTransport(client: RpcClient, args: TuiThreadArgs): Promise<TuiTransport> {
  const network = resolveNetworkOptionsNoConfig(args)
  const external =
    process.argv.includes("--port") ||
    process.argv.includes("--hostname") ||
    process.argv.includes("--mdns") ||
    network.mdns ||
    network.port !== 0 ||
    network.hostname !== "127.0.0.1"
  if (external) {
    return {
      url: (await client.call("server", network)).url,
      fetch: undefined,
      events: undefined,
    }
  }
  return {
    url: "http://opencode.internal",
    fetch: createWorkerFetch(client),
    events: createEventSource(client),
  }
}

async function validateTuiSession(transport: TuiTransport, cwd: string, sessionID?: string): Promise<boolean> {
  try {
    await validateSession({
      url: transport.url,
      sessionID,
      directory: cwd,
      fetch: transport.fetch,
    })
    return true
  } catch (error) {
    UI.error(errorMessage(error))
    process.exitCode = 1
    return false
  }
}

async function runTuiApp(
  client: RpcClient,
  cwd: string,
  transport: TuiTransport,
  args: TuiThreadArgs,
  prompt: string | undefined,
  config: TuiConfigValue,
): Promise<void> {
  const { Effect } = await import("effect")
  const { run } = await import("../tui/layer")
  const { createLegacyTuiPluginHost } = await import("@/plugin/tui/runtime")
  // Register DevEco-specific extensions into the generic TUI package before
  // rendering. This is the only site that bridges deveco → TUI, which keeps
  // TUI free of `deveco` imports (breaks the workspace cycle).
  await registerDevEcoTuiExtensionsForClient(client)
  await Effect.runPromise(
    run({
      url: transport.url,
      async onSnapshot() {
        const tui = writeHeapSnapshot("tui.heapsnapshot")
        const server = await client.call("snapshot", undefined)
        return [tui, server]
      },
      config,
      pluginHost: createLegacyTuiPluginHost(),
      directory: cwd,
      fetch: transport.fetch,
      events: transport.events,
      args: {
        continue: args.continue,
        sessionID: args.session,
        agent: args.agent,
        model: args.model,
        prompt,
        fork: args.fork,
        auto: args.auto || args.yolo || args["dangerously-skip-permissions"],
      },
    }),
  )
}

async function launchTui(args: TuiThreadArgs, directory: string): Promise<void> {
  // Keep ENABLE_PROCESSED_INPUT cleared even if other code flips it.
  // (Important when running under `bun run` wrappers on Windows.)
  const unguard = win32InstallCtrlCGuard()
  try {
    const { TuiConfig } = await import("@/config/tui")
    if (args.fork && !args.continue && !args.session) {
      UI.error("--fork requires --continue or --session")
      process.exitCode = 1
      return
    }
    const runtime = await createTuiWorker(directory)
    if (!runtime) return
    const prompt = await input(args.prompt)
    const config = await TuiConfig.get()
    const transport = await createTuiTransport(runtime.client, args)
    if (!(await validateTuiSession(transport, runtime.cwd, args.session))) return

    setTimeout(() => {
      runtime.client.call("checkUpgradeBackground", undefined).catch(() => {})
    }, 2000).unref?.()

    try {
      await runTuiApp(runtime.client, runtime.cwd, transport, args, prompt, config)
    } finally {
      await runtime.stop()
    }
  } finally {
    try {
      unguard?.()
    } catch {}
  }
  process.exit(0)
}

export const TuiThreadCommand = cmd({
  command: "$0 [project]",
  describe: "start deveco tui",
  builder: (yargs) =>
    withNetworkOptions(yargs)
      .positional("project", {
        type: "string",
        describe: "path to start deveco in",
      })
      .option("model", {
        type: "string",
        alias: ["m"],
        describe: "model to use in the format of provider/model",
      })
      .option("continue", {
        alias: ["c"],
        describe: "continue the last session",
        type: "boolean",
      })
      .option("session", {
        alias: ["s"],
        type: "string",
        describe: "session id to continue",
      })
      .option("fork", {
        type: "boolean",
        describe: "fork the session when continuing (use with --continue or --session)",
      })
      .option("prompt", {
        type: "string",
        describe: "prompt to use",
      })
      .option("agent", {
        type: "string",
        describe: "agent to use",
      })
      .option("auto", {
        type: "boolean",
        describe: "auto-approve permissions that are not explicitly denied (dangerous!)",
        default: false,
      })
      .option("yolo", {
        type: "boolean",
        hidden: true,
        default: false,
      })
      .option("dangerously-skip-permissions", {
        type: "boolean",
        hidden: true,
        default: false,
      }),
  handler: async (args) => {
    await checkPendingUpgrade()

    if (!(await ensureMainlandChinaCliAccess())) return

    await ensureDevEcoHomeForTuiStartup()

    // Show workspace trust prompt before booting the TUI.
    const next = resolveThreadDirectory(args.project)
    // User declined trust — exit normally (no error code); this is a
    // user-initiated choice, not a failure.
    if (!(await trustPrompt(next))) return
    await launchTui(args, next)
  },
})
// scratch
