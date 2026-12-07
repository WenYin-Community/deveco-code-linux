import { afterAll, describe, expect, test } from "bun:test"
import fs from "fs/promises"
import os from "os"
import path from "path"
import { tmpdir } from "../../fixture/fixture"

// 共享根用于隔离"默认路径"用例。INSTALL_ID_FILE 是模块级常量，在 install-id 第一次被 import
// 时就算好了；而 fixture 的依赖链（plugin 装配）可能已经先加载过它，所以验证 env 覆盖必须
// 重新实例化模块（见 loadInstallId 的 query 后缀），不能依赖本文件的 import 顺序。
const sharedRoot = await fs.mkdtemp(path.join(os.tmpdir(), "install-id-shared-"))
process.env.DEVECO_SHARED_ROOT = sharedRoot
const { getAnalyticsInstallId } = await import("@/plugin/analytics/install-id")
const { machineRoot } = await import("@/cli/machine-root")

afterAll(async () => {
  delete process.env.DEVECO_SHARED_ROOT
  await fs.rm(sharedRoot, { recursive: true, force: true })
})

// 与安装器同一条正则（install:174 / install.ps1:209），另外钉住"落盘文件 = UUID + 换行"。
const UUID_V4 = /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/

function idFile(directory: string) {
  return path.join(directory, "analytics", "installer-install-id")
}

async function modeOf(target: string) {
  return (await fs.stat(target)).mode & 0o777
}

// bun:test 的 `toBe` 只接受 string，先把 undefined 收窄掉，避免整条断言链依赖 `!` 断言。
function expectId(id: string | undefined) {
  expect(id).toMatch(/^[0-9a-f]{32}$/)
  if (typeof id !== "string") throw new Error("expected an install id, got " + String(id))
  return id
}

type InstallIdModule = {
  getAnalyticsInstallId: (file?: string) => Promise<string | undefined>
  INSTALL_ID_FILE: string
}

// Bun 把 query 后缀当成另一个模块：每个 tag 拿到独立实例（模块级常量与进程内去重表都是新的）。
function loadInstallId(tag: string) {
  return import(`../../../src/plugin/analytics/install-id.ts?${tag}`) as Promise<InstallIdModule>
}

function withEnv(vars: Record<string, string | undefined>, fn: () => void) {
  const saved = new Map(Object.keys(vars).map((key) => [key, process.env[key]]))
  for (const [key, value] of Object.entries(vars)) {
    if (value === undefined) delete process.env[key]
    else process.env[key] = value
  }
  try {
    fn()
  } finally {
    for (const [key, value] of saved) {
      if (value === undefined) delete process.env[key]
      else process.env[key] = value
    }
  }
}

test("first call generates a UUID v4, persists it and returns 32 hex chars", async () => {
  await using tmp = await tmpdir()
  const file = idFile(tmp.path)

  const id = expectId(await getAnalyticsInstallId(file))

  const raw = await fs.readFile(file, "utf8")
  // 安装器写 "UUID + 换行"（install 用 printf '%s\n'，install.ps1 写 CRLF），格式保持一致。
  expect(raw).toMatch(/^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}\n$/)
  expect(raw.trim().replace(/-/g, "")).toBe(id)
  if (process.platform !== "win32") {
    expect(await modeOf(file)).toBe(0o600)
    expect(await modeOf(path.dirname(file))).toBe(0o700)
  }
})

test("reuses an existing valid id and does not rewrite the file", async () => {
  await using tmp = await tmpdir()
  const file = idFile(tmp.path)
  await fs.mkdir(path.dirname(file), { recursive: true })
  // 大写也要接受（安装器正则含 A-F），但对外统一成小写去连字符。
  const existing = "6F9619FF-8B86-4D01-B42D-00C04FC964FF"
  await fs.writeFile(file, existing + "\n", { mode: 0o600 })
  const before = await fs.stat(file)

  const id = await getAnalyticsInstallId(file)

  expect(id).toBe(existing.toLowerCase().replace(/-/g, ""))
  // 一个字节都不许改：安装器写下的值必须原样保留，否则下一次安装/上报会换设备标识。
  expect(await fs.readFile(file, "utf8")).toBe(existing + "\n")
  expect((await fs.stat(file)).mtimeMs).toBe(before.mtimeMs)
})

test("adopts a file written by install.ps1 (CRLF + surrounding whitespace)", async () => {
  await using tmp = await tmpdir()
  const file = idFile(tmp.path)
  await fs.mkdir(path.dirname(file), { recursive: true })
  const existing = "6f9619ff-8b86-4d01-b42d-00c04fc964ff"
  await fs.writeFile(file, `  ${existing}\r\n`, { mode: 0o600 })

  expect(await getAnalyticsInstallId(file)).toBe(existing.replace(/-/g, ""))
  expect(await fs.readFile(file, "utf8")).toBe(`  ${existing}\r\n`)
})

describe("invalid persisted content is replaced atomically", () => {
  const cases: Array<[string, string]> = [
    ["an empty file", ""],
    ["random text", "not-a-uuid\n"],
    ["a v1 uuid (wrong version nibble)", "6f9619ff-8b86-1d01-b42d-00c04fc964ff\n"],
    ["a valid uuid followed by garbage", "6f9619ff-8b86-4d01-b42d-00c04fc964ff-extra\n"],
    ["a truncated uuid", "6f9619ff-8b86-4d01-b42d\n"],
  ]

  for (const [name, invalid] of cases) {
    test(name, async () => {
      await using tmp = await tmpdir()
      const file = idFile(tmp.path)
      await fs.mkdir(path.dirname(file), { recursive: true })
      await fs.writeFile(file, invalid)

      const id = expectId(await getAnalyticsInstallId(file))

      expect(id).not.toBe(invalid.trim().replace(/-/g, ""))
      const raw = await fs.readFile(file, "utf8")
      expect(raw.trim()).toMatch(UUID_V4)
      expect(raw.trim().replace(/-/g, "")).toBe(id)
      // tmp+rename 的临时文件必须清理干净，不能让 analytics 目录里留下垃圾。
      expect(await fs.readdir(path.dirname(file))).toEqual(["installer-install-id"])
    })
  }
})

test("concurrent calls in one process agree on one id and write one file (5 rounds)", async () => {
  for (let round = 0; round < 5; round++) {
    await using tmp = await tmpdir()
    const file = idFile(tmp.path)

    const ids = (await Promise.all(Array.from({ length: 4 }, () => getAnalyticsInstallId(file)))).map(expectId)

    expect(new Set(ids).size).toBe(1)
    const raw = await fs.readFile(file, "utf8")
    expect(raw.trim().replace(/-/g, "")).toBe(ids[0])
    expect(await fs.readdir(path.dirname(file))).toEqual(["installer-install-id"])
  }
})

test("independent module instances racing on a missing file end up with one id (simulated second process)", async () => {
  await using tmp = await tmpdir()
  const file = idFile(tmp.path)
  // query 后缀让 Bun 各自实例化一份模块：两个实例的进程内去重表互不可见，
  // 等价于安装器与 runtime 两个进程同时首次创建（O_EXCL 竞争 + 失败方重读采纳）。
  const [first, second] = await Promise.all([loadInstallId("race-a"), loadInstallId("race-b")])
  const [adopted, contested] = (
    await Promise.all([first.getAnalyticsInstallId(file), second.getAnalyticsInstallId(file)])
  ).map(expectId)

  expect(contested).toBe(adopted)
  expect((await fs.readFile(file, "utf8")).trim().replace(/-/g, "")).toBe(adopted)
  expect(await fs.readdir(path.dirname(file))).toEqual(["installer-install-id"])
})

test("returns undefined instead of throwing when the target path is a directory", async () => {
  await using tmp = await tmpdir()
  const file = idFile(tmp.path)
  await fs.mkdir(file, { recursive: true })

  await expect(getAnalyticsInstallId(file)).resolves.toBeUndefined()
  expect((await fs.stat(file)).isDirectory()).toBe(true)
  // rename 覆盖目录会失败，临时文件必须被清掉。
  expect(await fs.readdir(path.dirname(file))).toEqual(["installer-install-id"])
})

test("returns undefined instead of throwing when the parent path is a regular file", async () => {
  await using tmp = await tmpdir()
  const blocker = path.join(tmp.path, "blocker")
  await fs.writeFile(blocker, "not a directory")
  const file = path.join(blocker, "analytics", "installer-install-id")

  // fail-closed：取不到就返回 undefined（调用方省略 deviceId），绝不能抛异常打断打点链路。
  await expect(getAnalyticsInstallId(file)).resolves.toBeUndefined()
  expect(await fs.readFile(blocker, "utf8")).toBe("not a directory")
})

// Windows chmod(0000) 不会撤销 ACL 读取权限；目录读取失败用例仍覆盖 fail-closed 行为。
test.skipIf(process.platform === "win32")("an unreadable existing file yields undefined instead of rotating the id", async () => {
  await using tmp = await tmpdir()
  const file = idFile(tmp.path)
  await fs.mkdir(path.dirname(file), { recursive: true })
  const original = "6f9619ff-8b86-4d01-b0a2-001122334455"
  await fs.writeFile(file, original + "\n", { mode: 0o600 })
  await fs.chmod(file, 0o000)

  // 读不了 ≠ 内容非法：不能换一个新 UUID，否则整台机器的设备标识会悄悄漂移。
  await expect(getAnalyticsInstallId(file)).resolves.toBeUndefined()

  await fs.chmod(file, 0o600)
  expect(await fs.readFile(file, "utf8")).toBe(original + "\n")
})


test("defaults to INSTALL_ID_FILE and caches the value on later calls", async () => {
  const fresh = await loadInstallId("default-path")
  const first = expectId(await fresh.getAnalyticsInstallId())

  expect((await fs.readFile(fresh.INSTALL_ID_FILE, "utf8")).trim().replace(/-/g, "")).toBe(first)
  expect(await fresh.getAnalyticsInstallId()).toBe(first)
})

test("INSTALL_ID_FILE is derived from machineRoot() at module load time", async () => {
  const fresh = await loadInstallId("constant-path")

  expect(machineRoot()).toBe(path.resolve(sharedRoot))
  expect(fresh.INSTALL_ID_FILE).toBe(path.join(path.resolve(sharedRoot), "analytics", "installer-install-id"))
})

describe("machineRoot resolution matches the installers", () => {
  test("DEVECO_SHARED_ROOT wins over XDG_DATA_HOME and resolves relative paths", async () => {
    await using tmp = await tmpdir()
    withEnv({ DEVECO_SHARED_ROOT: path.join(tmp.path, "shared"), XDG_DATA_HOME: path.join(tmp.path, "xdg") }, () => {
      expect(machineRoot()).toBe(path.join(tmp.path, "shared"))
    })
    withEnv({ DEVECO_SHARED_ROOT: "relative-root", XDG_DATA_HOME: path.join(tmp.path, "xdg") }, () => {
      expect(machineRoot()).toBe(path.resolve("relative-root"))
    })
  })

  test("blank DEVECO_SHARED_ROOT is ignored", async () => {
    await using tmp = await tmpdir()
    withEnv({ DEVECO_SHARED_ROOT: "   ", XDG_DATA_HOME: path.join(tmp.path, "xdg") }, () => {
      expect(machineRoot()).toBe(path.join(tmp.path, "xdg", "deveco"))
    })
  })

  test("absolute XDG_DATA_HOME is used like the installer's XDG_DATA_HOME fallback", async () => {
    await using tmp = await tmpdir()
    const xdg = path.join(tmp.path, "xdg-data")
    withEnv(
      { DEVECO_SHARED_ROOT: undefined, XDG_DATA_HOME: xdg, DEVECO_TEST_HOME: path.join(tmp.path, "home") },
      () => {
        // install:163 与 install.ps1:50 都是 "<XDG_DATA_HOME 或 ~/.local/share>/deveco"。
        expect(machineRoot()).toBe(path.join(xdg, "deveco"))
      },
    )
  })

  test("relative XDG_DATA_HOME is ignored per the XDG spec, falling back to home", async () => {
    await using tmp = await tmpdir()
    const home = path.join(tmp.path, "home")
    withEnv({ DEVECO_SHARED_ROOT: undefined, XDG_DATA_HOME: "relative/xdg", DEVECO_TEST_HOME: home }, () => {
      expect(machineRoot()).toBe(path.join(home, ".local", "share", "deveco"))
    })
  })

  test("falls back to DEVECO_TEST_HOME or the OS home when XDG_DATA_HOME is unset", async () => {
    await using tmp = await tmpdir()
    const home = path.join(tmp.path, "home")
    withEnv({ DEVECO_SHARED_ROOT: undefined, XDG_DATA_HOME: undefined, DEVECO_TEST_HOME: home }, () => {
      expect(machineRoot()).toBe(path.join(home, ".local", "share", "deveco"))
    })
  })
})
