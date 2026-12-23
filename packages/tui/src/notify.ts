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

// Fallback for backends whose protocol requires a title (osascript, Ghostty
// OSC 9). Windows toasts never show it: the shell's AUMID header already
// identifies the product, so an untitled notification is a single-line toast
// there.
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
  // Delivery diagnostics. The running TUI passes a sink that writes to
  // deveco.log; console.debug is not captured there.
  log?: (detail: string) => void
  // Best-effort hook for user-visible hints (the TUI raises a toast) when the
  // OS backend cannot deliver at all. Throttling is the caller's job.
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
    // "--" ends option parsing. Without it a message beginning with "-e …"
    // would be consumed as another AppleScript statement — including
    // "do shell script" — instead of an argument.
    "--",
    message,
    title,
  ]
}

// Raster images only: WinRT cannot render an .ico, and a path it cannot read
// makes Show() throw, which would drop the whole notification. Images stay
// optional so an unusable path degrades to a text-only toast.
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

// Mutable state and injected dependencies shared by the backend senders. Kept in
// one object so the senders can live at module scope instead of nesting inside a
// factory, which is what made the factory far too large to review.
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
    // Resolved on the first notification that actually asks for OS delivery.
    // Opening here would load and initialize the DLL even when the global
    // switch is off, and a throwing load must not escape the factory.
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
  // Extra key=value fields for the delivery log, e.g. `engine=shim setting=Enabled`.
  detail?: string
  // Set when the failure is actionable enough for a user-visible hint.
  failure?: DeliveryFailure
}

async function deliver(
  ctx: NotifierContext,
  message: string,
  opts: NotifierNotifyOptions | undefined,
): Promise<boolean> {
  // Title is per-backend optional: the shim's Windows toast drops the line when
  // absent (the shell's AUMID header carries the brand); every other backend's
  // protocol requires a title segment, resolved from NOTIFIER_DEFAULT_TITLE at
  // its call site.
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

// Windows has a single backend: the in-process notify_shim.dll. Its XML is what
// can express the hero, scenario, Tag/Group and expiration. `osascript` remains
// a legacy alias for `winrt` on Windows.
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

// One line per delivery attempt: the TUI has no console bridge, so this is the
// only way a "why did no toast appear" report can be answered. A broken sink
// must not change the delivery result. The event name is allowlisted so a
// caller-supplied value cannot break the key=value format.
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

// Platform fallback when no explicit backend was selected. Windows has no
// fallback: the in-process shim is the only path, so an absent shim drops the
// notification with a delivery-log failure. No modal popup fallback either.
async function sendByPlatform(
  ctx: NotifierContext,
  title: string | undefined,
  message: string,
): Promise<DeliveryOutcome> {
  const plat = ctx.getPlatform()
  if (plat === "darwin") {
    return sendOsascript(ctx, title ?? NOTIFIER_DEFAULT_TITLE, message)
  }
  // DevEco Code ships on Windows and macOS only: on Linux or any other
  // platform the OS notification is dropped. `ghostty` can still be selected
  // explicitly via `attention.notification_system`.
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
    // Never let the rejection reach the shared catch in deliver(): node's
    // execFile error message embeds the full command line, and for this
    // backend the command line contains the notification text.
    return {
      backend: "osascript",
      ok: false,
      detail: `error="${summarizeDetail(osascriptErrorDetail(error))}"`,
    }
  }
}

// In-process delivery through notify_shim.dll. Returns undefined when the shim
// is absent or refused the toast; Windows has no shell fallback.
// attention.timeout is applied through dev_notify_show_ex when the library
// advertises DEV_NOTIFY_CAP_EXPIRY.
// Opens the native shim on first use and caches the outcome: `undefined` means
// "not tried yet", `null` means "absent, do not retry". Deliberately lazy so a
// TUI started with notifications turned off never extracts or loads the DLL.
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
  // Show() succeeds even when Windows suppresses the toast; report the setting
  // instead of logging a false success.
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

// execFile rejects with `.message` set to the whole command line, which for
// osascript contains the notification text. Only the child's own stderr and the
// exit/signal metadata are safe to log; if none is available, say so without
// echoing the message.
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

// Keep one delivery log line per attempt: collapse whitespace and strip double
// quotes so an exception message cannot break the key=value format.
function summarizeDetail(text: string): string {
  return text.replace(/\s+/g, " ").replaceAll('"', "'").trim().slice(0, 200)
}
