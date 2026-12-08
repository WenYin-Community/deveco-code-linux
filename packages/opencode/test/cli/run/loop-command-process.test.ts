import { describe, expect } from "bun:test"
import { Effect } from "effect"
import { cliIt } from "../../lib/cli-process"
import { testProviderConfig } from "../../lib/test-provider"

// These tests exercise loop commands, not skill discovery. Keep the startup
// optimization local so other CLI fixtures still use their normal defaults.
const env = { DEVECO_DISABLE_DEFAULT_SKILLS: "1", DEVECO_DISABLE_EXTERNAL_SKILLS: "1" }

const loopEnv = (llmUrl: string) => ({
  ...env,
  DEVECO_CONFIG_CONTENT: JSON.stringify({
    ...testProviderConfig(llmUrl),
    command: {
      task_demo: { template: "Task: $ARGUMENTS", agent: "build", loop: true },
      plain_demo: { template: "Plain: $ARGUMENTS", agent: "build" },
    },
  }),
})

// The CLI never looks at a command's name: any command that declares `loop` runs
// a goal loop and reports how the goal ended through the exit code.
describe("deveco run --command <loop command>", () => {
  cliIt.live(
    "keeps running a loop command until update_goal completes it",
    ({ llm, opencode }) =>
      Effect.gen(function* () {
        yield* llm.text("first step done")
        yield* llm.tool("update_goal", { status: "complete", reason: "implementation verified" })
        yield* llm.text("all steps done")
        const result = yield* opencode.run("implement snake", {
          env: loopEnv(llm.url),
          command: "task_demo",
          timeoutMs: 60_000,
        })
        opencode.expectExit(result, 0)
        expect(result.stdout).toContain("all steps done")

        // Title generation shares the provider but offers no tools.
        const inputs = (yield* llm.inputs)
          .filter((input) => Array.isArray(input.tools) && input.tools.length > 0)
          .map((input) => JSON.stringify(input))
        expect(inputs).toHaveLength(3)
        expect(inputs[0]).toContain("implement snake")
        expect(inputs[0]).toContain("DevEco goal mode is active.")
        // A natural stop does not end the loop: the kernel asks the agent to continue.
        expect(inputs[1]).toContain("Continue working toward the active goal")
      }),
    120_000,
  )

  cliIt.live(
    "exits non-zero when the loop ends paused, and zero for a command without a loop",
    ({ llm, opencode }) =>
      Effect.gen(function* () {
        yield* llm.tool("update_goal", { status: "paused", reason: "model cannot continue" })
        yield* llm.text("stopping")
        const paused = yield* opencode.run("implement snake", {
          env: loopEnv(llm.url),
          command: "task_demo",
          timeoutMs: 60_000,
        })
        opencode.expectExit(paused, 1)
        expect(paused.stdout).toContain("stopping")

        yield* llm.text("plain reply")
        const plain = yield* opencode.run("hello", {
          env: loopEnv(llm.url),
          command: "plain_demo",
          timeoutMs: 60_000,
        })
        opencode.expectExit(plain, 0)
      }),
    180_000,
  )

  // Callers that script `run "/goal ..."` like an interactive prompt get the command,
  // not a message that merely starts with a slash.
  cliIt.live(
    "runs a known command written as a leading slash in the message",
    ({ llm, opencode }) =>
      Effect.gen(function* () {
        yield* llm.tool("update_goal", { status: "paused", reason: "model cannot continue" })
        yield* llm.text("stopping")
        const paused = yield* opencode.run("/task_demo implement snake", {
          env: loopEnv(llm.url),
          agent: "build",
          timeoutMs: 60_000,
        })
        // The goal loop ran: its paused outcome is the exit code.
        opencode.expectExit(paused, 1)
        const loopTurn = JSON.stringify((yield* llm.inputs).find((input) => Array.isArray(input.tools) && input.tools.length > 0))
        expect(loopTurn).toContain("DevEco goal mode is active.")
        expect(loopTurn).toContain("Task: implement snake")
        expect(loopTurn).not.toContain("/task_demo")
      }),
    120_000,
  )

  cliIt.live(
    "sends a message whose leading slash names no command as a prompt",
    ({ llm, opencode }) =>
      Effect.gen(function* () {
        yield* llm.text("plain reply")
        const result = yield* opencode.run("/usr/bin is on my PATH", {
          env: loopEnv(llm.url),
          timeoutMs: 60_000,
        })
        opencode.expectExit(result, 0)
        const turn = JSON.stringify((yield* llm.inputs).find((input) => Array.isArray(input.tools) && input.tools.length > 0))
        expect(turn).toContain("/usr/bin is on my PATH")
        expect(turn).not.toContain("DevEco goal mode is active.")
      }),
    120_000,
  )

  cliIt.live(
    "runs the /goal that the built-in harness plugin registers, with its SDD workflow",
    ({ llm, opencode }) =>
      Effect.gen(function* () {
        yield* llm.text("first step done")
        yield* llm.tool("update_goal", { status: "complete", reason: "implementation verified" })
        yield* llm.text("all steps done")
        // No command in the config: with plugins enabled, /goal comes from the harness.
        const result = yield* opencode.run("implement snake", {
          env: { ...env, DEVECO_PURE: "0" },
          command: "goal",
          timeoutMs: 60_000,
        })
        opencode.expectExit(result, 0)

        // Title generation shares the provider but offers no tools.
        const turns = (yield* llm.inputs)
          .filter((input) => Array.isArray(input.tools) && input.tools.length > 0)
          .map((input) => JSON.stringify(input))
        expect(turns).toHaveLength(3)
        for (const input of turns.slice(0, 2)) {
          expect(input).toContain("DevEco goal mode is active.")
          expect(input.split("<sdd_workflow>")).toHaveLength(2)
          expect(input).toContain("commands/spec-specify.md")
          expect(input).not.toContain("{CONFIG_ROOT}")
        }
        // The goal is complete by the last turn: the workflow leaves with it.
        expect(turns[2]).not.toContain("<sdd_workflow>")
      }),
    120_000,
  )
})
