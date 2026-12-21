import { describe, expect } from "bun:test"
import path from "node:path"
import { Effect, Layer } from "effect"
import { Command } from "../../src/command"
import { Skill } from "../../src/skill"
import { LayerNode } from "@opencode-ai/core/effect/layer-node"
import { CrossSpawnSpawner } from "@opencode-ai/core/cross-spawn-spawner"
import { provideTmpdirInstance, testInstanceStoreLayer } from "../fixture/fixture"
import { testEffect } from "../lib/effect"

// Command.defaultLayer only exposes Command.Service, so build the node group to
// provide Skill.Service as well; the shared node cache keeps one Skill instance.
const it = testEffect(
  Layer.mergeAll(
    LayerNode.buildLayer(LayerNode.group([Command.node, Skill.node])),
    CrossSpawnSpawner.defaultLayer,
    testInstanceStoreLayer,
  ),
)

describe("reload-skills", () => {
  it.live("is registered as a default command", () =>
    provideTmpdirInstance(() =>
      Effect.gen(function* () {
        const commands = yield* Command.Service
        const cmd = yield* commands.get(Command.Default.RELOAD_SKILLS)
        expect(cmd?.name).toBe("reload-skills")
        expect(cmd?.source).toBe("command")
      }),
    ))

  it.live("lists a skill added on disk after skill+command refresh", () =>
    provideTmpdirInstance((dir) =>
      Effect.gen(function* () {
        const commands = yield* Command.Service
        const skill = yield* Skill.Service
        const before = yield* commands.list()
        expect(before.find((item) => item.name === "fresh-skill")).toBeUndefined()

        yield* Effect.promise(() =>
          Bun.write(
            path.join(dir, ".deveco", "skill", "fresh-skill", "SKILL.md"),
            `---
name: fresh-skill
description: Added after initial load.
---

Instructions.
`,
          ),
        )

        // 失效顺序即生产链路顺序：先 Skill 后 Command
        yield* skill.refresh()
        yield* commands.refresh()

        const entry = (yield* commands.list()).find((item) => item.name === "fresh-skill")
        expect(entry?.source).toBe("skill")
        expect((yield* commands.get("fresh-skill"))?.name).toBe("fresh-skill")
      }),
    ))
})
