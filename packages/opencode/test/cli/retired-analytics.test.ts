import { expect, test } from "bun:test"
import fs from "node:fs/promises"
import path from "node:path"
import { Flock } from "@opencode-ai/core/util/flock"
import { tmpdir } from "../fixture/fixture"
import { isolatedEnv } from "../lib/cli-process"
import { removeRetiredAnalyticsFiles } from "@/cli/retired-analytics"

test.each(["default", "deveco-studio"])(
  "%s startup discards only retired analytics files when signed out",
  async (mode) => {
    await using tmp = await tmpdir()
    const studio = path.join(tmp.path, "studio")
    const cliData = path.join(tmp.path, ".local", "share", "deveco")
    const studioData = path.join(studio, "data")
    const root = path.join(mode === "default" ? cliData : studioData, "analytics")
    const other = path.join(mode === "default" ? studioData : cliData, "analytics", "analytics-magpie.json")
    await Bun.write(other, "other installation")
    const retired = [
      "analytics-magpie.json",
      "analytics-magpie.json.123.3f2a1b4c-5d6e-4f70-8a9b-0c1d2e3f4051.tmp",
      "log/analytics-magpie.log",
    ]
    const kept = [
      "analytics.json",
      "log/analytics.log",
      "dump/events-2026-01-01.jsonl",
      "analytics-magpie.json.bak",
      "analytics-magpie.json.123.unrelated.tmp",
      "analytics.json.123.3f2a1b4c-5d6e-4f70-8a9b-0c1d2e3f4051.tmp",
    ]
    for (const name of [...retired, ...kept]) await Bun.write(path.join(root, name), "opaque data")

    const cli = Bun.spawn([process.execPath, "run", "--conditions=browser", "src/index.ts", "debug", "paths"], {
      cwd: path.resolve(import.meta.dir, "../.."),
      env: { ...process.env, ...isolatedEnv(tmp.path, "{}"), DEVECO_RUNTIME_MODE: mode, DEVECO_STORAGE_ROOT: studio },
      timeout: 20_000,
      stdout: "pipe",
      stderr: "pipe",
    })
    const [code, stdout, stderr] = await Promise.all([
      cli.exited,
      Bun.readableStreamToText(cli.stdout),
      Bun.readableStreamToText(cli.stderr),
    ])
    expect(code, stderr).toBe(0)
    expect(stdout).toContain(path.dirname(root))
    expect(await Bun.file(other).text()).toBe("other installation")
    for (const name of retired) expect(await fs.exists(path.join(root, name))).toBe(false)
    for (const name of kept) expect(await Bun.file(path.join(root, name)).text()).toBe("opaque data")
  },
  30_000,
)

test("startup leaves a busy queue alone and retries after an old writer releases the lock", async () => {
  await using tmp = await tmpdir()
  const file = path.join(tmp.path, "analytics", "analytics-magpie.json")
  await Bun.write(file, "in use")
  await Flock.withLock(`analytics-magpie:${file}`, async () => {
    await removeRetiredAnalyticsFiles(tmp.path)
    expect(await Bun.file(file).text()).toBe("in use")
  })
  await removeRetiredAnalyticsFiles(tmp.path)
  expect(await fs.exists(file)).toBe(false)
})

test("cleanup is idempotent and never follows redirected analytics directories", async () => {
  await using tmp = await tmpdir()
  const dir = path.join(tmp.path, "analytics")
  const external = path.join(tmp.path, "external")
  const queue = path.join(external, "analytics-magpie.json")
  const log = path.join(external, "analytics-magpie.log")
  await removeRetiredAnalyticsFiles(tmp.path)
  expect(await fs.exists(dir)).toBe(false)
  await Bun.write(queue, "keep")
  await Bun.write(log, "keep")
  const type = process.platform === "win32" ? "junction" : "dir"
  await fs.symlink(external, dir, type)
  await removeRetiredAnalyticsFiles(tmp.path)
  expect(await Bun.file(queue).text()).toBe("keep")
  const other = path.join(tmp.path, "other")
  const root = path.join(other, "analytics")
  await Bun.write(path.join(root, "analytics-magpie.json"), "old")
  await fs.symlink(external, path.join(root, "log"), type)
  await removeRetiredAnalyticsFiles(other)
  await removeRetiredAnalyticsFiles(other)
  expect(await fs.exists(path.join(root, "analytics-magpie.json"))).toBe(false)
  expect(await Bun.file(log).text()).toBe("keep")
})

test("an inaccessible queue does not prevent log cleanup or remove directories", async () => {
  await using tmp = await tmpdir()
  const queue = path.join(tmp.path, "analytics", "analytics-magpie.json")
  const log = path.join(tmp.path, "analytics", "log", "analytics-magpie.log")
  await Bun.write(path.join(queue, "keep"), "data")
  await Bun.write(log, "old")
  await removeRetiredAnalyticsFiles(tmp.path)
  expect(await Bun.file(path.join(queue, "keep")).text()).toBe("data")
  expect(await fs.exists(log)).toBe(false)
})
