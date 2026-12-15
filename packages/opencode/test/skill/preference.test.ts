import { afterEach, describe, expect, it } from "bun:test"
import fs from "node:fs/promises"
import os from "node:os"
import path from "node:path"
import { Flock } from "@opencode-ai/core/util/flock"
import { SkillPreference } from "../../src/skill/preference"
import { withTimeout } from "../../src/util/timeout"

const roots: string[] = []

afterEach(async () => {
  await Promise.all(roots.splice(0).map((root) => fs.rm(root, { recursive: true, force: true })))
})

describe("skill preferences", () => {
  it("reads missing and saved preferences while the writer lock is held", async () => {
    const root = await fs.mkdtemp(path.join(os.tmpdir(), "deveco-skill-preferences-"))
    roots.push(root)
    const file = path.join(root, "skill-preferences.json")
    await using _ = await Flock.acquire(`skill-preferences:${file}`)
    const read = () => withTimeout(SkillPreference.disabled(root, "project-a"), 1000)

    expect(await read()).toEqual({ global: new Set(), project: new Set() })
    await fs.writeFile(file, JSON.stringify({ global: ["one"], projects: { "project-a": ["two"] } }))
    expect(await read()).toEqual({ global: new Set(["one"]), project: new Set(["two"]) })
  })

  it("keeps concurrent global and per-project updates separate", async () => {
    const root = await fs.mkdtemp(path.join(os.tmpdir(), "deveco-skill-preferences-"))
    roots.push(root)

    await Promise.all([
      SkillPreference.setEnabled(root, "project-a", "global", "global-skill", false),
      SkillPreference.setEnabled(root, "project-a", "project", "project-skill", false),
    ])

    const projectA = await SkillPreference.disabled(root, "project-a")
    const projectB = await SkillPreference.disabled(root, "project-b")

    expect(projectA.global.has("global-skill")).toBe(true)
    expect(projectB.global.has("global-skill")).toBe(true)
    expect(projectA.project.has("project-skill")).toBe(true)
    expect(projectB.project.has("project-skill")).toBe(false)
  })

  it("re-enables one project without changing another project", async () => {
    const root = await fs.mkdtemp(path.join(os.tmpdir(), "deveco-skill-preferences-"))
    roots.push(root)

    await SkillPreference.setEnabled(root, "project-a", "project", "shared-name", false)
    await SkillPreference.setEnabled(root, "project-b", "project", "shared-name", false)
    await SkillPreference.setEnabled(root, "project-a", "project", "shared-name", true)

    expect((await SkillPreference.disabled(root, "project-a")).project.has("shared-name")).toBe(false)
    expect((await SkillPreference.disabled(root, "project-b")).project.has("shared-name")).toBe(true)
  })

  it("reads the previous name-only format as global state", async () => {
    const root = await fs.mkdtemp(path.join(os.tmpdir(), "deveco-skill-preferences-"))
    roots.push(root)
    await fs.writeFile(path.join(root, "skill-preferences.json"), JSON.stringify({ disabled: ["legacy-skill"] }))

    const state = await SkillPreference.disabled(root, "project-a")
    expect(state.global.has("legacy-skill")).toBe(true)
    expect(state.project.size).toBe(0)
  })
})
