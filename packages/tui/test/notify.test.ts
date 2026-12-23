import { expect, test } from "bun:test"
import {
  buildOsascriptNotificationArgs,
  createTuiNotifier,
  formatGhosttyNotificationSequence,
  resolveWindowsToastImage,
  sanitizeGhosttyField,
  type DeliveryFailure,
  type NotifierDeps,
} from "../src/notify"
import type { ToastShim, ToastShimOptions } from "../src/notify-shim"
import type { TuiConfig } from "../src/config"

type AttentionConfig = Pick<TuiConfig.Resolved, "attention">

function attentionConfig(overrides: Record<string, unknown> = {}): AttentionConfig {
  return {
    attention: {
      enabled: true,
      notifications: true,
      suppress_when_focused: false,
      sound: true,
      volume: 0.4,
      sounds: {},
      hero: {},
      scenario: {},
      notification_system: undefined,
      timeout: undefined,
      ...overrides,
    } as AttentionConfig["attention"],
  }
}

function fakeShim(overrides: Partial<ToastShim> = {}) {
  const shown: ToastShimOptions[] = []
  const closed: string[] = []
  let disposed = false
  const shim: ToastShim = {
    show(options) {
      shown.push(options)
      return true
    },
    close(key) {
      closed.push(key)
    },
    enabled() {
      return undefined
    },
    dispose() {
      disposed = true
    },
    ...overrides,
  }
  return { shim, shown, closed, disposed: () => disposed }
}

function fakeDeps(overrides: Partial<NotifierDeps> = {}) {
  const calls: Array<{ cmd: string; args: string[] }> = []
  const written: string[] = []
  const failures: DeliveryFailure[] = []
  const deps: NotifierDeps = {
    execFile: async (cmd, args) => {
      calls.push({ cmd, args })
      return ""
    },
    stdoutWrite: (data) => {
      written.push(data)
      return true
    },
    platform: () => "win32",
    env: {},
    shim: null,
    onFailure: (failure) => failures.push(failure),
    ...overrides,
  }
  return { calls, written, failures, deps }
}

test("sanitizeGhosttyField strips ;, bell, esc, newline, cr", () => {
  expect(sanitizeGhosttyField("a;b\x07c\nd\re\x1bf")).toBe("abcdef")
})

test("formatGhosttyNotificationSequence without tmux", () => {
  expect(formatGhosttyNotificationSequence("t", "m", {})).toBe("\x1b]9;t: m\x07")
})

test("formatGhosttyNotificationSequence wraps for tmux", () => {
  expect(formatGhosttyNotificationSequence("t", "m", { TMUX: "1" })).toBe(
    "\x1bPtmux;\x1b\x1b]9;t: m\x07\x1b\\",
  )
})

test("formatGhosttyNotificationSequence sanitizes fields", () => {
  expect(formatGhosttyNotificationSequence("a;b", "c\x07d", {})).toBe("\x1b]9;ab: cd\x07")
})

test("buildOsascriptNotificationArgs", () => {
  expect(buildOsascriptNotificationArgs("title", "msg")).toEqual([
    "-e",
    "on run argv\n display notification (item 1 of argv) with title (item 2 of argv)\nend run",
    "--",
    "msg",
    "title",
  ])
})

test("osascript args keep a leading-dash message out of option position", () => {
  // Without the "--" guard, osascript's option parser would treat a message
  // like this as another -e statement and execute it.
  const hostile = '-e do shell script "echo pwned"'
  const args = buildOsascriptNotificationArgs("title", hostile)
  expect(args.indexOf("--")).toBe(2)
  expect(args.indexOf(hostile)).toBe(3)
})

test("resolveWindowsToastImage accepts raster images that exist", () => {
  expect(resolveWindowsToastImage("logo.png", () => true)).toBe("logo.png")
  expect(resolveWindowsToastImage("C:\\icons\\logo.JPEG", () => true)).toBe("C:\\icons\\logo.JPEG")
})

test("resolveWindowsToastImage rejects missing files, .ico and unset paths", () => {
  expect(resolveWindowsToastImage(undefined, () => true)).toBeUndefined()
  expect(resolveWindowsToastImage("logo.ico", () => true)).toBeUndefined()
  expect(resolveWindowsToastImage("logo.png", () => false)).toBeUndefined()
})

test("ghostty backend writes OSC 9 sequence to stdout", async () => {
  const ctx = fakeDeps({ platform: () => "win32" })
  const n = createTuiNotifier(attentionConfig({ notification_system: "ghostty" }), ctx.deps)
  expect(await n.notify("hello", { title: "deveco" })).toBe(true)
  expect(ctx.written).toEqual(["\x1b]9;deveco: hello\x07"])
})

test("macOS default uses osascript", async () => {
  const ctx = fakeDeps({ platform: () => "darwin" })
  const n = createTuiNotifier(attentionConfig(), ctx.deps)
  expect(await n.notify("hi", { title: "deveco" })).toBe(true)
  expect(ctx.calls).toEqual([{ cmd: "osascript", args: buildOsascriptNotificationArgs("deveco", "hi") }])
})

test("macOS explicit osascript selection uses osascript", async () => {
  const ctx = fakeDeps({ platform: () => "darwin" })
  const n = createTuiNotifier(attentionConfig({ notification_system: "osascript" }), ctx.deps)
  expect(await n.notify("hi", { title: "t" })).toBe(true)
  expect(ctx.calls[0]?.cmd).toBe("osascript")
})

test("osascript selection on Windows is the legacy alias for the shim", async () => {
  const fake = fakeShim()
  const ctx = fakeDeps({ platform: () => "win32", shim: fake.shim })
  const n = createTuiNotifier(attentionConfig({ notification_system: "osascript" }), ctx.deps)
  expect(await n.notify("hi", { title: "t" })).toBe(true)
  expect(fake.shown).toHaveLength(1)
  expect(ctx.calls).toEqual([])
})

test("osascript failures do not leak the notification text", async () => {
  const ctx = fakeDeps({
    platform: () => "darwin",
    execFile: async () => {
      throw Object.assign(new Error('Command failed: osascript ... "secret"'), {
        stderr: "execution error: Not authorized",
      })
    },
  })
  const n = createTuiNotifier(attentionConfig(), ctx.deps)
  expect(await n.notify("secret", { title: "t" })).toBe(false)
  expect(ctx.failures).toEqual([])
})

test("windows uses the in-process shim and forwards every field", async () => {
  const fake = fakeShim()
  const ctx = fakeDeps({ shim: fake.shim })
  const n = createTuiNotifier(attentionConfig({ scenario: { permission: "urgent" }, timeout: 8 }), ctx.deps)

  expect(
    await n.notify("Permission required", {
      title: "Session A",
      event: "permission",
      scenario: "urgent",
      sessionId: "ses_1",
      requestId: "perm-1",
      choices: [{ id: "once", label: "Allow once" }],
    }),
  ).toBe(true)
  expect(ctx.calls).toEqual([])
  expect(fake.shown).toEqual([
    {
      title: "Session A",
      message: "Permission required",
      heroPath: undefined,
      event: "permission",
      scenario: "urgent",
      sessionId: "ses_1",
      requestId: "perm-1",
      choices: [{ id: "once", label: "Allow once" }],
      timeout: 8,
    },
  ])
})

test("windows does not fall back to a shell when the shim is unavailable", async () => {
  const ctx = fakeDeps({ shim: null })
  const n = createTuiNotifier(attentionConfig(), ctx.deps)
  expect(await n.notify("hi", { title: "t" })).toBe(false)
  expect(ctx.calls).toEqual([])
  expect(ctx.failures).toEqual(["toast-failed"])
})

test("a throwing shim open fails without escaping", async () => {
  const ctx = fakeDeps({
    shim: undefined,
    openShim: () => {
      throw new Error("dll missing")
    },
  })
  const n = createTuiNotifier(attentionConfig(), ctx.deps)
  expect(await n.notify("hi", { title: "t" })).toBe(false)
  expect(ctx.calls).toEqual([])
  expect(ctx.failures).toEqual(["toast-failed"])
})

test("a shim that refuses the toast reports a failed delivery", async () => {
  const fake = fakeShim({ show: () => false })
  const ctx = fakeDeps({ shim: fake.shim })
  const n = createTuiNotifier(attentionConfig(), ctx.deps)
  expect(await n.notify("hi", { title: "t" })).toBe(false)
  expect(ctx.calls).toEqual([])
  expect(ctx.failures).toEqual(["toast-failed"])
})

test("a disabled Windows notification setting is actionable", async () => {
  const fake = fakeShim({ enabled: () => false })
  const ctx = fakeDeps({ shim: fake.shim })
  const n = createTuiNotifier(attentionConfig(), ctx.deps)
  expect(await n.notify("hi", { title: "t" })).toBe(false)
  expect(ctx.calls).toEqual([])
  expect(ctx.failures).toEqual(["notifications-disabled"])
})

test("does not open the native shim until a notification is delivered", async () => {
  let opens = 0
  const ctx = fakeDeps({
    shim: undefined,
    openShim: () => {
      opens++
      return null
    },
  })
  const n = createTuiNotifier(attentionConfig(), ctx.deps)
  expect(opens).toBe(0)
  n.close?.("perm-1")
  expect(opens).toBe(0)

  await n.notify("hi")
  expect(opens).toBe(1)
  await n.notify("again")
  expect(opens).toBe(1)
})

test("dispose closes the shim", () => {
  const fake = fakeShim()
  const n = createTuiNotifier(attentionConfig(), fakeDeps({ shim: fake.shim }).deps)
  n.dispose?.()
  expect(fake.disposed()).toBe(true)
})

test("winrt selection is unsupported outside Windows", async () => {
  const ctx = fakeDeps({ platform: () => "darwin" })
  const n = createTuiNotifier(attentionConfig({ notification_system: "winrt" }), ctx.deps)
  expect(await n.notify("hi", { title: "t" })).toBe(false)
  expect(ctx.calls).toEqual([])
})

test("linux has no default os notification backend but ghostty can be selected", async () => {
  const ctx = fakeDeps({ platform: () => "linux" })
  const n = createTuiNotifier(attentionConfig(), ctx.deps)
  expect(await n.notify("hi", { title: "t" })).toBe(false)
  expect(ctx.calls).toEqual([])

  const ghostty = fakeDeps({ platform: () => "linux" })
  const g = createTuiNotifier(attentionConfig({ notification_system: "ghostty" }), ghostty.deps)
  expect(await g.notify("hi", { title: "t" })).toBe(true)
  expect(ghostty.written).toEqual(["\x1b]9;t: hi\x07"])
})
