import { describe, expect, test } from "bun:test"
import fs from "node:fs"
import path from "path"
import { Global } from "@opencode-ai/core/global"
import { InstallationChannel } from "@opencode-ai/core/installation/version"
import { Flock } from "@opencode-ai/core/util/flock"
import {
  checkPendingUpgrade,
  checkUpgradeBackground,
  decideUpgrade,
  isNewerVersion,
  isStateFresh,
  readKvForWrite,
  readUpgradeChannelState,
  writeUpgradeChannelState,
  writeUpgradeState,
} from "../../src/cli/upgrade"
import type { UpgradeState } from "../../src/cli/upgrade"
import type { Method } from "../../src/installation"
import { tmpdir } from "../fixture/fixture"

describe("decideUpgrade", () => {
  const base = {
    disabled: false,
    alwaysNotify: false,
    isLatest: false,
    method: "npm" as Method,
  }

  test("returns skip when autoupdate is false", () => {
    expect(decideUpgrade({ ...base, autoupdate: false })).toBe("skip")
  })

  test("returns skip when disabled flag is true", () => {
    expect(decideUpgrade({ ...base, autoupdate: true, disabled: true })).toBe("skip")
  })

  test("returns upgrade when autoupdate is undefined (default true)", () => {
    expect(decideUpgrade({ ...base, autoupdate: undefined })).toBe("upgrade")
  })

  test("returns skip when already at latest version", () => {
    expect(decideUpgrade({ ...base, autoupdate: true, isLatest: true })).toBe("skip")
  })

  test("returns upgrade when method is unknown", () => {
    expect(decideUpgrade({ ...base, autoupdate: true, method: "unknown" })).toBe("upgrade")
  })

  test("returns upgrade when autoupdate is true and not latest", () => {
    expect(decideUpgrade({ ...base, autoupdate: true })).toBe("upgrade")
  })

  test("returns notify when autoupdate is notify", () => {
    expect(decideUpgrade({ ...base, autoupdate: "notify" })).toBe("notify")
  })

  test("returns notify when alwaysNotify flag is true even if autoupdate is true", () => {
    expect(decideUpgrade({ ...base, autoupdate: true, alwaysNotify: true })).toBe("notify")
  })

  test("returns skip when latest cannot be determined (isLatest true) even with alwaysNotify", () => {
    expect(decideUpgrade({ ...base, autoupdate: true, alwaysNotify: true, isLatest: true })).toBe("skip")
  })
})

describe("isStateFresh", () => {
  const fresh: UpgradeState = { checked_at: Date.now() }
  const stale: UpgradeState = { checked_at: Date.now() - 25 * 60 * 60 * 1000 }

  test("returns true when checkedAt is within 24 hours", () => {
    expect(isStateFresh(fresh)).toBe(true)
  })

  test("returns false when checkedAt is older than 24 hours", () => {
    expect(isStateFresh(stale)).toBe(false)
  })

  test("returns true at exactly 24 hours minus 1ms", () => {
    const state: UpgradeState = { checked_at: Date.now() - (24 * 60 * 60 * 1000 - 1) }
    expect(isStateFresh(state)).toBe(true)
  })

  test("returns false at exactly 24 hours", () => {
    const state: UpgradeState = { checked_at: Date.now() - 24 * 60 * 60 * 1000 }
    expect(isStateFresh(state)).toBe(false)
  })
})

describe("isNewerVersion", () => {
  test("accepts only a strictly newer semantic version", () => {
    expect(isNewerVersion("1.2.3", "1.2.4")).toBe(true)
    expect(isNewerVersion("1.2.3", "1.2.3")).toBe(false)
    expect(isNewerVersion("1.2.3", "1.2.2")).toBe(false)
  })

  test("does not turn invalid version data into an automatic upgrade", () => {
    expect(isNewerVersion("local", "1.2.3")).toBe(false)
    expect(isNewerVersion("1.2.3", "latest")).toBe(false)
  })
})

describe("checkPendingUpgrade", () => {
  test("is an async function", () => {
    expect(typeof checkPendingUpgrade).toBe("function")
  })
})

describe("checkUpgradeBackground", () => {
  test("is an async function", () => {
    expect(typeof checkUpgradeBackground).toBe("function")
  })
})

describe("readUpgradeChannelState", () => {
  const alphaPending: UpgradeState = { pending_version: "0.4.0-alpha.2", checked_at: 1 }

  test("returns the pending state stored for the channel", () => {
    const kv = { upgrade_channels: { alpha: alphaPending } }
    expect(readUpgradeChannelState(kv, "alpha")).toEqual(alphaPending)
  })

  test("does not inherit the legacy shared upgrade key", () => {
    const kv = { upgrade: { pending_version: "0.4.0-alpha.1", checked_at: 1 } }
    expect(readUpgradeChannelState(kv, "alpha")).toBeUndefined()
    expect(readUpgradeChannelState(kv, "latest")).toBeUndefined()
  })

  test("returns undefined when only another channel has a pending version", () => {
    const kv = { upgrade_channels: { stable: { pending_version: "9.9.9", checked_at: 1 } } }
    expect(readUpgradeChannelState(kv, "alpha")).toBeUndefined()
  })

  test("returns undefined for missing or corrupt state", () => {
    expect(readUpgradeChannelState({}, "alpha")).toBeUndefined()
    expect(readUpgradeChannelState({ upgrade_channels: "corrupt" }, "alpha")).toBeUndefined()
    expect(readUpgradeChannelState({ upgrade_channels: { alpha: "corrupt" } }, "alpha")).toBeUndefined()
  })

  test("returns undefined for an array-shaped upgrade_channels", () => {
    expect(readUpgradeChannelState({ upgrade_channels: ["corrupt"] }, "alpha")).toBeUndefined()
  })
})

describe("writeUpgradeChannelState", () => {
  test("writes only the channel entry and preserves everything else", () => {
    const kv: Record<string, unknown> = {
      language: "zh",
      upgrade: { pending_version: "0.2.6", checked_at: 1 },
      upgrade_channels: { stable: { pending_version: "0.3.1-stable", checked_at: 2 } },
    }
    writeUpgradeChannelState(kv, "alpha", { pending_version: "0.4.0-alpha.1", checked_at: 3 })
    expect(kv).toEqual({
      language: "zh",
      upgrade: { pending_version: "0.2.6", checked_at: 1 },
      upgrade_channels: {
        stable: { pending_version: "0.3.1-stable", checked_at: 2 },
        alpha: { pending_version: "0.4.0-alpha.1", checked_at: 3 },
      },
    })
  })

  test("creates upgrade_channels on legacy-only kv without touching the legacy key", () => {
    const kv: Record<string, unknown> = { upgrade: { checked_at: 1 } }
    writeUpgradeChannelState(kv, "alpha", { checked_at: 2 })
    expect(readUpgradeChannelState(kv, "alpha")).toEqual({ checked_at: 2 })
    expect(kv.upgrade).toEqual({ checked_at: 1 })
  })

  test("replaces a corrupt upgrade_channels value", () => {
    const kv: Record<string, unknown> = { upgrade_channels: "corrupt" }
    writeUpgradeChannelState(kv, "alpha", { checked_at: 1 })
    expect(readUpgradeChannelState(kv, "alpha")).toEqual({ checked_at: 1 })
  })

  test("replaces an array-shaped upgrade_channels value so the write survives serialization", () => {
    const kv: Record<string, unknown> = { language: "zh", upgrade_channels: ["corrupt"] }
    writeUpgradeChannelState(kv, "alpha", { checked_at: 1 })
    expect(kv.upgrade_channels).toEqual({ alpha: { checked_at: 1 } })
    expect(kv.language).toBe("zh")
  })

  test("keeps channel entries isolated across writes", () => {
    const kv: Record<string, unknown> = {}
    writeUpgradeChannelState(kv, "alpha", { pending_version: "0.4.0-alpha.1", checked_at: 1 })
    writeUpgradeChannelState(kv, "stable", { pending_version: "0.3.2", checked_at: 2 })
    writeUpgradeChannelState(kv, "alpha", { checked_at: 3 })
    expect(readUpgradeChannelState(kv, "alpha")).toEqual({ checked_at: 3 })
    expect(readUpgradeChannelState(kv, "stable")).toEqual({ pending_version: "0.3.2", checked_at: 2 })
  })
})

describe("readKvForWrite", () => {
  test("bootstraps an empty store when the file is missing", async () => {
    await using tmp = await tmpdir()
    expect(await readKvForWrite(path.join(tmp.path, "absent.json"))).toEqual({})
  })

  test("quarantines a copy of a corrupt store without removing the original", async () => {
    await using tmp = await tmpdir()
    const file = path.join(tmp.path, "kv.json")
    const corrupt = '{"upgrade_channels": {"alpha"'
    await Bun.write(file, corrupt)
    await fs.promises.chmod(file, 0o640)
    const mode = fs.statSync(file).mode & 0o777
    expect(await readKvForWrite(file)).toEqual({})
    const quarantined = fs.readdirSync(tmp.path).filter((name) => name.startsWith("kv.json.corrupt-"))
    expect(quarantined.length).toBe(1)
    expect(fs.readFileSync(path.join(tmp.path, quarantined[0]!), "utf-8")).toBe(corrupt)
    expect(fs.statSync(path.join(tmp.path, quarantined[0])).mode & 0o777).toBe(mode)
    expect(fs.readFileSync(file, "utf-8")).toBe(corrupt)
  })

  test("quarantines an empty store instead of treating it as missing", async () => {
    await using tmp = await tmpdir()
    const file = path.join(tmp.path, "kv.json")
    await Bun.write(file, "")
    expect(await readKvForWrite(file)).toEqual({})
    const quarantined = fs.readdirSync(tmp.path).filter((name) => name.startsWith("kv.json.corrupt-"))
    expect(quarantined.length).toBe(1)
    expect(fs.statSync(path.join(tmp.path, quarantined[0]!)).size).toBe(0)
  })

  test("quarantines valid JSON with a wrong shape", async () => {
    await using tmp = await tmpdir()
    const file = path.join(tmp.path, "kv.json")
    await Bun.write(file, "null")
    expect(await readKvForWrite(file)).toEqual({})
    expect(fs.readdirSync(tmp.path).filter((name) => name.startsWith("kv.json.corrupt-")).length).toBe(1)
  })

  test("returns a healthy multi-tenant store as-is without quarantining", async () => {
    await using tmp = await tmpdir()
    const file = path.join(tmp.path, "kv.json")
    const healthy = { language: "zh", analytics_enabled: false, upgrade_channels: { alpha: { checked_at: 1 } } }
    await Bun.write(file, JSON.stringify(healthy))
    expect(await readKvForWrite(file)).toEqual(healthy)
    expect(fs.readdirSync(tmp.path).filter((name) => name.startsWith("kv.json.corrupt-")).length).toBe(0)
  })

  test("skips the write when the store cannot be read for unknown reasons", async () => {
    await using tmp = await tmpdir()
    const file = path.join(tmp.path, "kv.json")
    fs.mkdirSync(file) // a directory at the file path fails the read with EISDIR
    expect(await readKvForWrite(file)).toBeUndefined()
    expect(fs.readdirSync(tmp.path).filter((name) => name.startsWith("kv.json.corrupt-")).length).toBe(0)
  })
})

describe("writeUpgradeState", () => {
  const state: UpgradeState = { pending_version: "0.3.0-alpha.2", checked_at: 1796172345000 }

  // writeUpgradeState resolves the store and lock directory from global state;
  // point both at the temp dir and restore the caller's value afterwards.
  async function withGlobalState<T>(dir: string, fn: () => Promise<T>): Promise<T> {
    const previous = Global.Path.state
    Global.Path.state = dir
    Flock.setGlobal({ state: dir })
    try {
      return await fn()
    } finally {
      Global.Path.state = previous
      Flock.setGlobal({ state: previous })
    }
  }

  test("restores the lock root after temporary state cleanup", async () => {
    await using tmp = await tmpdir()
    const previous = path.join(tmp.path, "previous")
    const temporary = path.join(tmp.path, "temporary")
    await Promise.all([fs.promises.mkdir(previous), fs.promises.mkdir(temporary)])
    const original = Global.Path.state
    Global.Path.state = previous
    Flock.setGlobal({ state: previous })
    try {
      await withGlobalState(temporary, async () => {
        expect(Global.Path.state).toBe(temporary)
      })
      await fs.promises.rm(temporary, { recursive: true, force: true })
      await Flock.withLock("upgrade-state-restore-test", async () => {
        expect(fs.existsSync(path.join(previous, "locks"))).toBe(true)
      })
      expect(fs.existsSync(temporary)).toBe(false)
    } finally {
      Global.Path.state = original
      Flock.setGlobal({ state: original })
    }
  })

  test("preserves every other tenant and updates only its channel entry", async () => {
    await using tmp = await tmpdir()
    await withGlobalState(tmp.path, async () => {
      const file = path.join(tmp.path, "kv.json")
      await Bun.write(
        file,
        JSON.stringify(
          {
            language: "zh",
            analytics_enabled: false,
            crash_upload_enabled: false,
            upgrade: { checked_at: 1796080000000 },
          },
          null,
          2,
        ),
      )
      await writeUpgradeState(state)
      const kv = JSON.parse(fs.readFileSync(file, "utf-8"))
      expect(kv.language).toBe("zh")
      expect(kv.analytics_enabled).toBe(false)
      expect(kv.crash_upload_enabled).toBe(false)
      expect(kv.upgrade).toEqual({ checked_at: 1796080000000 })
      expect(readUpgradeChannelState(kv, InstallationChannel)).toEqual(state)
      expect(fs.readdirSync(tmp.path).filter((name) => name.startsWith("kv.json.corrupt-")).length).toBe(0)
    })
  })

  test("quarantines a corrupt store and rebuilds a fresh one", async () => {
    await using tmp = await tmpdir()
    await withGlobalState(tmp.path, async () => {
      const file = path.join(tmp.path, "kv.json")
      const corrupt = '{"language": "zh", "analytics_enabled": false, "upgrade_chann'
      await Bun.write(file, corrupt)
      await writeUpgradeState(state)
      const kv = JSON.parse(fs.readFileSync(file, "utf-8"))
      expect(readUpgradeChannelState(kv, InstallationChannel)).toEqual(state)
      expect(kv.language).toBeUndefined() // tenant keys only survive in the quarantine copy
      const quarantined = fs.readdirSync(tmp.path).filter((name) => name.startsWith("kv.json.corrupt-"))
      expect(quarantined.length).toBe(1)
      expect(fs.readFileSync(path.join(tmp.path, quarantined[0]!), "utf-8")).toBe(corrupt)
      expect(fs.readdirSync(tmp.path).filter((name) => name.endsWith(".tmp")).length).toBe(0)
    })
  })

  test("keeps the original path present until the corrupt store is atomically replaced", async () => {
    await using tmp = await tmpdir()
    await withGlobalState(tmp.path, async () => {
      const file = path.join(tmp.path, "kv.json")
      const corrupt = '{"upgrade_chann'
      await Bun.write(file, corrupt)
      const rename = fs.promises.rename
      let replacementStarted = false
      try {
        fs.promises.rename = async (source, target) => {
          if (source === `${file}.${process.pid}.tmp` && target === file) {
            replacementStarted = true
            expect(fs.existsSync(file)).toBe(true)
            expect(fs.readFileSync(file, "utf-8")).toBe(corrupt)
          }
          return rename(source, target)
        }
        await writeUpgradeState(state)
      } finally {
        fs.promises.rename = rename
      }
      expect(replacementStarted).toBe(true)
      const quarantined = fs.readdirSync(tmp.path).filter((name) => name.startsWith("kv.json.corrupt-"))
      expect(quarantined.length).toBe(1)
      expect(fs.readFileSync(path.join(tmp.path, quarantined[0]), "utf-8")).toBe(corrupt)
      const kv = JSON.parse(fs.readFileSync(file, "utf-8"))
      expect(readUpgradeChannelState(kv, InstallationChannel)).toEqual(state)
    })
  })

  test("leaves an unreadable store untouched and writes nothing", async () => {
    await using tmp = await tmpdir()
    await withGlobalState(tmp.path, async () => {
      const file = path.join(tmp.path, "kv.json")
      fs.mkdirSync(file) // a directory at the file path fails the read with EISDIR
      await writeUpgradeState(state)
      // Only the lock directory appeared; no quarantine, no temp, no replacement.
      const entries = fs.readdirSync(tmp.path).filter((name) => name !== "locks")
      expect(entries).toEqual(["kv.json"])
      expect(fs.statSync(file).isDirectory()).toBe(true)
    })
  })

  test("keeps the corrupt store in place when the quarantine copy fails", async () => {
    await using tmp = await tmpdir()
    await withGlobalState(tmp.path, async () => {
      const file = path.join(tmp.path, "kv.json")
      const corrupt = '{"upgrade_chann'
      await Bun.write(file, corrupt)
      // Freeze the quarantine name and occupy it with a directory so the
      // copy fails deterministically, independent of filesystem permissions.
      const target = `${file}.corrupt-1796172345123`
      const originalNow = Date.now
      try {
        Date.now = () => 1796172345123
        fs.mkdirSync(target)
        fs.writeFileSync(path.join(target, "keep"), "x")
        await writeUpgradeState(state)
      } finally {
        Date.now = originalNow
      }
      // No evidence preserved means no rebuild: the corrupt bytes stay put.
      expect(fs.readFileSync(file, "utf-8")).toBe(corrupt)
      expect(fs.existsSync(path.join(target, "keep"))).toBe(true)
      expect(fs.readdirSync(tmp.path).filter((name) => name.endsWith(".tmp")).length).toBe(0)
    })
  })

  test("heals an array-shaped channels store so the write survives serialization", async () => {
    await using tmp = await tmpdir()
    await withGlobalState(tmp.path, async () => {
      const file = path.join(tmp.path, "kv.json")
      await Bun.write(file, JSON.stringify({ language: "zh", upgrade_channels: ["corrupt"] }, null, 2))
      await writeUpgradeState(state)
      // Without the array guard the channel key is set on the array and
      // dropped by JSON.stringify: the write silently vanishes on disk.
      const kv = JSON.parse(fs.readFileSync(file, "utf-8"))
      expect(kv.language).toBe("zh")
      expect(readUpgradeChannelState(kv, InstallationChannel)).toEqual(state)
    })
  })
})
