// When Terminal.app sends no DEC 1004 focus events, fall back to the frontmost app.
// XPC can separate the shell from its terminal's process tree, making ancestry unreliable.
// The frontmost app alone cannot identify the window or tab hosting the TUI.

import { dlopen, CString } from "bun:ffi"

export interface DarwinFocusProbeResult {
  // undefined when the probe could not run; callers fail open and deliver.
  focused: boolean | undefined
  reason: string
}

export interface DarwinFocusProbe {
  probe(): Promise<DarwinFocusProbeResult>
}

export interface DarwinFocusApi {
  frontmostBundleId(): string | undefined
}

// A recognized terminal or IDE in front is only an app-level hint.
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
  reason: string
}

export function decideDarwinFocus(api: DarwinFocusApi): DarwinFocusDecision {
  const bundleId = api.frontmostBundleId()
  if (!bundleId) return { focused: false, reason: "no-frontmost" }
  if (TERMINAL_BUNDLE_IDS.has(bundleId)) return { focused: true, reason: "frontmost-terminal" }
  return { focused: false, reason: "frontmost-other" }
}

// Bun returns Objective-C pointers as numbers here.
type LibObjc = {
  objc_getClass(name: Uint8Array): number
  sel_registerName(name: Uint8Array): number
  objc_msgSend(self: number, sel: number): number
}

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
  // Load AppKit to register NSWorkspace. Bun requires a symbol, so bind NSBeep without calling it.
  dlopen("/System/Library/Frameworks/AppKit.framework/AppKit", {
    NSBeep: { args: [], returns: "i32" },
  })
  const libobjc = dlopen("/usr/lib/libobjc.dylib", {
    objc_getClass: { args: ["ptr"], returns: "ptr" },
    sel_registerName: { args: ["ptr"], returns: "ptr" },
    // All selectors used here return pointers.
    objc_msgSend: { args: ["ptr", "ptr"], returns: "ptr" },
  }).symbols as unknown as LibObjc

  const nsworkspaceClass = libobjc.objc_getClass(cString("NSWorkspace"))
  const sharedWorkspaceSel = libobjc.sel_registerName(cString("sharedWorkspace"))
  const frontmostAppSel = libobjc.sel_registerName(cString("frontmostApplication"))
  const bundleIdSel = libobjc.sel_registerName(cString("bundleIdentifier"))
  const utf8Sel = libobjc.sel_registerName(cString("UTF8String"))

  // A CLI has no AppKit event loop. Briefly run CFRunLoop before each query so
  // NSWorkspace processes pending app changes instead of returning stale focus.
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
  // Copy UTF8String before the autoreleased NSString releases its storage.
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
  loadFailed: boolean
}

function probeDarwinFocus(state: DarwinFocusState): Promise<DarwinFocusProbeResult> {
  const api = ensureFocusApi(state)
  if (!api) return Promise.resolve({ focused: undefined, reason: "api-unavailable" })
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
