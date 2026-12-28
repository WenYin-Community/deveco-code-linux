// OS notification delivery for the TUI.
// Backend selection, ghostty OSC 9 formatter, and osascript arg builder adapted
// from @mohak34/opencode-notifier (MIT), https://github.com/mohak34/opencode-notifier.
// Re-scoped to deveco defaults; KDE jump-back and per-event config intentionally omitted.

import { execFile } from "node:child_process"
import { existsSync } from "node:fs"
import { platform as osPlatform } from "node:os"
import { win32 } from "node:path"
import { promisify } from "node:util"
import type { TuiConfig } from "./config"
import {
  openToastShim,
  TOAST_SHIM_BACKEND,
  type ToastActivation,
  type ToastChoice,
  type ToastShim,
} from "./notify-shim"

// Only osascript and OSC 9 require a fallback title.
export const NOTIFIER_DEFAULT_TITLE = "DevEco Code"
export const NOTIFIER_AUMID = "DevEcoCode.Tui"

export interface NotifierNotifyOptions {
  title?: string
  heroPath?: string
  event?: string
  scenario?: string
  /** Routes the notification back to a session (Windows shim only). */
  sessionId?: string
  /** Permission/elicitation id; also the shim toast tag. */
  requestId?: string
  /** The Windows shim renders up to five permission buttons. */
  choices?: ToastChoice[]
}

export interface Notifier {
  notify(message: string, opts?: NotifierNotifyOptions): Promise<boolean>
  /** Closes the toast for [key] after the request resolved in the TUI. */
  close?(key: string): void
  dispose?(): void
}

export interface NotifierDeps {
  execFile?: (cmd: string, args: string[], options?: { windowsHide?: boolean; timeout?: number }) => Promise<string>
  stdoutWrite?: (data: string) => boolean | void
  platform?: () => string
  env?: NodeJS.ProcessEnv
  /** Injected shim (tests); undefined lets the factory open the real DLL lazily. */
  shim?: ToastShim | null
  /** Opens the real shim on first use; tests inject this to count/deny opens. */
  openShim?: () => ToastShim | null
  /** Receives button/text activations from the shim. */
  onToastActivated?: (activation: ToastActivation) => void
  log?: (detail: string) => void
  onFailure?: (failure: DeliveryFailure) => void
}

export type DeliveryFailure = "notifications-disabled" | "toast-failed"

export function sanitizeGhosttyField(value: string): string {
  return value.replace(/[;\x07\x1b\n\r]/g, "")
}

export function formatGhosttyNotificationSequence(
  title: string,
  message: string,
  env: NodeJS.ProcessEnv = process.env,
): string {
  const escapedTitle = sanitizeGhosttyField(title)
  const escapedMessage = sanitizeGhosttyField(message)
  const payload = `\x1b]9;${escapedTitle}: ${escapedMessage}\x07`
  if (env.TMUX) return `\x1bPtmux;\x1b${payload}\x1b\\`
  return payload
}

export function buildOsascriptNotificationArgs(title: string, message: string): string[] {
  return [
    "-e",
    "on run argv\n display notification (item 1 of argv) with title (item 2 of argv)\nend run",
    // Stop option parsing so a message starting with -e cannot become AppleScript.
    "--",
    message,
    title,
  ]
}

// Invalid images can fail the entire WinRT toast. Fall back to text only.
const WINDOWS_TOAST_IMAGE_EXTENSIONS = new Set([".png", ".jpg", ".jpeg", ".gif"])

export function resolveWindowsToastImage(
  path: string | undefined,
  exists: (path: string) => boolean = existsSync,
): string | undefined {
  if (!path) return undefined
  if (!WINDOWS_TOAST_IMAGE_EXTENSIONS.has(win32.extname(path).toLowerCase())) return undefined
  if (!exists(path)) return undefined
  return path
}

export interface WindowsToastStyle {
  heroPath?: string
  event?: string
  scenario?: string
}

const TOAST_EVENTS = new Set(["default", "question", "permission", "error", "done", "subagent_done"])

const pexecFile = promisify(execFile)

type NotifierExec = (cmd: string, args: string[], options?: { windowsHide?: boolean; timeout?: number }) => Promise<string>

interface NotifierContext {
  config: Pick<TuiConfig.Resolved, "attention">
  env: NodeJS.ProcessEnv
  exec: NotifierExec
  stdoutWrite: (data: string) => void
  getPlatform: () => string
  log: (detail: string) => void
  onFailure: ((failure: DeliveryFailure) => void) | undefined
  // undefined = not opened yet; null = opened and absent (do not retry).
  shim: ToastShim | null | undefined
  openShim: () => ToastShim | null
}

export function createTuiNotifier(
  config: Pick<TuiConfig.Resolved, "attention">,
  deps: NotifierDeps = {},
): Notifier {
  const ctx: NotifierContext = {
    config,
    env: deps.env ?? process.env,
    exec: deps.execFile ?? defaultExec,
    stdoutWrite: deps.stdoutWrite ?? ((data: string) => void process.stdout.write(data)),
    getPlatform: deps.platform ?? osPlatform,
    log: deps.log ?? ((detail: string) => console.debug("attention delivery", detail)),
    onFailure: deps.onFailure,
    shim: deps.shim,
    openShim: () =>
      deps.openShim
        ? deps.openShim()
        : openToastShim({
            aumid: NOTIFIER_AUMID,
            onActivated: deps.onToastActivated,
            log: (detail: string) => ctx.log(detail),
          }),
  }
  return {
    notify: (message, opts) => deliver(ctx, message, opts),
    close(key) {
      ctx.shim?.close(key)
    },
    dispose() {
      ctx.shim?.dispose()
      ctx.shim = null
    },
  }
}

const defaultExec: NotifierExec = async (cmd, args, options) =>
  (await pexecFile(cmd, args, options)).stdout?.toString() ?? ""

interface DeliveryOutcome {
  backend: string
  ok: boolean
  detail?: string
  failure?: DeliveryFailure
}

async function deliver(
  ctx: NotifierContext,
  message: string,
  opts: NotifierNotifyOptions | undefined,
): Promise<boolean> {
  const title = opts?.title
  const style: WindowsToastStyle = {
    heroPath: opts?.heroPath,
    event: opts?.event,
    scenario: opts?.scenario,
  }
  const system = resolveSystem(ctx.config.attention.notification_system, ctx.getPlatform())
  const outcome = await attemptDelivery(ctx, {
    system,
    title,
    message,
    style,
    opts,
    timeout: ctx.config.attention.timeout,
  })
  logDelivery(ctx, outcome, style)
  if (!outcome.ok && outcome.failure) reportFailure(ctx, outcome.failure)
  return outcome.ok
}

interface DeliveryRequest {
  system: string | undefined
  title: string | undefined
  message: string
  style: WindowsToastStyle
  opts: NotifierNotifyOptions | undefined
  timeout: number | undefined
}

// On Windows, older configs use osascript to select native notifications.
function resolveSystem(requested: string | undefined, platform: string): string | undefined {
  if (requested === "osascript" && platform === "win32") return "winrt"
  return requested ?? (platform === "win32" ? "winrt" : undefined)
}

async function attemptDelivery(ctx: NotifierContext, request: DeliveryRequest): Promise<DeliveryOutcome> {
  try {
    return await dispatchDelivery(ctx, request)
  } catch (error) {
    console.debug("failed to send notification", { error })
    return {
      backend: request.system ?? ctx.getPlatform(),
      ok: false,
      detail: `error="${summarizeDetail(describeError(error))}"`,
    }
  }
}

async function dispatchDelivery(ctx: NotifierContext, request: DeliveryRequest): Promise<DeliveryOutcome> {
  if (request.system === "winrt") return sendWinrt(ctx, request)
  if (request.system === "ghostty") {
    return {
      backend: "ghostty",
      ok: await sendGhostty(ctx, request.title ?? NOTIFIER_DEFAULT_TITLE, request.message),
    }
  }
  return sendByPlatform(ctx, request.title, request.message)
}

function sendWinrt(ctx: NotifierContext, request: DeliveryRequest): DeliveryOutcome {
  if (ctx.getPlatform() !== "win32") {
    return { backend: "unsupported", ok: false, detail: `platform=${ctx.getPlatform()}` }
  }
  return (
    sendViaShim(ctx, request.title, request.message, request.timeout, request.style, request.opts) ?? {
      backend: TOAST_SHIM_BACKEND,
      ok: false,
      failure: "toast-failed",
      detail: "engine=shim unavailable",
    }
  )
}

// Allowlist event names to preserve the log format.
function logDelivery(ctx: NotifierContext, outcome: DeliveryOutcome, style: WindowsToastStyle) {
  const event = style.event && TOAST_EVENTS.has(style.event) ? ` event=${style.event}` : ""
  const failure = outcome.failure ? ` failure=${outcome.failure}` : ""
  try {
    ctx.log(`backend=${outcome.backend} ok=${outcome.ok}${event}${failure}${outcome.detail ? ` ${outcome.detail}` : ""}`)
  } catch (error) {
    console.debug("failed to log attention delivery", { error })
  }
}

function reportFailure(ctx: NotifierContext, failure: DeliveryFailure) {
  try {
    ctx.onFailure?.(failure)
  } catch (error) {
    console.debug("failed to report attention delivery hint", { error })
  }
}

async function sendByPlatform(
  ctx: NotifierContext,
  title: string | undefined,
  message: string,
): Promise<DeliveryOutcome> {
  const plat = ctx.getPlatform()
  if (plat === "darwin") {
    return sendOsascript(ctx, title ?? NOTIFIER_DEFAULT_TITLE, message)
  }
  // Other platforms can opt into OSC 9 explicitly.
  console.debug("os notification skipped: unsupported platform", { platform: plat })
  return { backend: "unsupported", ok: false, detail: `platform=${plat}` }
}

async function sendGhostty(ctx: NotifierContext, title: string, message: string): Promise<boolean> {
  ctx.stdoutWrite(formatGhosttyNotificationSequence(title, message, ctx.env))
  return true
}

async function sendOsascript(ctx: NotifierContext, title: string, message: string): Promise<DeliveryOutcome> {
  try {
    await ctx.exec("osascript", buildOsascriptNotificationArgs(title, message))
    return { backend: "osascript", ok: true }
  } catch (error) {
    // Handle errors here to keep notification text out of the shared error log.
    return {
      backend: "osascript",
      ok: false,
      detail: `error="${summarizeDetail(osascriptErrorDetail(error))}"`,
    }
  }
}

// Load the DLL only on first delivery and cache failures.
function ensureShim(ctx: NotifierContext): ToastShim | null {
  if (ctx.shim !== undefined) return ctx.shim
  try {
    ctx.shim = ctx.openShim()
  } catch (error) {
    ctx.log(`shim=open-failed error="${summarizeDetail(describeError(error))}"`)
    ctx.shim = null
  }
  return ctx.shim
}

function sendViaShim(
  ctx: NotifierContext,
  title: string | undefined,
  message: string,
  timeout: number | undefined,
  style: WindowsToastStyle,
  opts: NotifierNotifyOptions | undefined,
): DeliveryOutcome | undefined {
  const shim = ensureShim(ctx)
  if (!shim) return undefined
  // Show() can succeed even when Windows has disabled notifications.
  if (shim.enabled() === false) {
    return {
      backend: TOAST_SHIM_BACKEND,
      ok: false,
      failure: "notifications-disabled",
      detail: "engine=shim setting=disabled",
    }
  }
  const hero = resolveWindowsToastImage(style.heroPath)
  if (style.heroPath && !hero) {
    console.debug("windows toast hero image skipped: unsupported format or missing file", { heroPath: style.heroPath })
  }
  const ok = shim.show({
    title,
    message,
    heroPath: hero,
    event: style.event,
    scenario: style.scenario,
    sessionId: opts?.sessionId,
    requestId: opts?.requestId,
    choices: opts?.choices,
    timeout,
  })
  if (!ok) return undefined
  return { backend: TOAST_SHIM_BACKEND, ok: true, detail: "engine=shim" }
}

// execFile includes notification text in error.message. Use stderr and exit metadata only.
function osascriptErrorDetail(error: unknown): string {
  if (error && typeof error === "object") {
    const hit = error as {
      stderr?: unknown
      killed?: unknown
      signal?: unknown
      code?: unknown
    }
    if (typeof hit.stderr === "string" && hit.stderr.trim()) return hit.stderr
    if (hit.killed === true || typeof hit.signal === "string") return "process killed (timeout)"
    if (typeof hit.code === "number") return `exit ${hit.code}`
    if (typeof hit.code === "string") return hit.code
  }
  return "osascript failed"
}

function describeError(error: unknown): string {
  return error instanceof Error ? error.message : String(error)
}

function summarizeDetail(text: string): string {
  return text.replace(/\s+/g, " ").replaceAll('"', "'").trim().slice(0, 200)
}
