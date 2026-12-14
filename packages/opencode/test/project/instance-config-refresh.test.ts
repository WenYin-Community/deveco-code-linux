import { afterEach, expect } from "bun:test"
import path from "node:path"
import { pathToFileURL } from "node:url"
import { CrossSpawnSpawner } from "@opencode-ai/core/cross-spawn-spawner"
import { Global } from "@opencode-ai/core/global"
import { Effect, Layer } from "effect"
import { InstanceLayer } from "../../src/project/instance-layer"
import { InstanceStore } from "../../src/project/instance-store"
import { Config } from "../../src/config/config"
import { refreshConfigInstance } from "../../src/effect/instance-registry"
import { disposeAllInstances, tmpdirScoped } from "../fixture/fixture"
import { markPluginDependenciesReady } from "../fixture/plugin"
import { testEffect } from "../lib/effect"

// Config.defaultLayer is the same layer reference InstanceBootstrap's graph
// provides, so the memoized build shares one Config service between the
// bootstrap (plugin init) and these assertions.
const it = testEffect(Layer.mergeAll(InstanceLayer.layer, Config.defaultLayer, CrossSpawnSpawner.defaultLayer))

afterEach(async () => {
  await disposeAllInstances()
})

// A real instance boot with a file plugin whose config hook injects an
// agent, mirroring the production load path (config → plugin.init → config
// hook mutates the cached Config object).
const pluginAgentFixture = Effect.gen(function* () {
  const directory = yield* tmpdirScoped({ git: true })
  yield* Effect.promise(() => markPluginDependenciesReady(Global.Path.config))
  const pluginFile = path.join(directory, "plugin.ts")
  yield* Effect.promise(() =>
    Bun.write(
      pluginFile,
      [
        "export default async () => ({",
        "  config: async (cfg) => {",
        "    cfg.agent = cfg.agent ?? {}",
        '    cfg.agent["plugin_added"] = {',
        '      description: "Added by a plugin via the config hook",',
        '      mode: "subagent",',
        "    }",
        "  },",
        "})",
        "",
      ].join("\n"),
    ),
  )
  yield* Effect.promise(() =>
    Bun.write(
      path.join(directory, "deveco.json"),
      JSON.stringify({
        $schema: "https://opencode.ai/config.json",
        plugin: [pathToFileURL(pluginFile).href],
      }),
    ),
  )
  return { directory }
})

// The light refresh keeps the plugin runtime (runtime-category state) but
// rebuilds the Config (config-category state). What the plugin's config
// hook changed must be re-applied as a captured change-set on the rebuild —
// otherwise the plugin-injected agent silently disappears and every session
// using it breaks after a provider/model/skill config change.
it.live("a light config refresh keeps plugin config hook state", () =>
  Effect.gen(function* () {
    const { directory } = yield* pluginAgentFixture
    const store = yield* InstanceStore.Service

    yield* store.provide({ directory }, Effect.void)

    const before = yield* store.provide({ directory }, Config.use.get())
    expect(before.agent?.["plugin_added"]).toMatchObject({
      description: "Added by a plugin via the config hook",
    })

    yield* Effect.promise(() => refreshConfigInstance(directory))

    const after = yield* store.provide({ directory }, Config.use.get())
    expect(after.agent?.["plugin_added"]).toMatchObject({
      description: "Added by a plugin via the config hook",
    })
  }),
  60_000,
)

// A plugin whose config hook is a method shorthand reading `this`: the
// init-time call invokes it as an object method, so the value it derives
// from `this` is captured correctly and must survive the rebuild replay
// (a detached or re-invoked hook would lose the receiver and the derived
// value would silently vanish on every rebuild).
const thisBoundFixture = Effect.gen(function* () {
  const directory = yield* tmpdirScoped({ git: true })
  yield* Effect.promise(() => markPluginDependenciesReady(Global.Path.config))
  const pluginFile = path.join(directory, "plugin.ts")
  yield* Effect.promise(() =>
    Bun.write(
      pluginFile,
      [
        "export default async () => ({",
        '  marker: "hook-receiver",',
        "  config(cfg) {",
        "    cfg.agent = cfg.agent ?? {}",
        '    cfg.agent["this_bound"] = {',
        "      description: this.marker,",
        '      mode: "subagent",',
        "    }",
        "  },",
        "})",
        "",
      ].join("\n"),
    ),
  )
  yield* Effect.promise(() =>
    Bun.write(
      path.join(directory, "deveco.json"),
      JSON.stringify({
        $schema: "https://opencode.ai/config.json",
        plugin: [pathToFileURL(pluginFile).href],
      }),
    ),
  )
  return { directory }
})

it.live("a replayed config hook keeps its object-method receiver", () =>
  Effect.gen(function* () {
    const { directory } = yield* thisBoundFixture
    const store = yield* InstanceStore.Service

    yield* store.provide({ directory }, Effect.void)

    const before = yield* store.provide({ directory }, Config.use.get())
    expect(before.agent?.["this_bound"]).toMatchObject({ description: "hook-receiver" })

    yield* Effect.promise(() => refreshConfigInstance(directory))

    const after = yield* store.provide({ directory }, Config.use.get())
    expect(after.agent?.["this_bound"]).toMatchObject({ description: "hook-receiver" })
  }),
  60_000,
)

// A plugin whose config hook appends a side-effect record per invocation.
// The refresh must re-apply the captured change-set WITHOUT re-running the
// hook: the injection survives while the record count stays at one. This
// pins the core design guarantee — a re-execution implementation would
// re-fire the hook (and its telemetry/lock side effects) on every rebuild.
const hookCountFixture = Effect.gen(function* () {
  const directory = yield* tmpdirScoped({ git: true })
  yield* Effect.promise(() => markPluginDependenciesReady(Global.Path.config))
  const counter = path.join(directory, "hook-runs.txt")
  const pluginFile = path.join(directory, "plugin.ts")
  yield* Effect.promise(() =>
    Bun.write(
      pluginFile,
      [
        `const COUNTER = ${JSON.stringify(counter)}`,
        "export default async () => ({",
        "  config: async (cfg) => {",
        '    const runs = await Bun.file(COUNTER).text().catch(() => "")',
        '    await Bun.write(COUNTER, runs + "x")',
        "    cfg.agent = cfg.agent ?? {}",
        '    cfg.agent["counted"] = {',
        '      description: "injected by the config hook",',
        '      mode: "subagent",',
        "    }",
        "  },",
        "})",
        "",
      ].join("\n"),
    ),
  )
  yield* Effect.promise(() =>
    Bun.write(
      path.join(directory, "deveco.json"),
      JSON.stringify({
        $schema: "https://opencode.ai/config.json",
        plugin: [pathToFileURL(pluginFile).href],
      }),
    ),
  )
  return { directory, counter }
})

it.live("a light refresh re-applies the change-set without re-running the hooks", () =>
  Effect.gen(function* () {
    const { directory, counter } = yield* hookCountFixture
    const store = yield* InstanceStore.Service

    yield* store.provide({ directory }, Effect.void)

    const before = yield* store.provide({ directory }, Config.use.get())
    expect(before.agent?.["counted"]).toMatchObject({ description: "injected by the config hook" })
    expect((yield* Effect.promise(() => Bun.file(counter).text())).length).toBe(1)

    yield* Effect.promise(() => refreshConfigInstance(directory))

    const after = yield* store.provide({ directory }, Config.use.get())
    expect(after.agent?.["counted"]).toMatchObject({ description: "injected by the config hook" })
    expect((yield* Effect.promise(() => Bun.file(counter).text())).length).toBe(1)
  }),
  60_000,
)

// A hook appending to an array leaf. The user then edits the same array in
// the config file; the rebuild must keep BOTH — the capture stores the
// appended tail, not the boot-time whole array, so a whole-value replay
// would have restored the stale array and clobbered the user's edit.
it.live("a hook appending to a config array keeps the user's later edits", () =>
  Effect.gen(function* () {
    const directory = yield* tmpdirScoped({ git: true, config: { instructions: ["base note"] } })
    yield* Effect.promise(() => markPluginDependenciesReady(Global.Path.config))
    const pluginFile = path.join(directory, "plugin.ts")
    yield* Effect.promise(() =>
      Bun.write(
        pluginFile,
        [
          "export default async () => ({",
          "  config: async (cfg) => {",
          '    cfg.instructions = [...(cfg.instructions ?? []), "plugin note"]',
          "  },",
          "})",
          "",
        ].join("\n"),
      ),
    )
    yield* Effect.promise(() =>
      Bun.write(
        path.join(directory, "deveco.json"),
        JSON.stringify({
          $schema: "https://opencode.ai/config.json",
          instructions: ["base note"],
          plugin: [pathToFileURL(pluginFile).href],
        }),
      ),
    )
    const store = yield* InstanceStore.Service

    yield* store.provide({ directory }, Effect.void)
    const before = yield* store.provide({ directory }, Config.use.get())
    expect(before.instructions).toContain("plugin note")

    yield* Effect.promise(() =>
      Bun.write(
        path.join(directory, "deveco.json"),
        JSON.stringify({
          $schema: "https://opencode.ai/config.json",
          instructions: ["user note"],
          plugin: [pathToFileURL(pluginFile).href],
        }),
      ),
    )
    yield* Effect.promise(() => refreshConfigInstance(directory))

    const after = yield* store.provide({ directory }, Config.use.get())
    expect(after.instructions).toContain("user note")
    expect(after.instructions).toContain("plugin note")
    expect(after.instructions?.filter((item) => item === "plugin note").length).toBe(1)
  }),
  60_000,
)

// A hook that trims a key at boot. The user later removes the key's whole
// subtree from the config file; the rebuild must keep it absent instead of
// resurrecting an empty parent object just to perform the recorded delete.
it.live("a hook-trimmed key stays absent when the rebuild dropped its subtree", () =>
  Effect.gen(function* () {
    const directory = yield* tmpdirScoped({ git: true, config: { compaction: { auto: true } } })
    yield* Effect.promise(() => markPluginDependenciesReady(Global.Path.config))
    const pluginFile = path.join(directory, "plugin.ts")
    yield* Effect.promise(() =>
      Bun.write(
        pluginFile,
        [
          "export default async () => ({",
          "  config: async (cfg) => {",
          "    delete cfg.compaction?.auto",
          "  },",
          "})",
          "",
        ].join("\n"),
      ),
    )
    yield* Effect.promise(() =>
      Bun.write(
        path.join(directory, "deveco.json"),
        JSON.stringify({
          $schema: "https://opencode.ai/config.json",
          compaction: { auto: true },
          plugin: [pathToFileURL(pluginFile).href],
        }),
      ),
    )
    const store = yield* InstanceStore.Service

    yield* store.provide({ directory }, Effect.void)
    const before = yield* store.provide({ directory }, Config.use.get())
    expect(before.compaction?.auto).toBeUndefined()

    yield* Effect.promise(() =>
      Bun.write(
        path.join(directory, "deveco.json"),
        JSON.stringify({
          $schema: "https://opencode.ai/config.json",
          plugin: [pathToFileURL(pluginFile).href],
        }),
      ),
    )
    yield* Effect.promise(() => refreshConfigInstance(directory))

    const after = yield* store.provide({ directory }, Config.use.get())
    expect(after.compaction).toBeUndefined()
  }),
  60_000,
)
