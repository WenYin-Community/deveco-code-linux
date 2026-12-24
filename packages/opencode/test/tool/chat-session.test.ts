import { afterEach, describe, expect } from "bun:test"
import { SessionV1 } from "@opencode-ai/core/v1/session"
import { ModelV2 } from "@opencode-ai/core/model"
import { ProviderV2 } from "@opencode-ai/core/provider"
import { Effect, Layer } from "effect"
import { Agent } from "@/agent/agent"
import { Session } from "@/session/session"
import { MessageID, PartID, type SessionID } from "@/session/schema"
import { ListChatSessionsTool, ReadChatSessionTool } from "@/tool/chat-session"
import * as Tool from "@/tool/tool"
import { Truncate } from "@/tool/truncate"
import { disposeAllInstances } from "../fixture/fixture"
import { testEffect } from "../lib/effect"

const buildAgent = {
  name: "build",
  mode: "primary",
  permission: [],
  options: {},
} satisfies Agent.Info

const agentLayer = Layer.succeed(
  Agent.Service,
  Agent.Service.of({
    get: () => Effect.succeed(buildAgent),
    list: () => Effect.succeed([buildAgent]),
    defaultInfo: () => Effect.succeed(buildAgent),
    defaultAgent: () => Effect.succeed(buildAgent.name),
    refresh: () => Effect.void,
    generate: () => Effect.die(new Error("generate is not used by this test")),
  }),
)

const it = testEffect(Layer.mergeAll(Session.defaultLayer, agentLayer, Truncate.defaultLayer))

afterEach(async () => {
  await disposeAllInstances()
})

const ref = {
  providerID: ProviderV2.ID.make("test"),
  modelID: ModelV2.ID.make("test-model"),
}

function context(sessionID: SessionID): Tool.Context {
  return {
    sessionID,
    messageID: MessageID.ascending(),
    agent: "build",
    abort: new AbortController().signal,
    messages: [],
    metadata: () => Effect.void,
    ask: () => Effect.void,
  }
}

const addUser = Effect.fn("ChatSessionTest.addUser")(function* (sessionID: SessionID, text: string) {
  const sessions = yield* Session.Service
  const id = MessageID.ascending()
  yield* sessions.updateMessage({
    id,
    sessionID,
    role: "user",
    time: { created: Date.now() },
    agent: "build",
    model: ref,
  } as unknown as SessionV1.Info)
  yield* sessions.updatePart({
    id: PartID.ascending(),
    sessionID,
    messageID: id,
    type: "text",
    text,
  })
  return id
})

const addAssistant = Effect.fn("ChatSessionTest.addAssistant")(function* (
  sessionID: SessionID,
  parentID: MessageID,
  error?: unknown,
) {
  const sessions = yield* Session.Service
  const id = MessageID.ascending()
  yield* sessions.updateMessage({
    id,
    sessionID,
    role: "assistant",
    parentID,
    mode: "build",
    agent: "build",
    cost: 0,
    path: { cwd: "/tmp", root: "/tmp" },
    tokens: { input: 0, output: 0, reasoning: 0, cache: { read: 0, write: 0 } },
    modelID: ref.modelID,
    providerID: ref.providerID,
    time: { created: Date.now(), completed: Date.now() },
    ...(error ? { error } : {}),
  } as unknown as SessionV1.Info)
  return id
})

describe("chat session tools", () => {
  it.instance(
    "lists root sessions and hides child sessions by default",
    () =>
      Effect.gen(function* () {
        const sessions = yield* Session.Service
        const current = yield* sessions.create({ title: "Current" })
        const alpha = yield* sessions.create({ title: "Alpha" })
        const child = yield* sessions.create({ title: "Alpha child", parentID: alpha.id })
        const list = yield* Tool.init(yield* ListChatSessionsTool)

        const result = yield* list.execute({}, context(current.id))

        expect(result.output).toContain(current.id)
        expect(result.output).toContain(alpha.id)
        expect(result.output).not.toContain(child.id)
        expect(result.metadata.sessionIDs).toContain(alpha.id)
      }),
    30_000,
  )

  it.instance(
    "lists direct child sessions and searches titles",
    () =>
      Effect.gen(function* () {
        const sessions = yield* Session.Service
        const current = yield* sessions.create({ title: "Current" })
        const alpha = yield* sessions.create({ title: "Alpha" })
        const child = yield* sessions.create({ title: "Alpha child", parentID: alpha.id })
        const list = yield* Tool.init(yield* ListChatSessionsTool)

        const children = yield* list.execute({ parentID: alpha.id }, context(current.id))
        expect(children.output).toContain(child.id)
        expect(children.metadata.count).toBe(1)

        const searched = yield* list.execute({ search: "Alpha" }, context(current.id))
        expect(searched.output).toContain(alpha.id)
        expect(searched.output).not.toContain(current.id)
      }),
    30_000,
  )

  it.instance(
    "reads user and assistant text with compact tool activity",
    () =>
      Effect.gen(function* () {
        const sessions = yield* Session.Service
        const session = yield* sessions.create({ title: "Work log" })
        const userID = yield* addUser(session.id, "please analyze")
        const assistantID = yield* addAssistant(session.id, userID)

        yield* sessions.updatePart({
          id: PartID.ascending(),
          sessionID: session.id,
          messageID: assistantID,
          type: "text",
          text: "analysis complete",
        })
        yield* sessions.updatePart({
          id: PartID.ascending(),
          sessionID: session.id,
          messageID: assistantID,
          type: "tool",
          callID: "call-1",
          tool: "read",
          state: {
            status: "completed",
            input: {},
            output: "tool output",
            title: "Read file",
            metadata: {},
            time: { start: Date.now(), end: Date.now() },
          },
        })

        const read = yield* Tool.init(yield* ReadChatSessionTool)
        const result = yield* read.execute({ sessionID: session.id }, context(session.id))

        expect(result.output).toContain("please analyze")
        expect(result.output).toContain("analysis complete")
        expect(result.output).toContain("[tool] read (completed)")
        expect(result.metadata.messageCount).toBe(2)
        expect(result.metadata.title).toBe("Work log")
        expect(result.metadata.status).toBe("completed")
      }),
    30_000,
  )

  it.instance(
    "reports an interrupted status when the last assistant turn was aborted",
    () =>
      Effect.gen(function* () {
        const sessions = yield* Session.Service
        const session = yield* sessions.create({ title: "Stopped" })
        const userID = yield* addUser(session.id, "do work")
        const assistantID = yield* addAssistant(session.id, userID, {
          name: "MessageAbortedError",
          data: { message: "Aborted" },
        })
        yield* sessions.updatePart({
          id: PartID.ascending(),
          sessionID: session.id,
          messageID: assistantID,
          type: "text",
          text: "partial result",
        })

        const read = yield* Tool.init(yield* ReadChatSessionTool)
        const result = yield* read.execute({ sessionID: session.id }, context(session.id))

        expect(result.metadata.status).toBe("interrupted")
        expect(result.output).toContain("partial result")
      }),
    30_000,
  )

  it.instance(
    "returns a clear result for an unknown session",
    () =>
      Effect.gen(function* () {
        const sessions = yield* Session.Service
        const current = yield* sessions.create({ title: "Current" })
        const read = yield* Tool.init(yield* ReadChatSessionTool)

        const result = yield* read.execute({ sessionID: "ses_missing" }, context(current.id))

        expect(result.output).toContain("No chat session found")
        expect(result.metadata.messageCount).toBe(0)
      }),
    30_000,
  )
})
