// macOS focus detection for the TUI.
//
// Terminal.app never emits DEC mode 1004 focus/blur events, so on that host the
// renderer reports focus "unknown" for the whole session — the same hole the
// Windows probe fills. attention.ts only runs this probe when the renderer's
// focus is still "unknown", so hosts that do send 1004 (iTerm2, Ghostty, kitty,
// VS Code) keep their per-tab precision and never reach this code.
//
// NSWorkspace.frontmostApplication is backed by Launch Services, whose
// frontmost-app state only advances when workspace-activation distributed
// notifications are drained on a CFRunLoop. A CLI process runs no loop, so the
// property pins to whatever app was frontmost at framework init and never
// tracks real focus changes — making suppress-when-focused useless. Each probe
// spins the main run loop for ~1ms first (see createDarwinFocusApi) to drain
// pending notifications and read the live frontmost app.
//
// The Windows strategy (foreground window → owning pid → compare against the
// ancestor process chain) does not port to macOS: GUI terminals are
// launchd-launched and host their ptys through separate XPC services, so the
// terminal app is never our process's ancestor, and the setuid `login` between
// us and the terminal blocks libproc anyway. There is no permission-free way
// for a CLI to learn "which terminal window am I running in" on macOS.
//
// What we CAN ask, without any entitlement, is NSWorkspace for the frontmost
// app's bundle identifier. A recognised terminal/IDE frontmost is strong
// evidence the user is looking at a terminal, so we suppress; anything else
// reports blurred so the alert is delivered. The imprecision (another window of
// the same terminal app) is unavoidable and matches what Terminal.app itself
// exposes — it has no per-tab focus signal to be more precise with.
//
// NSWorkspace is an Objective-C class, so reaching it from bun:ffi means the
// ObjC runtime: dlopen AppKit (anchored on a real symbol, since bun:ffi rejects
// an empty symbols object) to register the NSWorkspace class, then
// objc_getClass / sel_registerName / objc_msgSend. sharedWorkspace and
// frontmostApplication return objects; bundleIdentifier returns an NSString*,
// whose UTF8String selector hands back a const char*. A single objc_msgSend
// binding typed as returning ptr covers every call, and CString clones the
// UTF-8 bytes out of the returned pointer into a plain JavaScript string.
//
// As on Windows the rule is "suppress only when provably in front": probe
// failure returns focused: undefined and the caller fails open (delivers).

import { dlopen, CString } from "bun:ffi"

export interface DarwinFocusProbeResult {
  // undefined when the probe could not run; callers fail open and deliver.
  focused: boolean | undefined
  reason: string
}

export interface DarwinFocusProbe {
  probe(): Promise<DarwinFocusProbeResult>
}

// Low-level macOS entry point, injectable for tests.
export interface DarwinFocusApi {
  // Bundle id of the system-wide frontmost app; undefined when there is no
  // frontmost app or AppKit/ObjC failed to load (NSWorkspace.frontmostApplication
  // returns nil for bare menu-bar focus, or the probe could not initialise).
  frontmostBundleId(): string | undefined
}

// Bundle ids of terminal emulators and IDEs whose integrated terminal may host
// us. The probe only runs when the renderer's focus is "unknown" (host lacks
// DEC 1004), so 1004-capable hosts never reach this set in practice — it exists
// to cover the non-1004 hosts, primarily com.apple.Terminal. An unrecognised
// frontmost app reports blurred (fail open / deliver); add ids here when a host
// is confirmed to lack 1004 and should suppress while frontmost.
const TERMINAL_BUNDLE_IDS = new Set([
  "com.apple.Terminal",
  "com.googlecode.iterm2",
  "com.mitchellh.ghostty",
  "net.kovidgoyal.kitty",
  "org.alacritty",
  "dev.warp.Warp-Stable",
  "dev.zed.Zed",
  "com.microsoft.VSCode",
  "com.microsoft.VSCodeInsiders",
])

export type DarwinFocusDecision = {
  focused: boolean
  // Short machine-friendly explanation, written to the focus log.
  reason: string
}

export function decideDarwinFocus(api: DarwinFocusApi): DarwinFocusDecision {
  const bundleId = api.frontmostBundleId()
  if (!bundleId) return { focused: false, reason: "no-frontmost" }
  if (TERMINAL_BUNDLE_IDS.has(bundleId)) return { focused: true, reason: "frontmost-terminal" }
  return { focused: false, reason: "frontmost-other" }
}

// bun:ffi widens pointer results to bigint | Pointer, but Objective-C ids and
// const char* both fit in a double and Bun hands them back as plain numbers.
// Cast once at the dlopen boundary instead of fighting the types at every call.
type LibObjc = {
  objc_getClass(name: Uint8Array): number
  sel_registerName(name: Uint8Array): number
  objc_msgSend(self: number, sel: number): number
}

// CoreFoundation symbols for spinning the main CFRunLoop. Only
// CFRunLoopRunInMode and CFStringCreateWithCString are needed: the mode string
// is built once and reused for every spin.
type LibCoreFoundation = {
  CFStringCreateWithCString(alloc: number, cstr: Uint8Array, encoding: number): number
  CFRunLoopRunInMode(mode: number, seconds: number, returnAfterSourceHandled: number): number
}

function loadApi(): DarwinFocusApi | undefined {
  try {
    return createDarwinFocusApi()
  } catch {
    return undefined
  }
}

function createDarwinFocusApi(): DarwinFocusApi {
  // Force-load AppKit so objc_getClass("NSWorkspace") can resolve the class —
  // a headless bun process does not link AppKit, so the class is unregistered
  // until the framework is pulled in. bun:ffi rejects an empty symbols object,
  // so anchor on NSBeep (a real AppKit C function since macOS 10.0); it is
  // never called, it only makes dlopen pull the framework in.
  dlopen("/System/Library/Frameworks/AppKit.framework/AppKit", {
    NSBeep: { args: [], returns: "i32" },
  })
  const libobjc = dlopen("/usr/lib/libobjc.dylib", {
    objc_getClass: { args: ["ptr"], returns: "ptr" },
    sel_registerName: { args: ["ptr"], returns: "ptr" },
    // One binding covers every selector we call: sharedWorkspace and
    // frontmostApplication return objects, bundleIdentifier returns an
    // NSString*, and UTF8String returns a const char*. All come back in the
    // return register as a pointer, which bun:ffi hands us as a number.
    objc_msgSend: { args: ["ptr", "ptr"], returns: "ptr" },
  }).symbols as unknown as LibObjc

  const nsworkspaceClass = libobjc.objc_getClass(cString("NSWorkspace"))
  const sharedWorkspaceSel = libobjc.sel_registerName(cString("sharedWorkspace"))
  const frontmostAppSel = libobjc.sel_registerName(cString("frontmostApplication"))
  const bundleIdSel = libobjc.sel_registerName(cString("bundleIdentifier"))
  const utf8Sel = libobjc.sel_registerName(cString("UTF8String"))

  // NSWorkspace.frontmostApplication is backed by Launch Services, which only
  // refreshes its frontmost-app state when workspace-activation distributed
  // notifications are processed on a CFRunLoop. A CLI process never runs one,
  // so the property returns a stale value — whatever app was frontmost when the
  // framework last processed events — and stays pinned there for the whole
  // process. That makes suppress-when-focused useless on macOS Terminal.app
  // (the only host that reaches this probe): the first completion after a focus
  // change reads the right app, but every later one reads the same stale value,
  // so notifications either never suppress or never deliver.
  //
  // Spinning the main run loop for a millisecond before each query drains the
  // pending distributed notifications and makes frontmostApplication return the
  // live frontmost app. CFRunLoopRunInMode returns after handling one source or
  // the time limit, so this is a few microseconds when nothing is pending.
  const corefoundation = dlopen("/System/Library/Frameworks/CoreFoundation.framework/CoreFoundation", {
    CFStringCreateWithCString: { args: ["ptr", "ptr", "u32"], returns: "ptr" },
    CFRunLoopRunInMode: { args: ["ptr", "f64", "i32"], returns: "i32" },
  }).symbols as unknown as LibCoreFoundation
  const kCFStringEncodingUTF8 = 0x08000100
  const defaultRunLoopMode = corefoundation.CFStringCreateWithCString(
    0,
    cString("kCFRunLoopDefaultMode"),
    kCFStringEncodingUTF8,
  )
  const spinRunLoop = () => corefoundation.CFRunLoopRunInMode(defaultRunLoopMode, 0.001, 1)

  return {
    frontmostBundleId: () => {
      spinRunLoop()
      return readFrontmostBundleId(libobjc, nsworkspaceClass, sharedWorkspaceSel, frontmostAppSel, bundleIdSel, utf8Sel)
    },
  }
}

// NUL-terminated UTF-8 for the const char* the ObjC runtime expects.
function cString(value: string): Uint8Array {
  const bytes = Buffer.from(value, "utf8")
  const out = new Uint8Array(bytes.length + 1)
  out.set(bytes)
  return out
}

function readFrontmostBundleId(
  libobjc: LibObjc,
  nsworkspaceClass: number,
  sharedWorkspaceSel: number,
  frontmostAppSel: number,
  bundleIdSel: number,
  utf8Sel: number,
): string | undefined {
  if (!nsworkspaceClass) return undefined
  const workspace = libobjc.objc_msgSend(nsworkspaceClass, sharedWorkspaceSel)
  if (!workspace) return undefined
  const runningApp = libobjc.objc_msgSend(workspace, frontmostAppSel)
  if (!runningApp) return undefined
  const nsstring = libobjc.objc_msgSend(runningApp, bundleIdSel)
  if (!nsstring) return undefined
  // UTF8String returns a const char* pointing into the NSString's storage.
  // CString clones the bytes into a JS string immediately, so the result is
  // safe to hold after the (autoreleased) NSString is released.
  const utf8 = libobjc.objc_msgSend(nsstring, utf8Sel)
  if (!utf8) return undefined
  return new CString(utf8).toString()
}

export function createDarwinFocusProbe(deps: { api?: DarwinFocusApi } = {}): DarwinFocusProbe {
  const state: DarwinFocusState = { api: deps.api, loadFailed: false }
  return { probe: () => probeDarwinFocus(state) }
}

interface DarwinFocusState {
  api?: DarwinFocusApi
  // undefined = not loaded yet; load once, remember failure (system dylibs and
  // AppKit don't fail transiently — if dlopen rejects, it will keep rejecting).
  loadFailed: boolean
}

function probeDarwinFocus(state: DarwinFocusState): Promise<DarwinFocusProbeResult> {
  const api = ensureFocusApi(state)
  if (!api) return Promise.resolve({ focused: undefined, reason: "api-unavailable" })
  // Probe failure → undefined → caller fails open (delivers).
  return safeDecideDarwinFocus(api)
}

function ensureFocusApi(state: DarwinFocusState): DarwinFocusApi | undefined {
  if (state.api) return state.api
  if (state.loadFailed) return undefined
  state.api = loadApi()
  state.loadFailed = !state.api
  return state.api
}

function safeDecideDarwinFocus(api: DarwinFocusApi): Promise<DarwinFocusProbeResult> {
  try {
    return Promise.resolve(decideDarwinFocus(api))
  } catch {
    return Promise.resolve({ focused: undefined, reason: "probe-error" })
  }
}
