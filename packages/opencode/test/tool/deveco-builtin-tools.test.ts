import { afterEach, describe, expect } from "bun:test"
import { Effect } from "effect"
import { LayerNode } from "@opencode-ai/core/effect/layer-node"
import { ModelV2 } from "@opencode-ai/core/model"
import { ProviderV2 } from "@opencode-ai/core/provider"
import { Agent } from "@/agent/agent"
import { ToolRegistry } from "@/tool/registry"
import { Config } from "@/config/config"
import { RuntimeFlags } from "@/effect/runtime-flags"
import { InstanceState } from "@/effect/instance-state"
import path from "path"
import { disposeAllInstances } from "../fixture/fixture"
import { TestConfig } from "../fixture/config"
import { testEffect } from "../lib/effect"

const REMOVED_DEVECO_TOOL_NAMES = ["hdc_log", "build_project", "start_app", "arkts_check"] as const

const configLayer = TestConfig.layer({
  directories: () => InstanceState.directory.pipe(Effect.map((dir) => [path.join(dir, ".deveco")])),
})

const root = LayerNode.group([ToolRegistry.node, Agent.node])
const replacements = [
  LayerNode.replace(Config.node, configLayer),
  LayerNode.replace(RuntimeFlags.node, RuntimeFlags.layer()),
]

const it = testEffect(LayerNode.buildLayer(root, { replacements }))

afterEach(async () => {
  await disposeAllInstances()
})

describe("deveco builtin tools", () => {
  it.instance(
    "loads DevEco HarmonyOS registry built-ins on startup",
    () =>
      Effect.gen(function* () {
        const registry = yield* ToolRegistry.Service
        const ids = yield* registry.ids()

        expect(ids).toContain("switch_cwd")
        for (const name of REMOVED_DEVECO_TOOL_NAMES) expect(ids).not.toContain(name)
        expect(ids).toContain("skill")
        expect(ids).toContain("list_chat_sessions")
        expect(ids).toContain("read_chat_session")
        // identify_fault_log moved into the hmos-dfx-analyzer skill scripts; it must
        // no longer be registered as a builtin tool.
        expect(ids).not.toContain("identify_fault_log")
        expect(ids).toContain("update_goal")
      }),
    30_000,
  )

  it.instance(
    "does not load arkts_knowledge_search or check_ets_files",
    () =>
      Effect.gen(function* () {
        const registry = yield* ToolRegistry.Service
        const ids = yield* registry.ids()
        expect(ids).not.toContain("arkts_knowledge_search")
        expect(ids).not.toContain("check_ets_files")
      }),
    30_000,
  )

  it.instance(
    "exposes arkts_static_check to the ask agent only",
    () =>
      Effect.gen(function* () {
        const registry = yield* ToolRegistry.Service
        const ask = yield* Agent.Service.use((svc) => svc.get("ask"))
        const build = yield* Agent.Service.use((svc) => svc.get("build"))
        if (!ask || !build) throw new Error("expected native ask and build agents")

        const ref = { providerID: ProviderV2.ID.opencode, modelID: ModelV2.ID.make("test") }
        const askTools = yield* registry.tools({ ...ref, agent: ask })
        const buildTools = yield* registry.tools({ ...ref, agent: build })

        expect(askTools.some((tool) => tool.id === "arkts_static_check")).toBe(true)
        expect(buildTools.some((tool) => tool.id === "arkts_static_check")).toBe(false)
      }),
    30_000,
  )
})
