// libuv drops FOCUS_EVENT_RECORD on Windows. Use the foreground HWND when renderer focus is unknown.
// Ambiguous windows count as blurred so permission prompts still reach the user.

import { dlopen, JSCallback } from "bun:ffi"

export interface WindowsFocusProbeResult {
  // undefined when the probe could not run; callers fail open and deliver.
  focused: boolean | undefined
  reason: string
}

export interface WindowsFocusProbe {
  probe(): Promise<WindowsFocusProbeResult>
}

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

// PROCESS_BASIC_INFORMATION occupies six pointer-sized slots. The last holds the parent PID.
// An incorrect buffer size can cause NtQueryInformationProcess to return STATUS_INFO_LENGTH_MISMATCH.
const PBI = process.arch === "ia32" ? { size: 24, parentOffset: 20 } : { size: 48, parentOffset: 40 }
const PROCESS_QUERY_LIMITED_INFORMATION = 0x1000
const MAX_WALK_DEPTH = 64
// GA_ROOT returns the ConPTY pseudo window itself. GA_ROOTOWNER finds its host.
const GA_ROOTOWNER = 3
const PSEUDO_CONSOLE_CLASS = "PseudoConsoleWindow"
const GW_OWNER = 4
const GWL_EXSTYLE = -20
const WS_EX_TOOLWINDOW = 0x80

export type WindowsFocusDecision = {
  focused: boolean
  reason: string
}

export function decideWindowsFocus(api: WindowsFocusApi, pid: number): WindowsFocusDecision {
  if (!api.foreground()) return { focused: false, reason: "no-foreground" }
  const host = resolveHostWindow(api, pid)
  if (!host.hwnd) return { focused: false, reason: host.reason }
  return { focused: api.foreground() === host.hwnd, reason: host.reason }
}

export function resolveHostWindow(api: WindowsFocusApi, pid: number): { hwnd: number; reason: string } {
  // Prefer HWND because a terminal process can own multiple windows.
  const conhost = api.consoleWindow()
  if (conhost) {
    const owner = api.rootOwner(conhost)
    if (owner && owner !== conhost) return { hwnd: owner, reason: "console-owner" }
    // IsWindowVisible can return true for a ConPTY pseudo window.
    const pseudoConsole = api.className?.(conhost) === PSEUDO_CONSOLE_CLASS
    if (!pseudoConsole && api.visible(conhost)) return { hwnd: conhost, reason: "console-window" }
  }

  // For unowned consoles, accept only an unambiguous ancestor window.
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
  // SetForegroundWindow may return zero before activation completes. Report the attempt only.
  raised: boolean
  reason: string
}

// The TUI AUMID has no window, so a toast click must raise the terminal explicitly.
export function raiseHostWindow(api: WindowsFocusApi, pid: number): WindowsRaiseResult {
  const host = resolveHostWindow(api, pid)
  if (!host.hwnd) return { raised: false, reason: host.reason }
  if (api.foreground() === host.hwnd) return { raised: true, reason: `${host.reason}+already-front` }
  if (api.isMinimized?.(host.hwnd)) api.show?.(host.hwnd)
  api.setForeground?.(host.hwnd)
  return { raised: true, reason: host.reason }
}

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

// Bun returns Win32 handles as numbers here.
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
  loadFailed: boolean
}

function probeWindowsFocus(state: WindowsFocusState): Promise<WindowsFocusProbeResult> {
  const api = ensureFocusApi(state)
  if (!api) return Promise.resolve({ focused: undefined, reason: "api-unavailable" })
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
