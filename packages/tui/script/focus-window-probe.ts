// Diagnostic: what does the host-window resolver see for this process?
// Resolution only; it never calls SetForegroundWindow.
import { dlopen, JSCallback } from "bun:ffi"
import { resolveHostWindow, type WindowsFocusApi } from "../src/focus"

const user32 = dlopen("user32.dll", {
  GetForegroundWindow: { args: [], returns: "ptr" },
  GetAncestor: { args: ["ptr", "u32"], returns: "ptr" },
  GetWindow: { args: ["ptr", "u32"], returns: "ptr" },
  GetWindowThreadProcessId: { args: ["ptr", "ptr"], returns: "u32" },
  IsWindowVisible: { args: ["ptr"], returns: "i32" },
  GetWindowLongW: { args: ["ptr", "i32"], returns: "i32" },
  GetClassNameW: { args: ["ptr", "ptr", "i32"], returns: "i32" },
  EnumWindows: { args: ["ptr", "ptr"], returns: "i32" },
}).symbols as unknown as {
  GetForegroundWindow(): number
  GetAncestor(hwnd: number, flags: number): number
  GetWindow(hwnd: number, cmd: number): number
  GetWindowThreadProcessId(hwnd: number, pid: Uint32Array): number
  IsWindowVisible(hwnd: number): number
  GetWindowLongW(hwnd: number, index: number): number
  GetClassNameW(hwnd: number, buffer: Uint16Array, size: number): number
  EnumWindows(callback: number, lparam: number): number
}
const kernel32 = dlopen("kernel32.dll", {
  GetConsoleWindow: { args: [], returns: "ptr" },
}).symbols as unknown as { GetConsoleWindow(): number }

const hex = (value: number) => `0x${value.toString(16)}`

function className(hwnd: number) {
  if (!hwnd) return ""
  const buffer = new Uint16Array(256)
  const length = user32.GetClassNameW(hwnd, buffer, buffer.length)
  return length <= 0 ? "" : Buffer.from(buffer.buffer, 0, length * 2).toString("utf16le")
}

function processWindows(pid: number) {
  const found: number[] = []
  const pidBuf = new Uint32Array(1)
  const callback = new JSCallback(
    (hwnd: number) => {
      if (!hwnd) return 1
      if (!user32.IsWindowVisible(hwnd)) return 1
      if (user32.GetWindow(hwnd, 4)) return 1
      if ((user32.GetWindowLongW(hwnd, -20) & 0x80) !== 0) return 1
      pidBuf[0] = 0
      user32.GetWindowThreadProcessId(hwnd, pidBuf)
      if (pidBuf[0] === pid) found.push(hwnd)
      return 1
    },
    { args: ["ptr", "ptr"], returns: "i32" },
  )
  try {
    user32.EnumWindows(callback.ptr as unknown as number, 0)
  } finally {
    callback.close()
  }
  return found
}

const api: WindowsFocusApi = {
  foreground: () => user32.GetForegroundWindow() ?? 0,
  consoleWindow: () => kernel32.GetConsoleWindow() ?? 0,
  rootOwner: (hwnd) => user32.GetAncestor(hwnd, 3) ?? 0,
  visible: (hwnd) => user32.IsWindowVisible(hwnd) !== 0,
  className,
  processWindows,
  parentPid: () => 0,
}

const conhost = api.consoleWindow()
console.log("pid", process.pid)
console.log("foreground", hex(api.foreground()), className(api.foreground()))
console.log("console", hex(conhost), "class", className(conhost), "visible", conhost ? api.visible(conhost) : "-")
console.log("rootOwner(console)", hex(api.rootOwner(conhost)), className(api.rootOwner(conhost)))
console.log("own windows", processWindows(process.pid).map(hex).join(" "))
console.log("resolved host", JSON.stringify(resolveHostWindow(api, process.pid)))
