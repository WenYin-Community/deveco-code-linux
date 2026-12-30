import { describe, expect, mock, test } from "bun:test"
import type { RemovalTargets } from "../../../src/cli/cmd/uninstall"

const logCalls: string[] = []

void mock.module("@clack/prompts", () => ({
  log: {
    info: (msg: string) => { logCalls.push(msg) },
    message: (msg: string) => { logCalls.push(msg) },
    success: (msg: string) => {},
    warn: (msg: string) => {},
    step: (msg: string) => {},
    error: (msg: string) => {},
  },
  intro: () => {},
  outro: () => {},
  spinner: () => ({ start: () => {}, stop: () => {} }),
  confirm: () => true,
  isCancel: () => false,
}))

// Dynamic import AFTER mock.module — this ensures the mock is in place
const { showBinaryRemovalInstructions, windowsRemovalTargetsFor } = await import(
  "../../../src/cli/cmd/uninstall"
)

describe("showBinaryRemovalInstructions", () => {
  test("shows Remove-Item commands on Windows for irm method", () => {
    const originalPlatform = process.platform
    Object.defineProperty(process, "platform", {
      value: "win32",
      writable: true,
      configurable: true,
    })
    try {
      logCalls.length = 0
      const targets: RemovalTargets = {
        directories: [],
        shellConfig: null,
        binary: "C:\\Users\\testuser\\.deveco\\bin\\deveco.exe",
        windows: null,
      }
      showBinaryRemovalInstructions("irm", targets)
      expect(logCalls.some((c) => c.includes("Remove-Item"))).toBe(true)
      expect(logCalls.some((c) => c.includes("deveco.exe"))).toBe(true)
      expect(logCalls.some((c) => c.includes("PATH"))).toBe(true)
      expect(logCalls.some((c) => c.includes("rm "))).toBe(false)
    } finally {
      Object.defineProperty(process, "platform", {
        value: originalPlatform,
        writable: true,
        configurable: true,
      })
    }
  })

  test("shows rm commands on non-Windows for irm method", () => {
    const originalPlatform = process.platform
    Object.defineProperty(process, "platform", {
      value: "linux",
      writable: true,
      configurable: true,
    })
    try {
      logCalls.length = 0
      const targets: RemovalTargets = {
        directories: [],
        shellConfig: null,
        binary: "/home/testuser/.deveco/bin/deveco",
        windows: null,
      }
      showBinaryRemovalInstructions("irm", targets)
      expect(logCalls.some((c) => c.includes("rm "))).toBe(true)
      expect(logCalls.some((c) => c.includes("Remove-Item"))).toBe(false)
    } finally {
      Object.defineProperty(process, "platform", {
        value: originalPlatform,
        writable: true,
        configurable: true,
      })
    }
  })

  test("does nothing for npm method", () => {
    logCalls.length = 0
    const targets: RemovalTargets = {
      directories: [],
      shellConfig: null,
      binary: null,
      windows: null,
    }
    showBinaryRemovalInstructions("npm", targets)
    expect(logCalls.length).toBe(0)
  })
})

describe("windowsRemovalTargetsFor", () => {
  test("keeps the notification identity unless explicitly purged on Windows", () => {
    expect(windowsRemovalTargetsFor({ platform: "win32", purge: false })).toBeNull()
    expect(windowsRemovalTargetsFor({ platform: "linux", purge: true })).toBeNull()
  })

  test("only targets the TUI identity and stable icon, never shared directories or preferences", () => {
    expect(
      windowsRemovalTargetsFor({
        platform: "win32",
        purge: true,
        env: { LOCALAPPDATA: "C:\\Users\\me\\AppData\\Local" },
      }),
    ).toEqual({
      registryKeys: ["HKCU\\Software\\Classes\\AppUserModelId\\DevEcoCode.Tui"],
      files: ["C:\\Users\\me\\AppData\\Local\\deveco\\tui-code.ico"],
    })
  })

  test("does not guess a fallback icon path without LOCALAPPDATA", () => {
    expect(windowsRemovalTargetsFor({ platform: "win32", purge: true, env: {} })?.files).toEqual([])
  })
})
