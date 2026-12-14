import { beforeEach, expect } from "bun:test"
import fs from "node:fs/promises"
import path from "node:path"
import { Effect, Layer } from "effect"
import { Global } from "@opencode-ai/core/global"
import { FSUtil } from "@opencode-ai/core/fs-util"
import { Config } from "../../src/config/config"
import { CrossSpawnSpawner } from "@opencode-ai/core/cross-spawn-spawner"
import { RuntimeFlags } from "../../src/effect/runtime-flags"
import { EventV2Bridge } from "../../src/event-v2-bridge"
import { Skill } from "../../src/skill"
import { Discovery } from "../../src/skill/discovery"
import { provideTmpdirInstance, tmpdirScoped } from "../fixture/fixture"
import { markPluginDependenciesReady } from "../fixture/plugin"
import { testEffect } from "../lib/effect"

const it = testEffect(CrossSpawnSpawner.defaultLayer)
const runtime = path.join(Global.Path.data, "skills")

beforeEach(async () => {
  if (!Global.Path.data.includes("opencode-test-data-")) throw new Error("Expected the isolated test data directory")
  await fs.rm(runtime, { force: true, recursive: true })
})

function write(root: string, folder: string, name = folder, marker?: string) {
  return Effect.promise(async () => {
    const file = path.join(root, folder, "SKILL.md")
    await Bun.write(file, `---\nname: ${name}\ndescription: ${folder}\n---\n${folder}\n`)
    if (marker) await Bun.write(path.join(root, folder, ".deveco-harness.json"), marker)
    return file
  })
}

const managed = JSON.stringify({ owner: "deveco-harness", hash: "old" })

function scenario(
  title: string,
  run: (ctx: { global: string; project: string; bundle: string; skill: Skill.Interface }) => Effect.gen.Return<void>,
  options: { registered?: boolean; disabled?: boolean; pure?: boolean } = {},
) {
  it.live(
    title,
    Effect.gen(function* () {
      const config = yield* tmpdirScoped()
      yield* Effect.promise(() => markPluginDependenciesReady(config))
      const global = path.join(config, "skills")
      const previous = process.env.DEVECO_CONFIG_DIR
      process.env.DEVECO_CONFIG_DIR = config
      yield* Effect.addFinalizer(() =>
        Effect.sync(() => {
          if (previous === undefined) delete process.env.DEVECO_CONFIG_DIR
          else process.env.DEVECO_CONFIG_DIR = previous
        }),
      )
      const layer = Skill.layer.pipe(
        Layer.provide(Discovery.defaultLayer),
        Layer.provide(EventV2Bridge.defaultLayer),
        Layer.provide(FSUtil.defaultLayer),
        Layer.provide(Global.layer),
        Layer.provide(
          RuntimeFlags.layer({ disableDefaultSkills: options.disabled ?? false, pure: options.pure ?? false }),
        ),
        Layer.provideMerge(Config.defaultLayer),
      )
      return yield* provideTmpdirInstance(
        (dir) =>
          Effect.gen(function* () {
            const bundle = path.join(dir, "dist", "skill")
            const cfg = yield* (yield* Config.Service).get()
            if (options.registered !== false && cfg.skills)
              Object.defineProperty(cfg.skills, Symbol.for("deveco.harness.skillRoot"), { value: bundle })
            yield* run({ global, project: path.join(dir, ".agents", "skills"), bundle, skill: yield* Skill.Service })
          }).pipe(Effect.provide(layer)),
        { config: { skills: { paths: [global, "dist/skill", "dist"] } } },
      )
    }),
  )
}

scenario("reads packaged Skills in place and preserves preferences", function* ({ global, bundle, skill }) {
  const current = yield* write(bundle, "current")
  yield* write(bundle, "current/docs", "sample")
  const old = yield* write(global, "current", "current", managed)
  yield* write(global, "current/sdk/docs", "legacy-example")
  yield* write(global, "retired", "retired", managed)
  yield* write(global, "personal")
  expect(yield* skill.get("current")).toMatchObject({ location: current, scope: "global" })
  expect(yield* skill.get("sample")).toBeUndefined()
  expect(yield* skill.get("legacy-example")).toBeUndefined()
  expect(yield* skill.get("retired")).toBeDefined()
  expect(yield* skill.get("personal")).toBeDefined()
  expect(yield* Effect.promise(() => Bun.file(old).text())).toContain("name: current")
  expect(yield* Effect.promise(() => Bun.file(path.join(runtime, "current/SKILL.md")).exists())).toBe(false)
  expect(yield* skill.dirs()).toContain(path.dirname(current))
  yield* skill.setEnabled("current", "global", false).pipe(Effect.orDie)
  expect(yield* skill.get("current")).toBeUndefined()
  expect(yield* skill.dirs()).not.toContain(path.dirname(current))
  expect((yield* skill.statuses()).find((item) => item.name === "current")).toMatchObject({
    enabled: false,
    scope: "global",
    bundled: true,
    location: current,
  })
})

scenario("uses manifest names for renamed, nested and edited copies", function* ({ global, bundle, skill }) {
  const current = yield* write(bundle, "current")
  const edited = yield* write(global, "current", "edited", managed)
  yield* write(global, "renamed", "current")
  yield* write(global, "renamed/docs", "legacy-example")
  yield* write(global, "group/nested", "current")
  yield* write(global, "group/another", "another")
  expect((yield* skill.get("current"))?.location).toBe(current)
  expect((yield* skill.get("edited"))?.location).toBe(edited)
  expect(yield* skill.get("legacy-example")).toBeUndefined()
  expect(yield* skill.get("another")).toBeDefined()
  const marker = Bun.file(path.join(global, "current/.deveco-harness.json"))
  expect(yield* Effect.promise(() => marker.text())).toBe(managed)
})

scenario("prefers native defaults over package and global copies", function* ({ global, bundle, skill }) {
  yield* write(bundle, "customize-deveco")
  yield* write(global, "customize-deveco")
  yield* write(global, "customize-deveco/sdk", "legacy-example")
  expect(yield* skill.get("customize-deveco")).toMatchObject({
    location: path.join(runtime, "customize-deveco/SKILL.md"),
    scope: "builtin",
  })
  expect(yield* skill.get("legacy-example")).toBeUndefined()
})

scenario("lets projects override package and global copies", function* ({ global, project, bundle, skill }) {
  yield* write(global, "shared")
  yield* write(bundle, "shared")
  const location = yield* write(project, "shared")
  expect(yield* skill.get("shared")).toMatchObject({ location, scope: "project" })
})

scenario("falls back for missing or invalid package entries", function* ({ global, bundle, skill }) {
  yield* Effect.promise(() => Bun.write(path.join(bundle, "broken/SKILL.md"), "---\nname: 42\n---\nbroken"))
  yield* write(global, "good")
  const good = yield* write(bundle, "good")
  const broken = yield* write(global, "broken")
  const missing = yield* write(global, "missing")
  expect((yield* skill.get("good"))?.location).toBe(good)
  expect((yield* skill.get("broken"))?.location).toBe(broken)
  expect((yield* skill.get("missing"))?.location).toBe(missing)
})

scenario(
  "pure mode only loads native defaults",
  function* ({ bundle, skill }) {
    yield* write(bundle, "current")
    expect(yield* skill.get("customize-deveco")).toBeDefined()
    expect(yield* skill.get("current")).toBeUndefined()
  },
  { pure: true },
)

scenario(
  "disabled defaults keep global and project Skills",
  function* ({ global, project, bundle, skill }) {
    yield* write(bundle, "current")
    yield* write(global, "personal")
    yield* write(project, "custom")
    expect((yield* skill.statuses()).map((s) => s.name)).toEqual(["custom", "personal"])
    expect(yield* Effect.promise(() => Bun.file(path.join(runtime, ".version")).exists())).toBe(false)
  },
  { disabled: true },
)

scenario("keeps previous installations when the package is absent", function* ({ global, skill }) {
  const file = yield* write(global, "previous", "previous", managed)
  expect((yield* skill.get("previous"))?.location).toBe(file)
})

scenario(
  "a project manifest alone does not register Harness",
  function* ({ global, bundle, skill }) {
    yield* write(global, "previous", "previous", managed)
    const manifest = path.join(bundle, "..", "skills-source.json")
    yield* Effect.promise(() => Bun.write(manifest, JSON.stringify({ skills: ["local"] })))
    const location = yield* write(bundle, "local")
    expect(yield* skill.get("local")).toMatchObject({ location, scope: "project" })
    expect(yield* Effect.promise(() => Bun.file(path.join(runtime, "local/SKILL.md")).exists())).toBe(false)
    expect(yield* skill.get("previous")).toBeDefined()
  },
  { registered: false },
)
