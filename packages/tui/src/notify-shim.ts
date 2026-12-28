import { CString, dlopen, FFIType, ptr, type Pointer } from "bun:ffi"
import { createHash } from "node:crypto"
import { existsSync } from "node:fs"
import { platform as osPlatform } from "node:os"
import { win32 } from "node:path"
import { resolveNotificationAsset } from "./notification-assets"

// WinRT callbacks run on worker threads that cannot safely enter Bun.
// Pass a null callback and poll for activations on the JS thread.

export interface ToastChoice {
  id: string
  label: string
  reject?: boolean
}

export type ToastActivation = {
  kind: "open" | "answer"
  optionId?: string
  sessionId?: string
  requestId?: string
}

export interface ToastShimOptions {
  title?: string
  message: string
  heroPath?: string
  event?: string
  scenario?: string
  sessionId?: string
  requestId?: string
  choices?: ToastChoice[]
  /** Requested lifetime in seconds (Windows shim via `DevNotifyShowEx`). */
  timeout?: number
}

export interface ToastShim {
  show(options: ToastShimOptions): boolean
  /** Removes the toast for [key] once its request resolved elsewhere. */
  close(key: string): void
  /** NotificationSetting for the app: undefined when unknown. */
  enabled(): boolean | undefined
  dispose(): void
}

export interface ToastShimDeps {
  dllPath?: string
  aumid?: string
  platform?: () => string
  env?: NodeJS.ProcessEnv
  exists?: (path: string) => boolean
  vendorDir?: string
  /** Seam for tests; production resolves the DLL through bun:ffi. */
  load?: (path: string) => ShimLibrary
  onActivated?: (activation: ToastActivation) => void
  log?: (detail: string) => void
}

const POLL_INTERVAL_MS = 200
const POLL_BUFFER_SIZE = 8192
// WinRT rejects tags longer than 64 UTF-16 code units.
const MAX_TAG_LENGTH = 64
// The shim retains oversized activations until the poll buffer can fit them.
const POLL_BUFFER_MAX = 1 << 20
const MAX_ACTIONS = 5
const TOAST_SCENARIOS = new Set(["default", "reminder", "urgent", "alarm", "incomingCall"])

export const TOAST_SHIM_BACKEND = "winrt-shim"

// Keep the AUMID dependency one-way to avoid a cycle with notify.ts.
export function resolveShimPath(deps: ToastShimDeps = {}): string | undefined {
  const env = deps.env ?? process.env
  const exists = deps.exists ?? existsSync
  const override = env.DEVECO_NOTIFY_SHIM_DLL
  if (override && exists(override)) return override
  return resolveNotificationAsset("notify_shim.dll", deps.vendorDir, exists)
}

export function buildShimToastXml(options: ToastShimOptions, uri: string): string {
  const xmlUri = escapeXmlText(uri)
  const hero = options.heroPath
    ? `<image placement="hero" src="${escapeXmlText(fileUri(options.heroPath))}"/>`
    : ""
  const choices = (options.choices ?? [])
    .filter((choice) => choice.id && choice.label)
    .slice(0, MAX_ACTIONS)
    .map((choice) => {
      // Details opens the same session as a body click without answering.
      const args = choice.id === "details" ? xmlUri : `${xmlUri}&amp;answer=${encodeURIComponent(choice.id)}`
      return `<action content="${escapeXmlText(choice.label)}" activationType="foreground" arguments="${args}"/>`
    })
  const scenario = options.scenario && TOAST_SCENARIOS.has(options.scenario) ? ` scenario="${options.scenario}"` : ""
  const actions = choices.length ? `<actions>${choices.join("")}</actions>` : ""
  return (
    `<toast${scenario} duration="short" launch="${xmlUri}">` +
    `<visual><binding template="ToastGeneric">` +
    (options.title === undefined || options.title === "" ? "" : `<text>${escapeXmlText(options.title)}</text>`) +
    `<text>${escapeXmlText(options.message)}</text>` +
    `${hero}</binding></visual>` +
    // The TUI plays its own audio. WinRT requires audio before actions.
    `<audio silent="true"/>` +
    actions +
    `</toast>`
  )
}

// Hash long tags so requests with a shared prefix keep distinct Action Center entries.
function toastTag(key: string): string {
  if (key.length <= MAX_TAG_LENGTH) return key
  return `deveco-${createHash("sha256").update(key).digest("hex").slice(0, 40)}`
}

export function parseActivation(argumentsValue: string): ToastActivation {
  const start = argumentsValue.indexOf("?")
  const query = new URLSearchParams(start === -1 ? "" : argumentsValue.slice(start + 1))
  const sessionId = query.get("sessionId") ?? undefined
  const requestId = query.get("requestId") ?? undefined
  const answer = query.get("answer")
  if (answer) return { kind: "answer", optionId: answer, sessionId, requestId }
  return { kind: "open", sessionId, requestId }
}

const SHIM_SYMBOLS = {
  DevNotifyInit: { args: [FFIType.ptr], returns: FFIType.i32 },
  DevNotifyShow: { args: [FFIType.ptr, FFIType.ptr, FFIType.ptr, FFIType.ptr], returns: FFIType.i64 },
  DevNotifyShowEx: {
    args: [FFIType.ptr, FFIType.ptr, FFIType.ptr, FFIType.ptr, FFIType.i64],
    returns: FFIType.i64,
  },
  DevNotifyPoll: { args: [FFIType.ptr, FFIType.i32], returns: FFIType.i32 },
  DevNotifyClose: { args: [FFIType.i64], returns: FFIType.i32 },
  DevNotifySetting: { args: [], returns: FFIType.i32 },
  DevNotifyApiVersion: { args: [], returns: FFIType.i32 },
  DevNotifyLastError: { args: [], returns: FFIType.ptr },
} as const

export interface ShimLibrary {
  symbols: {
    DevNotifyInit: (aumid: Pointer) => number
    DevNotifyShow: (xml: Pointer, tag: Pointer, callback: Pointer | null, user: Pointer | null) => bigint
    DevNotifyShowEx: (
      xml: Pointer,
      tag: Pointer,
      callback: Pointer | null,
      user: Pointer | null,
      expiration: bigint,
    ) => bigint
    DevNotifyPoll: (buffer: Pointer, capacity: number) => number
    DevNotifyClose: (handle: bigint) => number
    DevNotifySetting: () => number
    DevNotifyApiVersion: () => number
    DevNotifyLastError: () => Pointer | null
  }
  close(): void
}

// Cleanup must not mask an initialization failure.
function closeQuietly(library: ShimLibrary) {
  try {
    library.close()
  } catch {
    // The mapping stays until process exit; nothing else can be released here.
  }
}

function utf8(value: string): Buffer {
  return Buffer.from(value + "\0", "utf8")
}

export function openToastShim(deps: ToastShimDeps = {}): ToastShim | null {
  if ((deps.platform ?? osPlatform)() !== "win32") return null
  const dllPath = resolveShimPath(deps)
  if (!dllPath) {
    deps.log?.("shim=absent reason=not-found")
    return null
  }
  const log = deps.log ?? (() => {})
  const library = loadShim(deps, dllPath, log)
  if (!library) return null
  if (!initShim(library, deps.aumid ?? "DevEcoCode.Tui", log)) return null
  return createShim(library, deps, log)
}

function loadShim(deps: ToastShimDeps, dllPath: string, log: (detail: string) => void): ShimLibrary | null {
  try {
    return (deps.load ?? ((path: string) => dlopen(path, SHIM_SYMBOLS) as unknown as ShimLibrary))(dllPath)
  } catch (error) {
    log(`shim=load-failed error="${summarize(error)}"`)
    return null
  }
}

// Reject incompatible DLLs before calling the notification API.
function initShim(library: ShimLibrary, aumid: string, log: (detail: string) => void): boolean {
  let version = -1
  try {
    version = library.symbols.DevNotifyApiVersion()
  } catch {
    // Missing symbol: keep -1 so the mismatch line names the reason.
  }
  if (version !== 2) {
    log(`shim=abi-mismatch version=${version}`)
    closeQuietly(library)
    return false
  }
  try {
    if (library.symbols.DevNotifyInit(ptr(utf8(aumid))) !== 0) {
      log("shim=init-failed")
      closeQuietly(library)
      return false
    }
  } catch (error) {
    log(`shim=init-failed error="${summarize(error)}"`)
    closeQuietly(library)
    return false
  }
  return true
}

function createShim(library: ShimLibrary, deps: ToastShimDeps, log: (detail: string) => void): ToastShim {
  const handles = new Map<string, bigint>()
  let disposed = false
  const polling = startPolling(library, deps, log, () => disposed)
  return {
    show(options) {
      return showToast(library, handles, log, options, () => disposed)
    },
    close(key) {
      if (!disposed) closeToast(library, handles, key)
    },
    enabled() {
      return readSetting(library)
    },
    dispose() {
      if (disposed) return
      disposed = true
      polling.stop()
      for (const handle of handles.values()) closeHandle(library, handle)
      // Keep the DLL loaded until process exit. WinRT may still invoke late callbacks.
      handles.clear()
    },
  }
}

function showToast(
  library: ShimLibrary,
  handles: Map<string, bigint>,
  log: (detail: string) => void,
  options: ToastShimOptions,
  isDisposed: () => boolean,
): boolean {
  if (isDisposed()) return false
  try {
    // Replace repeated session events while keeping distinct prompts separate.
    const key = toastKeyFor(options)
    // Closing by tag after replacement would remove the new toast.
    closePrevious(library, handles, key)
    const handle = showNativeToast(library, options, key)
    if (handle <= 0n) {
      log(`shim=show-failed error="${lastError(library)}"`)
      return false
    }
    handles.set(key, handle)
    return true
  } catch (error) {
    log(`shim=show-failed error="${summarize(error)}"`)
    return false
  }
}

function toastKeyFor(options: ToastShimOptions): string {
  return toastTag(options.requestId || `${options.sessionId ?? "none"}:${options.event ?? "default"}`)
}

function showNativeToast(library: ShimLibrary, options: ToastShimOptions, key: string): bigint {
  // The IDE owns the deveco-attention scheme.
  const query = new URLSearchParams()
  if (options.sessionId) query.set("sessionId", options.sessionId)
  if (options.requestId) query.set("requestId", options.requestId)
  const suffix = query.toString()
  const uri = `deveco-tui-attention://open${suffix ? `?${suffix}` : ""}`
  // Keep both buffers alive until the synchronous native call copies them.
  const xml = utf8(buildShimToastXml(options, uri))
  const tag = utf8(key)
  // `show_ex` is always exported; timeout 0 means "no expiry".
  const expiration =
    options.timeout === undefined
      ? 0n
      : BigInt(Math.floor(Date.now() / 1000) + Math.max(1, Math.floor(options.timeout)))
  return expiration > 0n
    ? library.symbols.DevNotifyShowEx(ptr(xml), ptr(tag), null, null, expiration)
    : library.symbols.DevNotifyShow(ptr(xml), ptr(tag), null, null)
}

function closePrevious(library: ShimLibrary, handles: Map<string, bigint>, key: string) {
  const previous = handles.get(key)
  if (previous === undefined) return
  handles.delete(key)
  closeHandle(library, previous)
}

function closeToast(library: ShimLibrary, handles: Map<string, bigint>, key: string) {
  const tag = toastTag(key)
  const handle = handles.get(tag)
  if (handle === undefined) return
  handles.delete(tag)
  closeHandle(library, handle)
}

function closeHandle(library: ShimLibrary, handle: bigint) {
  try {
    library.symbols.DevNotifyClose(handle)
  } catch {
    // The entry is already gone from the Action Center.
  }
}

function readSetting(library: ShimLibrary): boolean | undefined {
  try {
    const setting = library.symbols.DevNotifySetting()
    return setting === 0 ? true : setting > 0 ? false : undefined
  } catch {
    return undefined
  }
}

function lastError(library: ShimLibrary): string {
  try {
    const pointer = library.symbols.DevNotifyLastError()
    return pointer ? new CString(pointer).toString() : "unknown"
  } catch {
    return "unknown"
  }
}

type PollState = {
  buffer: Uint8Array
  capacity: number
  overflowLogged: boolean
}

function startPolling(
  library: ShimLibrary,
  deps: ToastShimDeps,
  log: (detail: string) => void,
  isDisposed: () => boolean,
): { stop: () => void } {
  const state: PollState = {
    buffer: new Uint8Array(POLL_BUFFER_SIZE),
    capacity: POLL_BUFFER_SIZE,
    overflowLogged: false,
  }
  const timer = setInterval(() => pollOnce(library, deps, log, state, isDisposed), POLL_INTERVAL_MS)
  // A notification timer must not keep the process alive on its own.
  ;(timer as { unref?: () => void }).unref?.()
  return { stop: () => clearInterval(timer) }
}

function pollOnce(
  library: ShimLibrary,
  deps: ToastShimDeps,
  log: (detail: string) => void,
  state: PollState,
  isDisposed: () => boolean,
) {
  if (isDisposed()) return
  try {
    const size = library.symbols.DevNotifyPoll(ptr(state.buffer), state.buffer.length)
    if (size === -1) {
      growPollBuffer(state, log)
      return
    }
    if (size <= 0) return
    state.overflowLogged = false
    deps.onActivated?.(readActivation(state.buffer, size))
  } catch (error) {
    log(`shim=poll-failed error="${summarize(error)}"`)
  }
}

// On -1 the shim retains the event, blocking later activations until the buffer fits.
function growPollBuffer(state: PollState, log: (detail: string) => void) {
  if (state.capacity >= POLL_BUFFER_MAX) {
    if (state.overflowLogged) return
    state.overflowLogged = true
    log(`shim=poll-overflow capacity=${state.capacity}`)
    return
  }
  state.capacity = Math.min(state.capacity * 2, POLL_BUFFER_MAX)
  state.buffer = new Uint8Array(state.capacity)
  log(`shim=poll-grow capacity=${state.capacity}`)
}

function readActivation(buffer: Uint8Array, size: number): ToastActivation {
  // The shared ABI returns arguments\0input\0. Only the arguments belong to the TUI.
  const raw = Buffer.from(buffer.buffer, 0, size)
  const separator = raw.indexOf(0)
  return parseActivation(raw.toString("utf8", 0, separator === -1 ? size : separator))
}

function fileUri(path: string): string {
  const located = win32.isAbsolute(path) ? path : win32.resolve(path)
  const normalized = located.replace(/\\/g, "/")
  const absolute = /^[A-Za-z]:/.test(normalized) ? `/${normalized}` : normalized
  return `file://${absolute
    .split("/")
    .map((segment) => encodeURIComponent(segment).replace(/%3A/gi, ":"))
    .join("/")}`
}

function escapeXmlText(value: string): string {
  return value
    .replaceAll("&", "&amp;")
    .replaceAll("<", "&lt;")
    .replaceAll(">", "&gt;")
    .replaceAll('"', "&quot;")
}

function summarize(error: unknown): string {
  return (error instanceof Error ? error.message : String(error)).replace(/\s+/g, " ").replaceAll('"', "'").slice(0, 200)
}
