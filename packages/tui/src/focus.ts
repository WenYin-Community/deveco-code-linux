// Windows focus detection for the TUI.
// opentui never receives DEC mode 1004 focus events on Windows: libuv's console
// input path reads structured INPUT_RECORDs and drops FOCUS_EVENT_RECORD instead
// of translating to \x1b[I/\x1b[O, so focus stays "unknown" for the whole session.
//
// We detect "is the terminal/IDE that launched us currently foreground" from
// window handles: the console window (classic conhost) or its root owner (the
// Windows Terminal / VS Code window that owns a ConPTY), and when neither is
// conclusive, the nearest ancestor process that owns a top-level window.
//
// The root owner must come from GA_ROOTOWNER (3), not GA_ROOT (2). Under
// ConPTY the console window is a hidden-in-practice `PseudoConsoleWindow`
// whose GA_ROOT is itself and whose GA_ROOTOWNER is the Windows Terminal
// window that hosts the tab; using GA_ROOT makes the "console window" branch
// compare against the pseudo window, which is never the foreground window, so
// every delivery looks blurred and nothing is ever suppressed.
//
// A pseudo console also reports IsWindowVisible() = true, so the visible-console
// branch is only trustworthy for a real console window; that is why the class
// name is checked before trusting it.
//
// The rule throughout is "suppress only when provably in front": every
// ambiguous case reports blurred, so the caller delivers an extra alert rather
// than losing a permission or question prompt. A host with several windows is
// ambiguous — the foreground window matching a PID is not enough evidence that
// the user is looking at *our* terminal.
//
// All of it is direct in-process Win32 calls via bun:ffi (same approach as
// terminal-win32.ts) — no powershell, no Add-Type, no WMI. A probe is a few
// microseconds of syscalls, so unlike a spawned-powershell probe there is
// nothing to cache or throttle; callers can probe on every notification.

import { dlopen, JSCallback } from "bun:ffi"

export interface WindowsFocusProbeResult {
  // undefined when the probe could not run; callers fail open and deliver.
  focused: boolean | undefined
  reason: string
}

export interface WindowsFocusProbe {
  probe(): Promise<WindowsFocusProbeResult>
}

// Low-level Win32 entry points, injectable for tests.
export interface WindowsFocusApi {
  // Handle of the current foreground window; 0 when there is none.
  foreground(): number
  // Our console window; 0 when the process has no console to attach to.
  consoleWindow(): number
  // GA_ROOTOWNER of `hwnd`: the top-level window that ultimately owns it.
  rootOwner(hwnd: number): number
  visible(hwnd: number): boolean
  // Window class name; used to recognise the ConPTY `PseudoConsoleWindow`.
  className?(hwnd: number): string
  // Visible, unowned, non-tool top-level windows owned by `pid`.
  processWindows(pid: number): number[]
  // Parent PID of `pid`; 0 when unknown (protected process, exited, query failed).
  parentPid(pid: number): number
  // Activation path only: restore a minimized host and bring it to the front.
  isMinimized?(hwnd: number): boolean
  show?(hwnd: number): void
  setForeground?(hwnd: number): boolean
}

// PROCESS_BASIC_INFORMATION on 64-bit Windows is 48 bytes: 6 pointer-sized
// fields with InheritedFromUniqueProcessId at offset 40 (there is no Reserved3
// slot; a 7-field/56-byte struct makes NtQuery return STATUS_INFO_LENGTH_MISMATCH).
// 32-bit: 24 bytes, offset 20.
const PBI = process.arch === "ia32" ? { size: 24, parentOffset: 20 } : { size: 48, parentOffset: 40 }
const PROCESS_QUERY_LIMITED_INFORMATION = 0x1000
const MAX_WALK_DEPTH = 64
// GA_ROOTOWNER = 3. GA_ROOT = 2 is a different flag and is wrong here: a ConPTY
// console window is its own root, and only its owner is the terminal window.
const GA_ROOTOWNER = 3
const PSEUDO_CONSOLE_CLASS = "PseudoConsoleWindow"
const GW_OWNER = 4
const GWL_EXSTYLE = -20
const WS_EX_TOOLWINDOW = 0x80

export type WindowsFocusDecision = {
  focused: boolean
  // Short machine-friendly explanation, written to the focus log.
  reason: string
}

export function decideWindowsFocus(api: WindowsFocusApi, pid: number): WindowsFocusDecision {
  if (!api.foreground()) return { focused: false, reason: "no-foreground" }
  const host = resolveHostWindow(api, pid)
  if (!host.hwnd) return { focused: false, reason: host.reason }
  return { focused: api.foreground() === host.hwnd, reason: host.reason }
}

// The window a user would call "the terminal we are running in": the terminal
// that owns a ConPTY console, a classic console window, or the nearest ancestor
// process's single top-level window. 0 when the answer is ambiguous.
export function resolveHostWindow(api: WindowsFocusApi, pid: number): { hwnd: number; reason: string } {
  // Classic conhost: the console window itself, or the terminal window that
  // owns it under ConPTY. An HWND comparison beats a PID comparison here —
  // Windows Terminal and VS Code run several windows in one process.
  const conhost = api.consoleWindow()
  if (conhost) {
    const owner = api.rootOwner(conhost)
    if (owner && owner !== conhost) return { hwnd: owner, reason: "console-owner" }
    // A pseudo console is visible as far as IsWindowVisible is concerned but it
    // is not a window the user can look at, so it can only count as the host for
    // a real console window (or when the class is unavailable and we cannot tell).
    const pseudoConsole = api.className?.(conhost) === PSEUDO_CONSOLE_CLASS
    if (!pseudoConsole && api.visible(conhost)) return { hwnd: conhost, reason: "console-window" }
  }

  // Unowned ConPTY (VS Code, WezTerm, Alacritty): the host is the nearest
  // ancestor with a top-level window, and only counts when that window is
  // unambiguous.
  let cur = pid
  for (let i = 0; i < MAX_WALK_DEPTH && cur > 0; i++) {
    const windows = api.processWindows(cur)
    if (windows.length === 1) return { hwnd: windows[0], reason: "host-window" }
    if (windows.length > 1) return { hwnd: 0, reason: `ambiguous-host:${windows.length}` }
    const next = api.parentPid(cur)
    if (next === 0 || next === cur) return { hwnd: 0, reason: "no-host-window" }
    cur = next
  }
  return { hwnd: 0, reason: "walk-depth-exceeded" }
}

export type WindowsRaiseResult = {
  // True when a foreground request was issued (or the host was already in
  // front). SetForegroundWindow's return value cannot confirm success: a
  // background process is often refused with 0 and the shell still moves the
  // window ~300 ms later, so "no host window at all" is the only real failure.
  raised: boolean
  // Short machine-friendly explanation, written to the focus log.
  reason: string
}

// Brings the hosting terminal to the front after a toast activation. Windows
// never does this for us: the toast is shown by this process, but the AUMID has
// no launchable window, so a body click only delivers Activated in-process.
export function raiseHostWindow(api: WindowsFocusApi, pid: number): WindowsRaiseResult {
  const host = resolveHostWindow(api, pid)
  if (!host.hwnd) return { raised: false, reason: host.reason }
  if (api.foreground() === host.hwnd) return { raised: true, reason: `${host.reason}+already-front` }
  if (api.isMinimized?.(host.hwnd)) api.show?.(host.hwnd)
  api.setForeground?.(host.hwnd)
  return { raised: true, reason: host.reason }
}

// Platform gate + lazy Win32 load for the activation path. Returns undefined on
// hosts where raising is not implemented, so callers can log it as skipped.
export function raiseTerminalWindow(platform: string = process.platform): WindowsRaiseResult | undefined {
  if (platform !== "win32") return undefined
  const api = loadApi()
  if (!api) return { raised: false, reason: "api-unavailable" }
  try {
    return raiseHostWindow(api, process.pid)
  } catch {
    return { raised: false, reason: "raise-error" }
  }
}

// bun:ffi widens `ptr` results to `bigint | Pointer`, but Win32 handles fit in a
// double and Bun hands them back as plain numbers. Declare the shapes we rely on
// once here (a single cast at the dlopen boundary) instead of fighting the types
// at every call site.
type User32 = {
  GetForegroundWindow(): number
  GetAncestor(hwnd: number, flags: number): number
  GetWindow(hwnd: number, cmd: number): number
  GetWindowThreadProcessId(hwnd: number, pid: Uint32Array): number
  IsWindowVisible(hwnd: number): number
  GetWindowLongW(hwnd: number, index: number): number
  GetClassNameW(hwnd: number, buffer: Uint16Array, size: number): number
  EnumWindows(callback: number, lparam: number): number
  IsIconic(hwnd: number): number
  ShowWindow(hwnd: number, cmd: number): number
  SetForegroundWindow(hwnd: number): number
}

type Kernel32 = {
  GetConsoleWindow(): number
  OpenProcess(access: number, inherit: number, pid: number): number
  CloseHandle(handle: number): number
}

type NtDll = {
  NtQueryInformationProcess(
    handle: number,
    infoClass: number,
    info: Uint8Array,
    length: number,
    returned: Uint32Array,
  ): number
}

function loadApi(): WindowsFocusApi | undefined {
  if (cachedApi) return cachedApi
  if (cachedApiFailed) return undefined
  try {
    cachedApi = createWindowsFocusApi()
    return cachedApi
  } catch {
    cachedApiFailed = true
    return undefined
  }
}

// System DLLs don't fail transiently: if dlopen rejects once it will keep
// rejecting, so the probe and the activation path share one cached result.
let cachedApi: WindowsFocusApi | undefined
let cachedApiFailed = false

// SW_RESTORE = 9: un-minimize *and* activate.
const SW_RESTORE = 9

function createWindowsFocusApi(): WindowsFocusApi {
  const user32 = dlopen("user32.dll", {
    GetForegroundWindow: { args: [], returns: "ptr" },
    GetAncestor: { args: ["ptr", "u32"], returns: "ptr" },
    GetWindow: { args: ["ptr", "u32"], returns: "ptr" },
    GetWindowThreadProcessId: { args: ["ptr", "ptr"], returns: "u32" },
    IsWindowVisible: { args: ["ptr"], returns: "i32" },
    GetWindowLongW: { args: ["ptr", "i32"], returns: "i32" },
    GetClassNameW: { args: ["ptr", "ptr", "i32"], returns: "i32" },
    EnumWindows: { args: ["ptr", "ptr"], returns: "i32" },
    IsIconic: { args: ["ptr"], returns: "i32" },
    ShowWindow: { args: ["ptr", "i32"], returns: "i32" },
    SetForegroundWindow: { args: ["ptr"], returns: "i32" },
  }).symbols as unknown as User32
  const kernel32 = dlopen("kernel32.dll", {
    GetConsoleWindow: { args: [], returns: "ptr" },
    OpenProcess: { args: ["u32", "i32", "u32"], returns: "ptr" },
    CloseHandle: { args: ["ptr"], returns: "i32" },
  }).symbols as unknown as Kernel32
  const ntdll = dlopen("ntdll.dll", {
    NtQueryInformationProcess: { args: ["ptr", "i32", "ptr", "u32", "ptr"], returns: "i32" },
  }).symbols as unknown as NtDll

  return {
    foreground: () => user32.GetForegroundWindow() ?? 0,
    consoleWindow: () => kernel32.GetConsoleWindow() ?? 0,
    rootOwner: (hwnd) => user32.GetAncestor(hwnd, GA_ROOTOWNER) ?? 0,
    visible: (hwnd) => user32.IsWindowVisible(hwnd) !== 0,
    className: (hwnd) => readClassName(user32, hwnd),
    processWindows: (pid) => findProcessWindows(user32, pid),
    parentPid: (pid) => readParentPid(kernel32, ntdll, pid),
    isMinimized: (hwnd) => user32.IsIconic(hwnd) !== 0,
    show: (hwnd) => {
      user32.ShowWindow(hwnd, SW_RESTORE)
    },
    setForeground: (hwnd) => user32.SetForegroundWindow(hwnd) !== 0,
  }
}

function readClassName(user32: User32, hwnd: number): string {
  const buffer = new Uint16Array(256)
  const length = user32.GetClassNameW(hwnd, buffer, buffer.length)
  if (length <= 0) return ""
  return Buffer.from(buffer.buffer, 0, length * 2).toString("utf16le")
}

function findProcessWindows(user32: User32, pid: number): number[] {
  const found: number[] = []
  const callback = new JSCallback(collectProcessWindow(user32, pid, found), {
    args: ["ptr", "ptr"],
    returns: "i32",
  })
  try {
    user32.EnumWindows(callback.ptr as unknown as number, 0)
  } finally {
    callback.close()
  }
  return found
}

// The EnumWindows predicate: skips windows the user cannot see or interact with
// as a host window, and records the ones owned by `pid`.
function collectProcessWindow(user32: User32, pid: number, found: number[]) {
  const pidBuf = new Uint32Array(1)
  return (hwnd: number) => {
    if (!hwnd) return 1
    if (!user32.IsWindowVisible(hwnd)) return 1
    if (user32.GetWindow(hwnd, GW_OWNER)) return 1
    if ((user32.GetWindowLongW(hwnd, GWL_EXSTYLE) & WS_EX_TOOLWINDOW) !== 0) return 1
    pidBuf[0] = 0
    user32.GetWindowThreadProcessId(hwnd, pidBuf)
    if (pidBuf[0] === pid) found.push(hwnd)
    return 1
  }
}

function readParentPid(kernel32: Kernel32, ntdll: NtDll, pid: number): number {
  const handle = kernel32.OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, 0, pid)
  if (!handle) return 0
  try {
    const pbiBuf = new Uint8Array(PBI.size)
    const status = ntdll.NtQueryInformationProcess(handle, 0, pbiBuf, PBI.size, new Uint32Array(1))
    if (status !== 0) return 0
    return readInheritedProcessId(new DataView(pbiBuf.buffer))
  } finally {
    kernel32.CloseHandle(handle)
  }
}

function readInheritedProcessId(view: DataView): number {
  if (PBI.size === 24) return view.getUint32(PBI.parentOffset, true)
  return Number(view.getBigUint64(PBI.parentOffset, true))
}

export function createWindowsFocusProbe(deps: { api?: WindowsFocusApi } = {}): WindowsFocusProbe {
  const state: WindowsFocusState = { api: deps.api, loadFailed: false }
  return { probe: () => probeWindowsFocus(state) }
}

interface WindowsFocusState {
  api?: WindowsFocusApi
  // undefined = not loaded yet; load once, remember failure (system DLLs don't
  // fail transiently — if dlopen rejects, it will keep rejecting).
  loadFailed: boolean
}

function probeWindowsFocus(state: WindowsFocusState): Promise<WindowsFocusProbeResult> {
  const api = ensureFocusApi(state)
  if (!api) return Promise.resolve({ focused: undefined, reason: "api-unavailable" })
  // Probe failure → undefined → caller fails open (delivers).
  return safeDecideWindowsFocus(api)
}

function ensureFocusApi(state: WindowsFocusState): WindowsFocusApi | undefined {
  if (state.api) return state.api
  if (state.loadFailed) return undefined
  state.api = loadApi()
  state.loadFailed = !state.api
  return state.api
}

function safeDecideWindowsFocus(api: WindowsFocusApi): Promise<WindowsFocusProbeResult> {
  try {
    return Promise.resolve(decideWindowsFocus(api, process.pid))
  } catch {
    return Promise.resolve({ focused: undefined, reason: "probe-error" })
  }
}
