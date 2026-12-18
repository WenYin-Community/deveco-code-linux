import { expect, test } from "bun:test"
import fs from "fs/promises"
import path from "path"
import { Global } from "@opencode-ai/core/global"
import { Flock } from "@opencode-ai/core/util/flock"
import { Hash } from "@opencode-ai/core/util/hash"
import { getOrCreateProjectId } from "@/plugin/analytics/project-id"
import { withTimeout } from "@/util/timeout"
import { tmpdir } from "../../fixture/fixture"

test("project id is stable per directory and different across directories", async () => {
  await using tmp = await tmpdir()
  const dataDir = path.join(tmp.path, "data")
  const firstProject = path.join(tmp.path, "projects", "first")
  const secondProject = path.join(tmp.path, "projects", "second")
  await fs.mkdir(firstProject, { recursive: true })
  await fs.mkdir(secondProject, { recursive: true })

  const first = await getOrCreateProjectId(firstProject, dataDir)
  const repeated = await getOrCreateProjectId(firstProject, dataDir)
  const second = await getOrCreateProjectId(secondProject, dataDir)

  expect(first).toMatch(/^[0-9a-f-]{36}$/)
  expect(repeated).toBe(first)
  expect(second).not.toBe(first)
  expect(await getOrCreateProjectId(firstProject, dataDir)).toBe(first)
})

test("an existing project id is readable while the storage lock is held", async () => {
  await using tmp = await tmpdir()
  const id = await getOrCreateProjectId(tmp.path, tmp.path)
  const file = path.join(tmp.path, "analytics", "project-ids.json")
  const key = `analytics-project-ids:${file}`
  await using _ = await Flock.acquire(key)
  const lock = path.join(Global.Path.state, "locks", `${Hash.fast(key)}.lock`)
  const meta = Bun.file(path.join(lock, "meta.json"))
  const owner = await meta.text()
  const heartbeat = await fs.stat(path.join(lock, "heartbeat"))

  expect(await withTimeout(getOrCreateProjectId(tmp.path, tmp.path), 1000)).toBe(id)
  expect(await meta.text()).toBe(owner)
  expect((await fs.stat(path.join(lock, "heartbeat"))).mtimeMs).toBe(heartbeat.mtimeMs)
})

test("concurrent creators agree on each id and persist both projects", async () => {
  await using tmp = await tmpdir()
  const other = path.join(tmp.path, "other")
  await fs.mkdir(other)
  const [first, repeated, second] = await Promise.all(
    [tmp.path, tmp.path, other].map((dir) => getOrCreateProjectId(dir, tmp.path)),
  )

  expect(repeated).toBe(first)
  expect(second).not.toBe(first)
  expect(await getOrCreateProjectId(tmp.path, tmp.path)).toBe(first)
  expect(await getOrCreateProjectId(other, tmp.path)).toBe(second)
})

test("a normalized path reuses an existing version 1 project id", async () => {
  await using tmp = await tmpdir()
  const id = "71ce3b50-f3ab-47b6-acc4-a4970821c0f1"
  const windows = process.platform === "win32"
  const hash = Hash.sha256(windows ? tmp.path.toLowerCase() : tmp.path)
  const file = path.join(tmp.path, "analytics", "project-ids.json")
  await Bun.write(file, JSON.stringify({ schemaVersion: 1, projects: { [hash]: id } }))

  const directory = windows ? tmp.path.toUpperCase() : tmp.path
  expect(await getOrCreateProjectId(`${directory}${path.sep}.`, tmp.path)).toBe(id)
})

test("project id storage contains only directory hashes and UUIDs", async () => {
  await using tmp = await tmpdir()
  const dataDir = path.join(tmp.path, "data")
  const project = path.join(tmp.path, "private-project")
  await fs.mkdir(project, { recursive: true })

  const projectId = await getOrCreateProjectId(project, dataDir)
  const file = path.join(dataDir, "analytics", "project-ids.json")
  const text = await fs.readFile(file, "utf8")
  const stored = JSON.parse(text) as { schemaVersion: number; projects: Record<string, string> }

  expect(text).not.toContain(project)
  expect(stored.schemaVersion).toBe(1)
  expect(Object.keys(stored.projects)).toHaveLength(1)
  expect(Object.keys(stored.projects)[0]).toMatch(/^[0-9a-f]{64}$/)
  expect(Object.values(stored.projects)).toEqual([projectId])
  if (process.platform !== "win32") {
    expect((await fs.stat(path.dirname(file))).mode & 0o777).toBe(0o700)
    expect((await fs.stat(file)).mode & 0o777).toBe(0o600)
  }
})
