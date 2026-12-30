import { expect, test } from "bun:test"
import path from "node:path"
import { ensureAumidRegistration, stableToastIconPath } from "../src/aumid"
import { resolveNotificationAsset } from "../src/notification-assets"
import { tmpdir } from "./fixture/fixture"

const execPath = "C:\\Users\\me\\.local\\bin\\deveco.exe"
const vendor = "C:\\Users\\me\\.local\\share\\deveco\\versions\\0.4.0\\vendor"
const ico = path.win32.join(vendor, "notifications", "deveco-code.ico")
const localAppData = "C:\\Users\\me\\AppData\\Local"
const stable = "C:\\Users\\me\\AppData\\Local\\deveco\\tui-code.ico"
const key = "HKCU\\Software\\Classes\\AppUserModelId\\DevEcoCode.Tui"

function fake(overrides: Record<string, unknown> = {}) {
  const calls: { cmd: string; args: string[] }[] = []
  const copies: [string, string][] = []
  const lines: string[] = []
  return {
    calls,
    copies,
    lines,
    deps: {
      platform: () => "win32",
      execPath,
      env: {},
      toastIconPath: null,
      exists: () => false,
      copyIcon: async (source: string, target: string) => {
        copies.push([source, target])
      },
      execFile: async (cmd: string, args: string[]) => {
        calls.push({ cmd, args })
        return ""
      },
      log: (detail: string) => lines.push(detail),
      ...overrides,
    },
  }
}

test("skips non-Windows hosts silently", async () => {
  const ctx = fake({ platform: () => "darwin" })
  expect(await ensureAumidRegistration(ctx.deps)).toBe("skipped")
  expect(ctx.calls).toHaveLength(0)
  expect(ctx.lines).toEqual([])
})

test("skips when disabled, in studio mode, or not a compiled binary", async () => {
  const disabled = fake({ env: { DEVECO_DISABLE_AUMID_REGISTRATION: "1" } })
  expect(await ensureAumidRegistration(disabled.deps)).toBe("skipped")
  expect(disabled.lines[0]).toContain("reason=disabled")

  const studio = fake({ env: { DEVECO_RUNTIME_MODE: "deveco-studio" } })
  expect(await ensureAumidRegistration(studio.deps)).toBe("skipped")
  expect(studio.lines[0]).toContain("reason=deveco-studio")

  const source = fake({ execPath: "C:\\bun\\bun.exe" })
  expect(await ensureAumidRegistration(source.deps)).toBe("skipped")
  expect(source.lines[0]).toContain("reason=not-compiled")
})

test("registers the AUMID in the registry without a shortcut", async () => {
  const ctx = fake({ toastIconPath: ico })
  expect(await ensureAumidRegistration(ctx.deps)).toBe("registered")
  expect(ctx.calls).toEqual([
    { cmd: "reg", args: ["add", key, "/v", "DisplayName", "/t", "REG_SZ", "/d", "DevEco Code TUI", "/f"] },
    { cmd: "reg", args: ["add", key, "/v", "IconUri", "/t", "REG_SZ", "/d", ico, "/f"] },
  ])
  expect(ctx.lines).toEqual(["result=registered engine=registry icon=registered"])
})

test("registers without IconUri when no ico is available", async () => {
  const ctx = fake({ toastIconPath: null })
  expect(await ensureAumidRegistration(ctx.deps)).toBe("registered")
  expect(ctx.calls).toEqual([
    { cmd: "reg", args: ["add", key, "/v", "DisplayName", "/t", "REG_SZ", "/d", "DevEco Code TUI", "/f"] },
  ])
  expect(ctx.lines).toEqual(["result=registered engine=registry icon=missing"])
})

test("uses the installed version's icon and ignores the shared launcher directory", () => {
  expect(resolveNotificationAsset("deveco-code.ico", vendor, (file) => file === ico)).toBe(ico)
  expect(resolveNotificationAsset("deveco-code.ico", vendor, () => false)).toBeUndefined()
  expect(resolveNotificationAsset("deveco-code.ico", "C:\\Users\\me\\.local\\vendor", () => true)).toBeUndefined()
})

test("derives the stable per-user icon path from LOCALAPPDATA", () => {
  expect(stableToastIconPath({ LOCALAPPDATA: localAppData })).toBe(stable)
  expect(stableToastIconPath({})).toBeUndefined()
})

test("mirrors the packaged icon into the stable path and registers that path", async () => {
  const ctx = fake({ toastIconPath: ico, env: { LOCALAPPDATA: localAppData }, exists: (path: string) => path === stable })
  expect(await ensureAumidRegistration(ctx.deps)).toBe("registered")
  expect(ctx.copies).toEqual([[ico, stable]])
  expect(ctx.calls[1]).toEqual({
    cmd: "reg",
    args: ["add", key, "/v", "IconUri", "/t", "REG_SZ", "/d", stable, "/f"],
  })
})

test("registers the packaged path when the stable mirror fails", async () => {
  const ctx = fake({
    toastIconPath: ico,
    env: { LOCALAPPDATA: localAppData },
    copyIcon: async () => {
      throw new Error("read-only profile")
    },
  })
  expect(await ensureAumidRegistration(ctx.deps)).toBe("registered")
  expect(ctx.calls[1]).toEqual({
    cmd: "reg",
    args: ["add", key, "/v", "IconUri", "/t", "REG_SZ", "/d", ico, "/f"],
  })
})

test("keeps the stable path when refreshing the mirror fails but a copy exists", async () => {
  const ctx = fake({
    toastIconPath: ico,
    env: { LOCALAPPDATA: localAppData },
    exists: (path: string) => path === stable,
    copyIcon: async () => {
      throw new Error("EBUSY")
    },
  })
  expect(await ensureAumidRegistration(ctx.deps)).toBe("registered")
  expect(ctx.calls[1]?.args).toContain(stable)
})

test("skips the mirror when the source already is the stable path", async () => {
  const ctx = fake({ toastIconPath: stable, env: { LOCALAPPDATA: localAppData } })
  expect(await ensureAumidRegistration(ctx.deps)).toBe("registered")
  expect(ctx.copies).toEqual([])
  expect(ctx.calls[1]?.args).toContain(stable)
})

test.if(process.platform === "win32")("leaves an existing Start Menu shortcut untouched", async () => {
  await using tmp = await tmpdir()
  const shortcut = Bun.file(path.join(tmp.path, "Microsoft", "Windows", "Start Menu", "Programs", "DevEco Code.lnk"))
  await Bun.write(shortcut, "existing shortcut")
  const ctx = fake({ env: { APPDATA: tmp.path }, exists: undefined })
  expect(await ensureAumidRegistration(ctx.deps)).toBe("registered")
  expect(await shortcut.text()).toBe("existing shortcut")

  ctx.deps.execFile = async () => {
    throw new Error("access denied")
  }
  expect(await ensureAumidRegistration(ctx.deps)).toBe("failed")
  expect(await shortcut.text()).toBe("existing shortcut")
})

test("never throws when the registry is unavailable", async () => {
  const ctx = fake({
    execFile: async () => {
      throw new Error("spawn failed\nwith newline")
    },
  })
  expect(await ensureAumidRegistration(ctx.deps)).toBe("failed")
  expect(ctx.lines[0]).toBe('result=failed error="spawn failed with newline"')
})

test("prefers reg stderr over the command line in failure details", async () => {
  const ctx = fake({
    execFile: async () => {
      throw Object.assign(new Error("Command failed: reg add ... C:\\Users\\me\\.local\\vendor\\notifications\\deveco-code.ico"), {
        stderr: "ERROR: Access is denied.\r\n",
      })
    },
  })
  expect(await ensureAumidRegistration(ctx.deps)).toBe("failed")
  expect(ctx.lines).toEqual(['result=failed error="ERROR: Access is denied."'])
})
