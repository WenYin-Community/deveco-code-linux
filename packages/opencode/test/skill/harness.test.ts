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

type ScenarioOptions = {
  registered?: boolean
  disabled?: boolean
  pure?: boolean
  claudeSkills?: boolean
  paths?: string[]
  urlSkill?: string
}

type ScenarioContext = {
  global: string
  project: string
  directory: string
  home: string
  agents: string
  claude: string
  bundle: string
  skill: Skill.Interface
}

function useTestEnvironment(config: string, home: string) {
  return Effect.gen(function* () {
    const previousConfig = process.env.DEVECO_CONFIG_DIR
    const previousHome = process.env.DEVECO_TEST_HOME
    process.env.DEVECO_CONFIG_DIR = config
    process.env.DEVECO_TEST_HOME = home
    // Config.directories snapshots the existing ~/.deveco at instance init.
    yield* Effect.promise(() => fs.mkdir(path.join(home, ".deveco", "skills"), { recursive: true }))
    yield* Effect.promise(() => markPluginDependenciesReady(path.join(home, ".deveco")))
    yield* Effect.addFinalizer(() =>
      Effect.sync(() => {
        if (previousConfig === undefined) delete process.env.DEVECO_CONFIG_DIR
        else process.env.DEVECO_CONFIG_DIR = previousConfig
        if (previousHome === undefined) delete process.env.DEVECO_TEST_HOME
        else process.env.DEVECO_TEST_HOME = previousHome
      }),
    )
  })
}

function skillLayer(options: ScenarioOptions) {
  return Skill.layer.pipe(
    Layer.provide(Discovery.defaultLayer),
    Layer.provide(EventV2Bridge.defaultLayer),
    Layer.provide(FSUtil.defaultLayer),
    Layer.provide(Global.layer),
    Layer.provide(
      RuntimeFlags.layer({
        disableDefaultSkills: options.disabled ?? false,
        pure: options.pure ?? false,
        ...(options.claudeSkills ? { disableClaudeCodeSkills: false } : {}),
      }),
    ),
    Layer.provideMerge(Config.defaultLayer),
  )
}

function skillSourceServer(name: string) {
  return Bun.serve({
    port: 0,
    fetch(req) {
      const pathname = new URL(req.url).pathname
      if (pathname === "/.well-known/skills/index.json")
        return Response.json({ skills: [{ name, files: ["SKILL.md"] }] })
      if (pathname === `/.well-known/${name}/SKILL.md` || pathname === `/.well-known/skills/${name}/SKILL.md`)
        return new Response(`---\nname: ${name}\ndescription: url-skill\n---\n${name}\n`)
      return new Response("Not Found", { status: 404 })
    },
  })
}

function withSkillInstance(
  paths: { global: string; home: string; urls?: string[] },
  options: ScenarioOptions,
  run: (ctx: ScenarioContext) => Effect.gen.Return<void>,
) {
  const layer = skillLayer(options)
  const skills = {
    paths: [paths.global, "dist/skill", "dist", ...(options.paths ?? [])],
    ...(paths.urls ? { urls: paths.urls } : {}),
  }
  return provideTmpdirInstance(
    (dir) =>
      Effect.gen(function* () {
        const bundle = path.join(dir, "dist", "skill")
        const cfg = yield* (yield* Config.Service).get()
        if (options.registered !== false && cfg.skills)
          Object.defineProperty(cfg.skills, Symbol.for("deveco.harness.skillRoot"), { value: bundle })
        yield* run({
          global: paths.global,
          project: path.join(dir, ".agents", "skills"),
          directory: dir,
          home: paths.home,
          agents: path.join(paths.home, ".agents", "skills"),
          claude: path.join(paths.home, ".claude", "skills"),
          bundle,
          skill: yield* Skill.Service,
        })
      }).pipe(Effect.provide(layer)),
    { config: { skills } },
  )
}

function scenario(
  title: string,
  run: (ctx: ScenarioContext) => Effect.gen.Return<void>,
  options: ScenarioOptions = {},
) {
  it.live(
    title,
    Effect.gen(function* () {
      const config = yield* tmpdirScoped()
      const home = yield* tmpdirScoped()
      yield* Effect.promise(() => markPluginDependenciesReady(config))
      yield* useTestEnvironment(config, home)
      const server = options.urlSkill ? skillSourceServer(options.urlSkill) : undefined
      yield* Effect.addFinalizer(() => Effect.sync(() => server?.stop(true)))
      const urls = server ? [`http://127.0.0.1:${server.port}/.well-known/skills/`] : undefined
      yield* withSkillInstance({ global: path.join(config, "skills"), home, urls }, options, run)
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

scenario("hides the legacy alias when the built-in Skill loads", function* ({ global, home, agents, skill }) {
  yield* write(global, "hmos-design2arkts")
  yield* write(path.join(home, ".deveco", "skills"), "hmos-design2arkts")
  yield* write(path.join(home, ".deveco", "skills"), "hmos-design2arkts/nested", "home-deveco-legacy-docs")
  yield* write(agents, "hmos-design2arkts")
  yield* write(agents, "hmos-design2arkts/docs", "legacy-docs")
  yield* write(agents, "hmos-d2a")
  yield* write(path.join(home, ".deveco", "skills"), "hmos-d2a")
  expect((yield* skill.get("hmos-design-to-arkts"))?.location).toBe(path.join(runtime, "hmos-design-to-arkts/SKILL.md"))
  expect(yield* skill.get("hmos-design2arkts")).toBeUndefined()
  expect(yield* skill.get("hmos-d2a")).toBeUndefined()
  expect(yield* skill.get("home-deveco-legacy-docs")).toBeUndefined()
  expect(yield* skill.get("legacy-docs")).toBeUndefined()
})

scenario("discovers global skills under ~/.deveco/skills", function* ({ home, skill }) {
  const location = yield* write(path.join(home, ".deveco", "skills"), "home-deveco-skill")
  expect(yield* skill.get("home-deveco-skill")).toMatchObject({ location, scope: "global" })
})

scenario(
  "falls back to the legacy alias when the built-in Skill does not load",
  function* ({ agents, skill }) {
    const location = yield* write(agents, "hmos-design2arkts")
    const d2a = yield* write(agents, "hmos-d2a")
    expect(yield* skill.get("hmos-design-to-arkts")).toBeUndefined()
    expect((yield* skill.get("hmos-design2arkts"))?.location).toBe(location)
    expect(yield* skill.get("hmos-d2a")).toMatchObject({ location: d2a, scope: "global" })
  },
  { disabled: true },
)

scenario(
  "negative control: global copies load when defaults do not load",
  function* ({ agents, skill }) {
    const builtin = yield* write(agents, "hmos-design-to-arkts")
    const alias = yield* write(agents, "hmos-design2arkts")
    const customize = yield* write(agents, "customize-deveco")
    expect(yield* skill.get("hmos-design-to-arkts")).toMatchObject({ location: builtin, scope: "global" })
    expect(yield* skill.get("hmos-design2arkts")).toMatchObject({ location: alias, scope: "global" })
    expect(yield* skill.get("customize-deveco")).toMatchObject({ location: customize, scope: "global" })
  },
  { disabled: true },
)

scenario("keeps project overrides for the legacy alias and same-name Skills", function* ({ agents, project, skill }) {
  yield* write(agents, "hmos-design2arkts")
  yield* write(agents, "customize-deveco")
  const projectAlias = yield* write(project, "hmos-design2arkts")
  const projectBuiltin = yield* write(project, "customize-deveco")
  expect(yield* skill.get("hmos-design-to-arkts")).toBeDefined()
  expect(yield* skill.get("customize-deveco")).toMatchObject({ location: projectBuiltin, scope: "project" })
  expect(yield* skill.get("hmos-design2arkts")).toMatchObject({ location: projectAlias, scope: "project" })
})

scenario("keeps the project .deveco override for the legacy alias", function* ({ agents, directory, skill }) {
  yield* write(agents, "hmos-design2arkts")
  const location = yield* write(path.join(directory, ".deveco", "skills"), "hmos-design2arkts")
  expect(yield* skill.get("hmos-design2arkts")).toMatchObject({ location, scope: "project" })
})

scenario("ignores same-name copies in global .agents/skills only", function* ({ agents, project, bundle, skill }) {
  yield* write(agents, "hmos-design-to-arkts")
  yield* write(agents, "hmos-design-to-arkts/docs", "global-legacy-docs")
  yield* write(agents, "harness-skill")
  const harness = yield* write(bundle, "harness-skill")
  yield* write(bundle, "project-skill")
  const overwritten = yield* write(project, "project-skill")
  expect((yield* skill.get("hmos-design-to-arkts"))?.location).toBe(path.join(runtime, "hmos-design-to-arkts/SKILL.md"))
  expect(yield* skill.get("global-legacy-docs")).toBeUndefined()
  expect((yield* skill.get("harness-skill"))?.location).toBe(harness)
  expect(yield* skill.get("project-skill")).toMatchObject({ location: overwritten, scope: "project" })
})

scenario(
  "ignores same-name copies in global .claude/skills when enabled",
  function* ({ claude, bundle, skill }) {
    yield* write(claude, "hmos-design-to-arkts")
    yield* write(claude, "hmos-design-to-arkts/docs", "claude-legacy-docs")
    yield* write(claude, "harness-skill")
    const harness = yield* write(bundle, "harness-skill")
    const visible = yield* write(claude, "claude-visible")
    expect((yield* skill.get("hmos-design-to-arkts"))?.location).toBe(
      path.join(runtime, "hmos-design-to-arkts/SKILL.md"),
    )
    expect(yield* skill.get("claude-legacy-docs")).toBeUndefined()
    expect((yield* skill.get("harness-skill"))?.location).toBe(harness)
    expect((yield* skill.get("claude-visible"))?.location).toBe(visible)
  },
  { claudeSkills: true },
)

scenario(
  "keeps custom ~/ skills.paths copies overriding built-in names and aliases",
  function* ({ home, skill }) {
    const custom = path.join(home, "custom-skills")
    const builtin = yield* write(custom, "hmos-design-to-arkts")
    const alias = yield* write(custom, "hmos-design2arkts")
    const d2a = yield* write(custom, "hmos-d2a")
    expect(yield* skill.get("hmos-design-to-arkts")).toMatchObject({ location: builtin, scope: "global" })
    expect(yield* skill.get("hmos-design2arkts")).toMatchObject({ location: alias, scope: "global" })
    expect(yield* skill.get("hmos-d2a")).toMatchObject({ location: d2a, scope: "global" })
  },
  { paths: ["~/custom-skills"] },
)

scenario(
  "keeps skills.urls copies overriding built-in names",
  function* ({ skill }) {
    expect(yield* skill.get("hmos-design-to-arkts")).toMatchObject({
      location: path.join(Global.Path.cache, "skills", "hmos-design-to-arkts", "SKILL.md"),
      scope: "global",
    })
  },
  { urlSkill: "hmos-design-to-arkts" },
)
