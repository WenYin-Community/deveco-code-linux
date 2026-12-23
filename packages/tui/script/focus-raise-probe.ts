// Diagnostic: does raising from a *background* console actually move the
// foreground? Run it from a console window, then focus another window during the
// first sleep.
import { dlopen } from "bun:ffi"
import { raiseHostWindow, resolveHostWindow, type WindowsFocusApi } from "../src/focus"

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
}).symbols as unknown as {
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
const kernel32 = dlopen("kernel32.dll", {
  GetConsoleWindow: { args: [], returns: "ptr" },
}).symbols as unknown as { GetConsoleWindow(): number }

const hex = (value: number) => `0x${value.toString(16)}`
const sleep = (ms: number) => new Promise((resolve) => setTimeout(resolve, ms))

const api: WindowsFocusApi = {
  foreground: () => user32.GetForegroundWindow() ?? 0,
  consoleWindow: () => kernel32.GetConsoleWindow() ?? 0,
  rootOwner: (hwnd) => user32.GetAncestor(hwnd, 3) ?? 0,
  visible: (hwnd) => user32.IsWindowVisible(hwnd) !== 0,
  className: () => "",
  processWindows: () => [],
  parentPid: () => 0,
  isMinimized: (hwnd) => user32.IsIconic(hwnd) !== 0,
  show: (hwnd) => {
    user32.ShowWindow(hwnd, 9)
  },
  setForeground: (hwnd) => user32.SetForegroundWindow(hwnd) !== 0,
}

const host = resolveHostWindow(api, process.pid)
console.log("own", hex(process.pid ? kernel32.GetConsoleWindow() : 0), "host", JSON.stringify({ ...host, hwnd: hex(host.hwnd) }))
console.log("foreground-before", hex(api.foreground()))
await sleep(5_000)
console.log("foreground-after-wait", hex(api.foreground()))
const result = raiseHostWindow(api, process.pid)
console.log("raise", JSON.stringify(result))
await sleep(300)
console.log("foreground-after-raise", hex(api.foreground()))
