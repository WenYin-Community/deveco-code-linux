import { expect, test } from "bun:test"
import {
  decideWindowsFocus,
  createWindowsFocusProbe,
  raiseHostWindow,
  raiseTerminalWindow,
  type WindowsFocusApi,
} from "../src/focus"

function fakeApi(input: {
  foreground?: number
  console?: number
  consoleOwner?: number
  consoleVisible?: boolean
  consoleClass?: string
  windows?: Record<number, number[]>
  parents?: Record<number, number>
}): WindowsFocusApi {
  return {
    foreground: () => input.foreground ?? 0,
    consoleWindow: () => input.console ?? 0,
    rootOwner: (hwnd) => input.consoleOwner ?? hwnd,
    visible: () => input.consoleVisible ?? true,
    className: () => input.consoleClass ?? "",
    processWindows: (pid) => input.windows?.[pid] ?? [],
    parentPid: (pid) => input.parents?.[pid] ?? 0,
  }
}

// Chain: tui(100) ← shell(50) ← terminal(10) ← explorer(1)
const parents = { 100: 50, 50: 10, 10: 1, 1: 0 }
const focused = (api: WindowsFocusApi, pid: number) => decideWindowsFocus(api, pid).focused

test("classic conhost: foreground console window reports focused", () => {
  const api = fakeApi({ foreground: 0xaaa, console: 0xaaa, parents })
  expect(decideWindowsFocus(api, 100)).toEqual({ focused: true, reason: "console-window" })
})

test("classic conhost: another window in front reports blurred", () => {
  const api = fakeApi({ foreground: 0xbbb, console: 0xaaa, parents })
  expect(focused(api, 100)).toBe(false)
})

test("ConPTY: the terminal window owning the pseudo console counts as focused", () => {
  // Mirrors a real Windows Terminal session: the console is a visible
  // PseudoConsoleWindow whose GA_ROOTOWNER is the terminal's top-level window.
  const api = fakeApi({
    foreground: 0xccc,
    console: 0xaaa,
    consoleOwner: 0xccc,
    consoleVisible: true,
    consoleClass: "PseudoConsoleWindow",
    windows: { 10: [0xccc, 0x111] },
    parents,
  })
  expect(decideWindowsFocus(api, 100)).toEqual({ focused: true, reason: "console-owner" })
})

test("ConPTY: the pseudo console itself is never the user-facing window", () => {
  // The pseudo console reports IsWindowVisible() = true, but a user cannot look
  // at it, so matching it must not count as focused.
  const api = fakeApi({
    foreground: 0xaaa,
    console: 0xaaa,
    consoleVisible: true,
    consoleClass: "PseudoConsoleWindow",
    windows: { 10: [0xccc] },
    parents,
  })
  expect(focused(api, 100)).toBe(false)
})

test("ConPTY: a sibling window of the same terminal process is not focused", () => {
  const api = fakeApi({ foreground: 0xddd, console: 0xaaa, consoleOwner: 0xccc, parents })
  expect(focused(api, 100)).toBe(false)
})

test("hidden console: nearest ancestor window in front reports focused", () => {
  const api = fakeApi({
    foreground: 0xeee,
    console: 0xaaa,
    consoleVisible: false,
    windows: { 10: [0xeee] },
    parents,
  })
  expect(decideWindowsFocus(api, 100)).toEqual({ focused: true, reason: "host-window" })
})

test("hidden console: nearest ancestor window behind reports blurred", () => {
  const api = fakeApi({
    foreground: 0xfff,
    console: 0xaaa,
    consoleVisible: false,
    windows: { 10: [0xeee] },
    parents,
  })
  expect(focused(api, 100)).toBe(false)
})

test("ambiguous host with several windows reports blurred so the alert is delivered", () => {
  const api = fakeApi({
    foreground: 0xeee,
    console: 0xaaa,
    consoleVisible: false,
    windows: { 10: [0xeee, 0x111] },
    parents,
  })
  expect(decideWindowsFocus(api, 100)).toEqual({ focused: false, reason: "ambiguous-host:2" })
})

test("no ancestor owns a window reports blurred", () => {
  const api = fakeApi({ foreground: 0xeee, console: 0xaaa, consoleVisible: false, parents })
  expect(decideWindowsFocus(api, 100)).toEqual({ focused: false, reason: "no-host-window" })
})

test("no foreground window reports blurred", () => {
  const api = fakeApi({ foreground: 0, console: 0xaaa, parents })
  expect(decideWindowsFocus(api, 100)).toEqual({ focused: false, reason: "no-foreground" })
})

test("unreadable parent (protected process) stops the walk as blurred", () => {
  const api = fakeApi({ foreground: 0xeee, console: 0xaaa, consoleVisible: false, parents: { 100: 0 } })
  expect(focused(api, 100)).toBe(false)
})

test("parent cycle does not hang", () => {
  const api = fakeApi({ foreground: 0xeee, console: 0xaaa, consoleVisible: false, parents: { 100: 100 } })
  expect(focused(api, 100)).toBe(false)
})

test("an ancestor chain with no window anywhere stops at the depth cap", () => {
  // A mis-parented process tree (or a sandbox that hides the real host) must
  // not walk forever; every ancestor has a parent but none owns a window.
  const parents: Record<number, number> = {}
  for (let pid = 100; pid < 164; pid++) parents[pid] = pid + 1
  const api = fakeApi({ foreground: 0xeee, console: 0, parents })
  expect(decideWindowsFocus(api, 100)).toEqual({ focused: false, reason: "walk-depth-exceeded" })
})

test("createWindowsFocusProbe probes with our own pid", async () => {
  // Our own process owns the foreground window → focused.
  const matching = createWindowsFocusProbe({
    api: fakeApi({ foreground: 0xaaa, windows: { [process.pid]: [0xaaa] }, parents: {} }),
  })
  expect(await matching.probe()).toEqual({ focused: true, reason: "host-window" })
  // Nobody in the chain owns the foreground window → blurred.
  const blurred = createWindowsFocusProbe({ api: fakeApi({ foreground: 0xaaa, parents: {} }) })
  expect(await blurred.probe()).toEqual({ focused: false, reason: "no-host-window" })
})

test("createWindowsFocusProbe maps api exceptions to undefined (caller fails open)", async () => {
  const probe = createWindowsFocusProbe({
    api: {
      foreground: () => {
        throw new Error("ffi exploded")
      },
      consoleWindow: () => 0,
      rootOwner: (hwnd) => hwnd,
      visible: () => true,
      processWindows: () => [],
      parentPid: () => 0,
    },
  })
  expect(await probe.probe()).toEqual({ focused: undefined, reason: "probe-error" })
})

// Activation path: clicking a toast must bring the hosting terminal forward.
// The fake models the real contract: SetForegroundWindow is a *request*, and
// only GetForegroundWindow reports whether Windows honoured it.

function raiseFake(input: { host?: number; foreground?: number; grant?: boolean; minimized?: boolean } = {}) {
  const host = input.host ?? 0xccc
  const calls: string[] = []
  let foreground = input.foreground ?? 0
  const api: WindowsFocusApi = {
    foreground: () => foreground,
    consoleWindow: () => 0xaaa,
    rootOwner: () => host,
    visible: () => true,
    processWindows: () => [],
    parentPid: () => 0,
    isMinimized: () => input.minimized ?? false,
    show: (hwnd) => {
      calls.push(`show:${hwnd.toString(16)}`)
    },
    setForeground: (hwnd) => {
      calls.push(`setForeground:${hwnd.toString(16)}`)
      if (input.grant === false) return false
      foreground = hwnd
      return true
    },
  }
  return { api, calls, host }
}

test("raiseHostWindow brings the terminal owner forward when it is behind", () => {
  const { api, calls, host } = raiseFake({ foreground: 0xbbb })
  expect(raiseHostWindow(api, 100)).toEqual({ raised: true, reason: "console-owner" })
  expect(calls).toEqual([`setForeground:${host.toString(16)}`])
})

test("raiseHostWindow restores a minimized host before activating it", () => {
  const { api, calls, host } = raiseFake({ foreground: 0xbbb, minimized: true })
  expect(raiseHostWindow(api, 100)).toEqual({ raised: true, reason: "console-owner" })
  expect(calls).toEqual([`show:${host.toString(16)}`, `setForeground:${host.toString(16)}`])
})

test("raiseHostWindow reports the request even when Windows defers the switch", () => {
  // Observed on Win11: a background console gets 0 from SetForegroundWindow and
  // the shell moves the foreground ~300 ms later, so the return value must not
  // be treated as a failure.
  const { api, calls, host } = raiseFake({ foreground: 0xbbb, grant: false })
  expect(raiseHostWindow(api, 100)).toEqual({ raised: true, reason: "console-owner" })
  expect(calls).toEqual([`setForeground:${host.toString(16)}`])
})

test("raiseHostWindow does nothing when the terminal is already in front", () => {
  const { api, calls } = raiseFake({ foreground: 0xccc })
  expect(raiseHostWindow(api, 100)).toEqual({ raised: true, reason: "console-owner+already-front" })
  expect(calls).toEqual([])
})

test("raiseHostWindow gives up when the host window is ambiguous", () => {
  const { api, calls } = raiseFake({ host: 0, foreground: 0xbbb })
  api.consoleWindow = () => 0
  api.processWindows = () => [0xeee, 0x111]
  expect(raiseHostWindow(api, 100)).toEqual({ raised: false, reason: "ambiguous-host:2" })
  expect(calls).toEqual([])
})

test("raiseTerminalWindow is a no-op off Windows", () => {
  expect(raiseTerminalWindow("darwin")).toBeUndefined()
})
