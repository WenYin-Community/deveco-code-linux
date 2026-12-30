import { expect, test } from "bun:test"
import fs from "node:fs/promises"
import path from "node:path"
import { tmpdir } from "../fixture/fixture"

test("npm postinstall installs host resources without a direct CLI dependency or entry marker", async () => {
  await using tmp = await tmpdir()
  const root = path.join(tmp.path, "npm host with spaces")
  const platform = process.platform === "win32" ? "windows" : process.platform
  const name = `@deveco/deveco-code-${platform}-${process.arch}`
  const native = path.join(root, "node_modules", ...name.split("/"))
  const binary = path.join(native, "bin", process.platform === "win32" ? "deveco.exe" : "deveco")
  await fs.mkdir(path.dirname(binary), { recursive: true })
  await fs.copyFile(process.execPath, binary)
  await Bun.write(path.join(native, "package.json"), JSON.stringify({ name, version: "1.0.0" }))
  await Bun.write(path.join(native, "vendor", "fixture", "resource.txt"), "host resource")
  await Bun.write(
    path.join(root, "package.json"),
    JSON.stringify({
      name: "@deveco/deveco-code",
      version: "1.0.0",
      optionalDependencies: { [name]: "1.0.0" },
    }),
  )
  await fs.copyFile(path.resolve(import.meta.dir, "../../script/postinstall.mjs"), path.join(root, "postinstall.mjs"))
  const child = Bun.spawn([process.execPath, path.join(root, "postinstall.mjs")], {
    cwd: root,
    stdout: "pipe",
    stderr: "pipe",
    timeout: 15_000,
  })
  const [code, stderr] = await Promise.all([child.exited, Bun.readableStreamToText(child.stderr)])
  expect(code, stderr).toBe(0)
  // Non-Windows platforms land the platform-named binary beside the launcher.
  // OpenHarmony lands no redundant copy: the bin/deveco launcher resolves the
  // platform package under node_modules directly (stale .exe landings are cleaned).
  // Widened to string: @types/node's Platform union lacks "openharmony" (TS2367).
  const landedBinary = path.join(root, "bin", process.platform === "win32" ? "deveco.exe" : "deveco")
  expect(await Bun.file(landedBinary).exists()).toBe((process.platform as string) !== "openharmony")
  expect(await Bun.file(path.join(root, "vendor", "fixture", "resource.txt")).text()).toBe("host resource")
  expect(await Bun.file(path.join(root, "vendor", ".deveco-cli-entry")).exists()).toBe(false)
})

test("Windows launcher reuses the postinstall binary and only probes AVX2 for package selection", async () => {
  await using tmp = await tmpdir()
  const installed = path.join(tmp.path, "bin", "deveco.exe")
  const cached = path.join(tmp.path, "bin", ".deveco")
  const packages = path.join(tmp.path, "node_modules/@deveco")
  const baseline = path.join(packages, "deveco-code-windows-x64-baseline/bin/deveco.exe")
  await Bun.write(path.join(tmp.path, "bin", "deveco.cjs"), Bun.file(path.resolve(import.meta.dir, "../../bin/deveco")))
  await Bun.write(path.join(packages, "deveco-code-windows-x64/bin/deveco.exe"), "standard")
  await Bun.write(baseline, "baseline")

  // Isolate the Windows platform and process probes so this also runs on Unix.
  const script = `
    const os = require("os")
    os.platform = () => "win32"
    os.arch = () => "x64"
    const cp = require("child_process")
    cp.spawnSync = (exe) => { console.log(exe); return { status: 0, stdout: "False" } }
    cp.spawn = (file) => { console.log(file); process.exit(0) }
    require("./bin/deveco.cjs")
  `
  async function launch(override = "") {
    const child = Bun.spawn([process.execPath, "-e", script], {
      cwd: tmp.path,
      env: { ...process.env, DEVECO_BIN_PATH: override },
      stdout: "pipe",
    })
    expect(await child.exited).toBe(0)
    return (await Bun.readableStreamToText(child.stdout)).trim().split(/\r?\n/)
  }

  expect(await launch()).toEqual(["powershell.exe", baseline])
  await Bun.write(installed, "")
  expect(await launch()).toEqual(["powershell.exe", baseline])
  await Bun.write(installed, "installed")
  expect(await launch()).toEqual([installed])
  await Bun.write(cached, "cached")
  expect(await launch()).toEqual([cached])
  expect(await launch("custom.exe")).toEqual(["custom.exe"])
})
