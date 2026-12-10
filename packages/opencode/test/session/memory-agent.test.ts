import { expect } from "bun:test"
import path from "node:path"
import { ModelV2 } from "@opencode-ai/core/model"
import { ProviderV2 } from "@opencode-ai/core/provider"
import { Effect } from "effect"
import { Session } from "../../src/session/session"
import { SessionCompaction } from "../../src/session/compaction"
import { SessionPrompt } from "../../src/session/prompt"
import { it, providerCfg, useServerConfig } from "../fixture/session-prompt"
import { reply } from "../lib/llm-server"

const model = {
  providerID: ProviderV2.ID.make("deveco-test"),
  modelID: ModelV2.ID.make("test-model"),
}

function devecoCfg(url: string) {
  const base = providerCfg(url)
  return {
    ...base,
    model: "deveco-test/test-model",
    provider: {
      "deveco-test": {
        ...base.provider.test,
        id: "deveco-test",
        name: "DevEco Test",
      },
    },
  }
}

function expectAgent(hit: { headers: Record<string, string> } | undefined, agent: string) {
  expect(hit?.headers["x-deveco-agent"]).toBe(agent)
}

function isTitleHit(hit: { body: Record<string, unknown> }) {
  return JSON.stringify(hit.body).includes("Generate a title for this conversation")
}

it.instance(
  "memory child keeps its agent on tool continuations",
  () =>
    Effect.gen(function* () {
      const { dir, llm } = yield* useServerConfig((url) => ({
        ...devecoCfg(url),
        agent: { memory: { name: "build" } },
      }))
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const parent = yield* sessions.create({ title: "Pinned parent" })
      const child = yield* sessions.create({
        title: "Pinned memory child",
        parentID: parent.id,
        permission: [{ permission: "*", pattern: "*", action: "allow" }],
      })
      yield* Effect.promise(() => Bun.write(path.join(dir, "note.txt"), "memory tool continuation"))
      yield* llm.tool("read", { filePath: path.join(dir, "note.txt") })
      yield* llm.text("done")

      yield* prompt.prompt({
        sessionID: child.id,
        agent: "memory",
        model,
        parts: [{ type: "text", text: "Inspect the note" }],
      })

      const hits = yield* llm.hits
      expect(hits).toHaveLength(2)
      for (const hit of hits) {
        expectAgent(hit, "memory")
        expect(hit.headers["x-deveco-session"]).toBe(child.id)
        expect(hit.headers["x-deveco-parent-session"]).toBe(parent.id)
      }
      const messages = yield* sessions.messages({ sessionID: child.id })
      expect(messages.length).toBeGreaterThan(0)
      expect(messages.every((message) => message.info.agent === "memory")).toBe(true)
    }),
  10_000,
)

it.instance(
  "memory child keeps its agent through turn recovery",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig(devecoCfg)
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const child = yield* sessions.create({ title: "Pinned memory recovery" })
      yield* llm.push(reply().reason("partial").length(), reply().text("recovered").stop())

      yield* prompt.prompt({
        sessionID: child.id,
        agent: "memory",
        model,
        parts: [{ type: "text", text: "Recover this turn" }],
      })

      const hits = yield* llm.hits
      expect(hits).toHaveLength(2)
      expect(hits.every((hit) => hit.headers["x-deveco-agent"] === "memory")).toBe(true)
      expect(JSON.stringify(hits[1]?.body)).toContain("previous response reached the output token limit")
    }),
  10_000,
)

it.instance(
  "memory child keeps its agent through session retry",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig(devecoCfg)
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const child = yield* sessions.create({ title: "Pinned memory retry" })
      yield* llm.error(429, { error: { message: "Rate limited" } })
      yield* llm.text("after retry")

      yield* prompt.prompt({
        sessionID: child.id,
        agent: "memory",
        model,
        parts: [{ type: "text", text: "Retry this turn" }],
      })

      const hits = yield* llm.hits
      expect(hits).toHaveLength(2)
      expect(hits.every((hit) => hit.headers["x-deveco-agent"] === "memory")).toBe(true)
      expect(hits[0]?.headers["x-deveco-task"]).toBe(hits[1]?.headers["x-deveco-task"])
    }),
  10_000,
)

for (const agent of ["build", "general"] as const) {
  it.instance(
    "non-memory agent keeps its original header: " + agent,
    () =>
      Effect.gen(function* () {
        const { llm } = yield* useServerConfig(devecoCfg)
        const prompt = yield* SessionPrompt.Service
        const sessions = yield* Session.Service
        const parent = agent === "general" ? yield* sessions.create({ title: "Pinned parent" }) : undefined
        const session = yield* sessions.create({ title: "Pinned " + agent, parentID: parent?.id })
        yield* llm.text("done")

        yield* prompt.prompt({
          sessionID: session.id,
          agent,
          model,
          parts: [{ type: "text", text: "Ordinary request" }],
        })

        const hits = yield* llm.hits
        expect(hits).toHaveLength(1)
        expectAgent(hits[0], agent)
        if (parent) expect(hits[0]?.headers["x-deveco-parent-session"]).toBe(parent.id)
      }),
    10_000,
  )
}

it.instance(
  "title generation stays on title while the main request stays on build",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig(devecoCfg)
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const session = yield* sessions.create({})
      yield* llm.textMatch((hit) => !isTitleHit(hit), "main response")
      yield* llm.textMatch(isTitleHit, "Generated title")

      yield* prompt.prompt({
        sessionID: session.id,
        agent: "build",
        model,
        parts: [{ type: "text", text: "Generate a title for this ordinary chat" }],
      })
      yield* llm.wait(2)

      const hits = yield* llm.hits
      expectAgent(
        hits.find((hit) => isTitleHit(hit)),
        "title",
      )
      expectAgent(
        hits.find((hit) => !isTitleHit(hit)),
        "build",
      )
    }),
  10_000,
)

it.instance(
  "auto compaction stays on compaction and then resumes memory",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig(devecoCfg)
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const compaction = yield* SessionCompaction.Service
      const child = yield* sessions.create({ title: "Pinned memory compaction" })
      yield* llm.text("initial")
      yield* prompt.prompt({
        sessionID: child.id,
        agent: "memory",
        model,
        parts: [{ type: "text", text: "Start memory work" }],
      })
      yield* compaction.create({ sessionID: child.id, agent: "memory", model, auto: true })
      yield* llm.push(reply().text("summary").stop(), reply().text("after compaction").stop())

      yield* prompt.loop({ sessionID: child.id })

      const hits = yield* llm.hits
      expect(hits).toHaveLength(3)
      expectAgent(hits[0], "memory")
      expectAgent(hits[1], "compaction")
      expectAgent(hits[2], "memory")
      const messages = yield* sessions.messages({ sessionID: child.id })
      expect(messages.some((message) => message.info.role === "assistant" && message.info.agent === "compaction")).toBe(
        true,
      )
    }),
  10_000,
)
