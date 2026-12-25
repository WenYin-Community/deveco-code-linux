import { expect, test } from "bun:test"
import { CrossSpawnSpawner } from "@opencode-ai/core/cross-spawn-spawner"
import { Global } from "@opencode-ai/core/global"
import { Effect, Layer } from "effect"
import { Config } from "../../src/config/config"
import { ConfigTransforms } from "../../src/config/transforms"
import { refreshConfigInstance } from "../../src/effect/instance-registry"
import { InstanceLayer } from "../../src/project/instance-layer"
import { InstanceStore } from "../../src/project/instance-store"
import { Skill } from "../../src/skill"
import { tmpdirScoped } from "../fixture/fixture"
import { markPluginDependenciesReady } from "../fixture/plugin"
import { testEffect } from "../lib/effect"

const it = testEffect(
  Layer.mergeAll(InstanceLayer.layer, Config.defaultLayer, Skill.defaultLayer, CrossSpawnSpawner.defaultLayer),
)

it.live(
  "light refresh preserves the Harness skill root and bundled skills",
  () =>
    Effect.gen(function* () {
      const directory = yield* tmpdirScoped({ git: true })
      yield* Effect.promise(() => markPluginDependenciesReady(Global.Path.config))
      const store = yield* InstanceStore.Service
      const skill = yield* Skill.Service
      const key = Symbol.for("deveco.harness.skillRoot")
      const inspect = Effect.gen(function* () {
        const cfg = yield* Config.use.get()
        return {
          marker: cfg.skills && Object.getOwnPropertyDescriptor(cfg.skills, key),
          paths: cfg.skills?.paths,
          bundled: (yield* skill.statuses()).filter((entry) => entry.bundled).map((entry) => entry.name),
        }
      })
      const before = yield* store.provide({ directory }, inspect)
      expect(before.marker).toMatchObject({ enumerable: false, writable: false, configurable: false })
      expect(before.paths).toContain(before.marker?.value)
      expect(before.bundled).toContain("deveco-cli")

      for (let i = 0; i < 2; i++) {
        yield* Effect.promise(() => refreshConfigInstance(directory))
        expect(yield* store.provide({ directory }, inspect)).toEqual(before)
      }
    }),
  60_000,
)

test("symbol changes preserve descriptors and leave ordinary hidden properties alone", () => {
  const key = Symbol("source")
  const removed = Symbol("source")
  const cfg = { skills: { paths: ["old"], [key]: "same", [removed]: true } }
  const before = ConfigTransforms.snapshot(cfg)
  expect(ConfigTransforms.captureChanges(before, cfg)).toEqual([])

  Object.defineProperty(cfg.skills, key, { enumerable: false, writable: false })
  Reflect.deleteProperty(cfg.skills, removed)
  Object.defineProperty(cfg.skills, "hidden", { value: true })
  cfg.skills.paths.push("bundle")

  const target = { skills: { paths: ["edited"], [key]: "same", [removed]: true } }
  ConfigTransforms.applyChanges(target, ConfigTransforms.captureChanges(before, cfg))
  expect(target.skills.paths).toEqual(["edited", "bundle"])
  expect(Object.getOwnPropertyDescriptor(target.skills, key)).toEqual(Object.getOwnPropertyDescriptor(cfg.skills, key))
  expect(Object.hasOwn(target.skills, removed)).toBe(false)
  expect(Object.hasOwn(target.skills, "hidden")).toBe(false)
})

test("symbol values are copied at capture and replay without invoking symbol getters", () => {
  const data = Symbol("data")
  const accessor = Symbol("accessor")
  const cfg = { skills: { paths: [], [data]: { version: 1 } } }
  const get = () => {
    throw new Error("unexpected getter call")
  }
  const before = ConfigTransforms.snapshot(cfg)
  Object.defineProperty(cfg.skills, accessor, { get })
  cfg.skills[data].version = 2
  const changes = ConfigTransforms.captureChanges(before, cfg)
  cfg.skills[data].version = 3

  const first = { skills: { paths: [], [data]: { version: 1 } } }
  ConfigTransforms.applyChanges(first, changes)
  expect(Object.getOwnPropertyDescriptor(first.skills, accessor)?.get).toBe(get)
  expect(first.skills[data].version).toBe(2)
  first.skills[data].version = 4
  const second = { skills: { paths: [], [data]: { version: 1 } } }
  ConfigTransforms.applyChanges(second, changes)
  expect(second.skills[data].version).toBe(2)
})
