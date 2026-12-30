import { SessionV1 } from "@opencode-ai/core/v1/session"
import { Database } from "@opencode-ai/core/database/database"
import { eq } from "drizzle-orm"
import { EventV2Bridge } from "@/event-v2-bridge"
import { afterAll, describe, expect, it as bunIt, spyOn } from "bun:test"
import { Cause, Deferred, Duration, Effect, Exit, Fiber } from "effect"
import path from "path"
import { symlink } from "node:fs/promises"
import { fileURLToPath, pathToFileURL } from "url"
import { NamedError } from "@opencode-ai/core/util/error"
import { Command } from "../../src/command"
import { Config } from "@/config/config"
import { Permission } from "../../src/permission"
import { Session } from "@/session/session"
import { SessionMessageTable } from "@opencode-ai/core/session/sql"
import { MessageV2 } from "../../src/session/message-v2"
import { FSUtil } from "@opencode-ai/core/fs-util"
import { SessionPrompt } from "../../src/session/prompt"
import { SessionRunState } from "../../src/session/run-state"
import { refreshConfigInstance } from "@/effect/instance-registry"
import { MessageID, PartID, SessionID } from "../../src/session/schema"
import { SessionStatus } from "../../src/session/status"
import { SessionV2 } from "@opencode-ai/core/session"
import { SessionExecution } from "@opencode-ai/core/session/execution"
import { Shell } from "@opencode-ai/core/shell"
import { ToolRegistry } from "@/tool/registry"
import { TestInstance, tmpdirScoped } from "../fixture/fixture"
import { awaitWithTimeout, pollWithTimeout } from "../lib/effect"
import { reply } from "../lib/llm-server"
import { ProviderV2 } from "@opencode-ai/core/provider"
import { ModelV2 } from "@opencode-ai/core/model"
import { SessionGoal } from "@/session/goal"
import { SIDE_CHAT_SYSTEM_NOTE } from "@/session/side-chat"
const usageReport = await import("@/plugin/deveco/usage-report")
const reportSessionTitleCalls: Array<[string, string]> = []
const reportSessionTitleSpy = spyOn(usageReport, "reportSessionTitle").mockImplementation(async (sessionID, title) => {
  reportSessionTitleCalls.push([sessionID, title])
  return false
})
afterAll(() => reportSessionTitleSpy.mockRestore())
import {
  processorCreateStarted,
  it,
  noLLMServer,
  raceNoLLMServer,
  unix,
  unixNoLLMServer,
  cfg,
  providerCfg,
  writeText,
  writeConfig,
  useServerConfig,
  deferredAsPromise,
} from "../fixture/session-prompt"

const ref = {
  providerID: ProviderV2.ID.make("test"),
  modelID: ModelV2.ID.make("test-model"),
}

function withSh<A, E, R>(fx: () => Effect.Effect<A, E, R>) {
  return Effect.acquireUseRelease(
    Effect.sync(() => {
      const prev = process.env.SHELL
      process.env.SHELL = "/bin/sh"
      Shell.preferred.reset()
      return prev
    }),
    () => fx(),
    (prev) =>
      Effect.sync(() => {
        if (prev === undefined) delete process.env.SHELL
        else process.env.SHELL = prev
        Shell.preferred.reset()
      }),
  )
}

function toolPart(parts: SessionV1.Part[]) {
  return parts.find((part): part is SessionV1.ToolPart => part.type === "tool")
}

type CompletedToolPart = SessionV1.ToolPart & { state: SessionV1.ToolStateCompleted }
type ErrorToolPart = SessionV1.ToolPart & { state: SessionV1.ToolStateError }

function completedTool(parts: SessionV1.Part[]) {
  const part = toolPart(parts)
  expect(part?.state.status).toBe("completed")
  return part?.state.status === "completed" ? (part as CompletedToolPart) : undefined
}

function errorTool(parts: SessionV1.Part[]) {
  const part = toolPart(parts)
  expect(part?.state.status).toBe("error")
  return part?.state.status === "error" ? (part as ErrorToolPart) : undefined
}

// Wait for a session's runner to enter a busy state. SessionStatus is flipped
// inside Runner.startShell's serialized transition, so cancel can't no-op once
// we observe it.
const waitForBusy = (sessionID: SessionID, duration: Duration.Input = "2 seconds") =>
  pollWithTimeout(
    Effect.gen(function* () {
      const status = yield* SessionStatus.Service
      const s = yield* status.get(sessionID)
      return s.type === "busy" ? (true as const) : undefined
    }),
    `session ${sessionID} never became busy`,
    duration,
  )

const hasBash = Effect.sync(() => Bun.which("bash") !== null)

function defer<T>() {
  let resolve!: (value: T | PromiseLike<T>) => void
  const promise = new Promise<T>((done) => {
    resolve = done
  })
  return { promise, resolve }
}

const succeedVoid = (deferred: Deferred.Deferred<void>) => {
  Effect.runSync(Deferred.succeed(deferred, void 0).pipe(Effect.ignore))
}

const user = Effect.fn("test.user")(function* (sessionID: SessionID, text: string) {
  const session = yield* Session.Service
  const msg = yield* session.updateMessage({
    id: MessageID.ascending(),
    role: "user",
    sessionID,
    agent: "build",
    model: ref,
    time: { created: Date.now() },
  })
  yield* session.updatePart({
    id: PartID.ascending(),
    messageID: msg.id,
    sessionID,
    type: "text",
    text,
  })
  return msg
})

const seed = Effect.fn("test.seed")(function* (sessionID: SessionID, opts?: { finish?: string; text?: string }) {
  const session = yield* Session.Service
  const msg = yield* user(sessionID, opts?.text ?? "hello")
  const assistant: SessionV1.Assistant = {
    id: MessageID.ascending(),
    role: "assistant",
    parentID: msg.id,
    sessionID,
    mode: "build",
    agent: "build",
    cost: 0,
    path: { cwd: "/tmp", root: "/tmp" },
    tokens: { input: 0, output: 0, reasoning: 0, cache: { read: 0, write: 0 } },
    modelID: ref.modelID,
    providerID: ref.providerID,
    time: { created: Date.now() },
    ...(opts?.finish ? { finish: opts.finish } : {}),
  }
  yield* session.updateMessage(assistant)
  yield* session.updatePart({
    id: PartID.ascending(),
    messageID: assistant.id,
    sessionID,
    type: "text",
    text: "hi there",
  })
  return { user: msg, assistant }
})

const addSubtask = (sessionID: SessionID, messageID: MessageID, model = ref) =>
  Effect.gen(function* () {
    const session = yield* Session.Service
    yield* session.updatePart({
      id: PartID.ascending(),
      messageID,
      sessionID,
      type: "subtask",
      prompt: "look into the cache key path",
      description: "inspect bug",
      agent: "general",
      model,
    })
  })

const boot = Effect.fn("test.boot")(function* (input?: { title?: string }) {
  const config = yield* Config.Service
  const prompt = yield* SessionPrompt.Service
  const run = yield* SessionRunState.Service
  const sessions = yield* Session.Service
  yield* config.get()
  const chat = yield* sessions.create(input ?? { title: "Pinned" })
  return { prompt, run, sessions, chat }
})

// Loop semantics

noLLMServer.instance(
  "loop exits immediately when last assistant has stop finish",
  () =>
    Effect.gen(function* () {
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const chat = yield* sessions.create({ title: "Pinned" })
      yield* seed(chat.id, { finish: "stop" })

      const result = yield* prompt.loop({ sessionID: chat.id })
      expect(result.info.role).toBe("assistant")
      if (result.info.role === "assistant") expect(result.info.finish).toBe("stop")
    }),
  { config: cfg },
)

noLLMServer.instance(
  "loop exits for a completed parent turn with nonmonotonic message IDs",
  () =>
    Effect.gen(function* () {
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const chat = yield* sessions.create({ title: "Pinned" })
      const userID = MessageID.make("msg_z_user")
      const assistantID = MessageID.make("msg_a_assistant")
      yield* sessions.updateMessage({
        id: userID,
        role: "user",
        sessionID: chat.id,
        agent: "build",
        model: ref,
        time: { created: 100 },
      })
      yield* sessions.updateMessage({
        id: assistantID,
        role: "assistant",
        parentID: userID,
        sessionID: chat.id,
        mode: "build",
        agent: "build",
        cost: 0,
        path: { cwd: "/tmp", root: "/tmp" },
        tokens: { input: 0, output: 0, reasoning: 0, cache: { read: 0, write: 0 } },
        modelID: ref.modelID,
        providerID: ref.providerID,
        time: { created: 200, completed: 201 },
        finish: "stop",
      })

      const result = yield* prompt.loop({ sessionID: chat.id })

      expect(result.info.id).toBe(assistantID)
    }),
  { config: cfg },
)

it.instance("loop exits without an LLM request for interrupted orphan tool calls", () =>
  Effect.gen(function* () {
    const { llm } = yield* useServerConfig(providerCfg)
    const prompt = yield* SessionPrompt.Service
    const sessions = yield* Session.Service
    const chat = yield* sessions.create({ title: "Pinned" })
    const seeded = yield* seed(chat.id, { finish: "stop" })
    yield* sessions.updatePart({
      id: PartID.ascending(),
      messageID: seeded.assistant.id,
      sessionID: chat.id,
      type: "tool",
      callID: "interrupted-call",
      tool: "edit",
      state: {
        status: "error",
        input: {},
        error: "Tool execution aborted",
        metadata: { interrupted: true },
        time: { start: 1, end: 2 },
      },
    })

    const result = yield* prompt.loop({ sessionID: chat.id })
    expect(result.info.id).toBe(seeded.assistant.id)
    expect(yield* llm.hits).toHaveLength(0)
  }),
)

it.instance("loop calls LLM and returns assistant message", () =>
  Effect.gen(function* () {
    const { llm } = yield* useServerConfig(providerCfg)
    const prompt = yield* SessionPrompt.Service
    const sessions = yield* Session.Service
    const chat = yield* sessions.create({
      title: "Pinned",
      permission: [{ permission: "*", pattern: "*", action: "allow" }],
    })
    yield* prompt.prompt({
      sessionID: chat.id,
      agent: "build",
      noReply: true,
      parts: [{ type: "text", text: "hello" }],
    })
    yield* llm.text("world")

    const result = yield* prompt.loop({ sessionID: chat.id })
    expect(result.info.role).toBe("assistant")
    const parts = result.parts.filter((p) => p.type === "text")
    expect(parts.some((p) => p.type === "text" && p.text === "world")).toBe(true)
    expect(yield* llm.hits).toHaveLength(1)
  }),
)

it.instance("injects the side-chat policy once and keeps current user.system", () =>
  Effect.gen(function* () {
    const { llm } = yield* useServerConfig(providerCfg)
    const prompt = yield* SessionPrompt.Service
    const sessions = yield* Session.Service
    const chat = yield* sessions.create({
      title: "Side chat",
      metadata: { sideChat: { inheritedMessages: 0, parentThreadId: "ses_parent" } },
      permission: [{ permission: "*", pattern: "*", action: "allow" }],
    })
    yield* prompt.prompt({
      sessionID: chat.id,
      agent: "build",
      system: "current explicit system",
      noReply: true,
      parts: [{ type: "text", text: "hello" }],
    })
    yield* llm.text("world")
    yield* prompt.loop({ sessionID: chat.id })

    const serialized = JSON.stringify((yield* llm.hits)[0]!.body)
    const note = JSON.stringify(SIDE_CHAT_SYSTEM_NOTE).slice(1, -1)
    expect(serialized.split(note)).toHaveLength(2)
    expect(serialized).toContain("current explicit system")
  }),
)

it.instance("loop surfaces content-filter finishes as session errors", () =>
  Effect.gen(function* () {
    const { llm } = yield* useServerConfig(providerCfg)
    const events = yield* EventV2Bridge.Service
    const prompt = yield* SessionPrompt.Service
    const sessions = yield* Session.Service
    const chat = yield* sessions.create({ title: "Pinned" })
    const errors: NonNullable<SessionV1.Assistant["error"]>[] = []
    const expected = {
      name: "ContentFilterError",
      data: { message: "The response was blocked by the provider's content filter" },
    } satisfies NonNullable<SessionV1.Assistant["error"]>
    const off = yield* events.listen((event) => {
      if (event.type !== Session.Event.Error.type) return Effect.void
      const data = event.data as typeof Session.Event.Error.data.Type
      if (data.sessionID === chat.id && data.error) errors.push(data.error)
      return Effect.void
    })

    yield* prompt.prompt({
      sessionID: chat.id,
      agent: "build",
      noReply: true,
      parts: [{ type: "text", text: "hello" }],
    })
    yield* llm.push(reply().text("partial response").contentFilter())

    const result = yield* prompt.loop({ sessionID: chat.id })
    const stored = yield* MessageV2.get({ sessionID: chat.id, messageID: result.info.id })
    yield* off

    expect(yield* llm.hits).toHaveLength(1)
    expect(result.info.role).toBe("assistant")
    expect(stored.info.role).toBe("assistant")
    if (result.info.role === "assistant" && stored.info.role === "assistant") {
      expect(result.info.finish).toBe("content-filter")
      expect(result.info.error).toEqual(expected)
      expect(stored.info.error).toEqual(result.info.error)
      expect(errors).toContainEqual(expected)
    }
    expect(result.parts).toEqual(
      expect.arrayContaining([expect.objectContaining({ type: "text", text: "partial response" })]),
    )
  }),
)

it.instance("loop stops provider overflow instead of auto-compacting when disabled", () =>
  Effect.gen(function* () {
    const { llm } = yield* useServerConfig((url) => ({
      ...providerCfg(url),
      compaction: { auto: false },
    }))
    const prompt = yield* SessionPrompt.Service
    const sessions = yield* Session.Service
    const chat = yield* sessions.create({ title: "Pinned" })

    yield* llm.error(413, { error: { message: "request entity too large" } })
    yield* prompt.prompt({
      sessionID: chat.id,
      agent: "build",
      noReply: true,
      parts: [{ type: "text", text: "hello" }],
    })

    const result = yield* prompt.loop({ sessionID: chat.id })
    const messages = yield* sessions.messages({ sessionID: chat.id })

    expect(result.info.role).toBe("assistant")
    if (result.info.role === "assistant") {
      expect(result.info.error?.name).toBe("ContextOverflowError")
      expect(result.info.finish).toBe("error")
    }
    expect(messages.some((message) => message.parts.some((part) => part.type === "compaction"))).toBe(false)
  }),
)

noLLMServer.instance.skip(
  "prompt emits v2 prompted and synthetic events (v2 projector disabled)",
  () =>
    Effect.gen(function* () {
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const chat = yield* sessions.create({ title: "Pinned" })

      yield* prompt.prompt({
        sessionID: chat.id,
        agent: "build",
        noReply: true,
        parts: [
          { type: "text", text: "hello v2" },
          {
            type: "file",
            mime: "text/plain",
            filename: "note.txt",
            url: "data:text/plain;base64,bm90ZSBjb250ZW50",
          },
        ],
      })

      const messages = yield* SessionV2.Service.use((session) => session.messages({ sessionID: chat.id })).pipe(
        Effect.provide(SessionExecution.noopLayer),
        Effect.provide(SessionV2.defaultLayer),
      )
      const { db } = yield* Database.Service
      const row = yield* db
        .select()
        .from(SessionMessageTable)
        .where(eq(SessionMessageTable.session_id, chat.id))
        .get()
        .pipe(Effect.orDie)
      expect(messages.find((message) => message.type === "user")).toMatchObject({ type: "user", text: "hello v2" })
      expect(typeof row?.data.time.created).toBe("number")
      expect(messages).toEqual(
        expect.arrayContaining([
          expect.objectContaining({ type: "synthetic", text: expect.stringContaining("Called the Read tool") }),
          expect.objectContaining({ type: "synthetic", text: "note content" }),
        ]),
      )
    }),
  { config: cfg },
)

it.instance("static loop returns assistant text through local provider", () =>
  Effect.gen(function* () {
    const { llm } = yield* useServerConfig(providerCfg)
    const prompt = yield* SessionPrompt.Service
    const sessions = yield* Session.Service
    const session = yield* sessions.create({
      title: "Prompt provider",
      permission: [{ permission: "*", pattern: "*", action: "allow" }],
    })

    yield* prompt.prompt({
      sessionID: session.id,
      agent: "build",
      noReply: true,
      parts: [{ type: "text", text: "hello" }],
    })

    yield* llm.text("world")

    const result = yield* prompt.loop({ sessionID: session.id })
    expect(result.info.role).toBe("assistant")
    expect(result.parts.some((part) => part.type === "text" && part.text === "world")).toBe(true)
    expect(yield* llm.hits).toHaveLength(1)
    expect(yield* llm.pending).toBe(0)
  }),
)

it.instance("static loop consumes queued replies across turns", () =>
  Effect.gen(function* () {
    const { llm } = yield* useServerConfig(providerCfg)
    const prompt = yield* SessionPrompt.Service
    const sessions = yield* Session.Service
    const session = yield* sessions.create({
      title: "Prompt provider turns",
      permission: [{ permission: "*", pattern: "*", action: "allow" }],
    })

    yield* prompt.prompt({
      sessionID: session.id,
      agent: "build",
      noReply: true,
      parts: [{ type: "text", text: "hello one" }],
    })

    yield* llm.text("world one")

    const first = yield* prompt.loop({ sessionID: session.id })
    expect(first.info.role).toBe("assistant")
    expect(first.parts.some((part) => part.type === "text" && part.text === "world one")).toBe(true)

    yield* prompt.prompt({
      sessionID: session.id,
      agent: "build",
      noReply: true,
      parts: [{ type: "text", text: "hello two" }],
    })

    yield* llm.text("world two")

    const second = yield* prompt.loop({ sessionID: session.id })
    expect(second.info.role).toBe("assistant")
    expect(second.parts.some((part) => part.type === "text" && part.text === "world two")).toBe(true)

    expect(yield* llm.hits).toHaveLength(2)
    expect(yield* llm.pending).toBe(0)
  }),
)

it.instance("loop continues when finish is tool-calls", () =>
  Effect.gen(function* () {
    const { llm } = yield* useServerConfig(providerCfg)
    const prompt = yield* SessionPrompt.Service
    const sessions = yield* Session.Service
    const session = yield* sessions.create({
      title: "Pinned",
      permission: [{ permission: "*", pattern: "*", action: "allow" }],
    })
    yield* prompt.prompt({
      sessionID: session.id,
      agent: "build",
      noReply: true,
      parts: [{ type: "text", text: "hello" }],
    })
    yield* llm.tool("first", { value: "first" })
    yield* llm.text("second")

    const result = yield* prompt.loop({ sessionID: session.id })
    expect(yield* llm.calls).toBe(2)
    expect(result.info.role).toBe("assistant")
    if (result.info.role === "assistant") {
      expect(result.parts.some((part) => part.type === "text" && part.text === "second")).toBe(true)
      expect(result.info.finish).toBe("stop")
    }
  }),
)

it.instance(
  "active goal continues across provider turns until update_goal completes it",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig(providerCfg)
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const goals = yield* SessionGoal.Service
      const session = yield* sessions.create({
        title: "Goal loop",
        permission: [{ permission: "*", pattern: "*", action: "allow" }],
      })
      const started = yield* goals.start(session.id, "finish the long-running task")
      const user = yield* prompt.prompt({
        sessionID: session.id,
        agent: "build",
        noReply: true,
        parts: [{ type: "text", text: started.goal.objective }],
      })
      yield* goals.bindPrompt({ sessionID: session.id, createdAt: started.goal.createdAt, messageID: user.info.id })

      yield* llm.push(reply().reason("initial reasoning reached the output limit").length())
      yield* llm.text("partial progress")
      yield* llm.push(
        reply().tool("update_goal", { status: "complete", reason: "verified" }).usage({ input: 700, output: 100 }),
      )
      yield* llm.text("goal finished")

      const result = yield* prompt.loop({ sessionID: session.id })
      expect(yield* llm.calls).toBe(4)
      expect((yield* goals.get(session.id))?.status).toBe("complete")
      const retry = (yield* llm.inputs)[1].messages
      if (!Array.isArray(retry)) throw new Error("expected LLM messages")
      expect(retry.at(-2).content).toContain("previous response reached the output token limit")
      expect(retry.at(-1).content).toContain("The current Goal is ACTIVE.")
      expect(result.parts.some((part) => part.type === "text" && part.text === "goal finished")).toBe(true)

      const messages = yield* MessageV2.filterCompactedEffect(session.id)
      expect(
        messages.some((message) =>
          message.parts.some(
            (part) => part.type === "text" && part.synthetic === true && part.text.includes("Continue working toward"),
          ),
        ),
      ).toBe(true)
    }),
  30_000,
)

it.instance(
  "active goal pauses when output length recovery is exhausted",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig(providerCfg)
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const goals = yield* SessionGoal.Service
      const session = yield* sessions.create({ title: "Goal recovery limit" })
      const started = yield* goals.start(session.id, "finish within the recovery limit")
      const user = yield* prompt.prompt({
        sessionID: session.id,
        agent: "build",
        noReply: true,
        parts: [{ type: "text", text: started.goal.objective }],
      })
      yield* goals.bindPrompt({ sessionID: session.id, createdAt: started.goal.createdAt, messageID: user.info.id })
      yield* llm.push(reply().reason("partial reasoning").length(), reply().reason("still truncated").length())
      const result = yield* prompt.loop({ sessionID: session.id })
      expect(yield* llm.calls).toBe(2)
      expect(result.info).toMatchObject({ role: "assistant", error: { name: "MessageOutputLengthError" } })
      expect((yield* goals.get(session.id))?.status).toBe("paused")
    }),
  30_000,
)

it.instance(
  "active goal continues after the user rejects a tool permission",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig(providerCfg)
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const goals = yield* SessionGoal.Service
      const permission = yield* Permission.Service
      const session = yield* sessions.create({
        title: "Goal deny continue",
        permission: [
          { permission: "*", pattern: "*", action: "allow" },
          { permission: "todowrite", pattern: "*", action: "ask" },
        ],
      })
      const started = yield* goals.start(session.id, "finish the long-running task")
      const user = yield* prompt.prompt({
        sessionID: session.id,
        agent: "build",
        noReply: true,
        parts: [{ type: "text", text: started.goal.objective }],
      })
      yield* goals.bindPrompt({ sessionID: session.id, createdAt: started.goal.createdAt, messageID: user.info.id })

      const rejector = yield* Effect.gen(function* () {
        while (true) {
          const pending = yield* permission.list()
          const request = pending[0]
          if (request) {
            yield* permission.reply({ requestID: request.id, reply: "reject" })
            return
          }
          yield* Effect.sleep("20 millis")
        }
      }).pipe(Effect.forkChild)

      yield* llm.tool("todowrite", {
        todos: [{ content: "do the work", status: "in_progress", priority: "high" }],
      })
      yield* llm.tool("update_goal", { status: "complete", reason: "user skipped the denied step" })
      yield* llm.text("goal finished without that tool")

      const result = yield* prompt.loop({ sessionID: session.id }).pipe(Effect.ensuring(Fiber.interrupt(rejector)))
      expect(yield* llm.calls).toBe(3)
      expect((yield* goals.get(session.id))?.status).toBe("complete")
      expect(result.parts.some((part) => part.type === "text" && part.text === "goal finished without that tool")).toBe(
        true,
      )
    }),
  30_000,
)

function goalToolOutputs(messages: SessionV1.WithParts[]) {
  return messages.flatMap((message) =>
    message.parts.flatMap((part) =>
      part.type === "tool" && part.tool === "update_goal" && part.state.status === "completed"
        ? [part.state.output]
        : [],
    ),
  )
}

const startBoundGoal = Effect.fn("test.startBoundGoal")(function* (sessionID: SessionID, objective: string) {
  const prompt = yield* SessionPrompt.Service
  const goals = yield* SessionGoal.Service
  const started = yield* goals.start(sessionID, objective)
  const user = yield* prompt.prompt({
    sessionID,
    agent: "build",
    noReply: true,
    parts: [{ type: "text", text: objective }],
  })
  yield* goals.bindPrompt({ sessionID, createdAt: started.goal.createdAt, messageID: user.info.id })
})

it.instance(
  "a paused goal resumes when the user asks to continue and update_goal reactivates it",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig(providerCfg)
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const goals = yield* SessionGoal.Service
      const session = yield* sessions.create({
        title: "Goal resume",
        permission: [{ permission: "*", pattern: "*", action: "allow" }],
      })
      yield* startBoundGoal(session.id, "finish the interrupted task")
      yield* goals.pause(session.id, "interrupted by user")

      yield* prompt.prompt({
        sessionID: session.id,
        agent: "build",
        noReply: true,
        parts: [{ type: "text", text: "继续" }],
      })
      yield* llm.push(reply().tool("update_goal", { status: "active" }).usage({ input: 300, output: 20 }))
      yield* llm.text("made progress")
      yield* llm.tool("update_goal", { status: "complete", reason: "verified" })
      yield* llm.text("goal finished")

      const result = yield* prompt.loop({ sessionID: session.id })
      expect(yield* llm.calls).toBe(4)
      expect((yield* goals.get(session.id))?.status).toBe("complete")
      expect(result.parts.some((part) => part.type === "text" && part.text === "goal finished")).toBe(true)

      const inputs = (yield* llm.inputs).map((input) => {
        if (!Array.isArray(input.messages)) throw new Error("expected LLM messages")
        return input.messages
      })
      expect(JSON.stringify(inputs[0])).toContain("This session has a paused DevEco goal.")
      expect(JSON.stringify(inputs[0])).not.toContain("DevEco goal mode is active")
      expect(inputs[0].at(-2).content).toStartWith("继续")
      expect(inputs[0].at(-1)).toEqual({
        role: "user",
        content: expect.stringMatching(/^<system-reminder>\nThe current Goal is PAUSED\./),
      })
      expect(inputs[0].at(-1).content).toContain('call update_goal with status "active"')
      expect(JSON.stringify(inputs[1])).toContain("DevEco goal mode is active")
      expect(JSON.stringify(inputs[1])).not.toContain("This session has a paused DevEco goal.")
      for (const request of inputs.slice(1, 3)) {
        expect(request.at(-1).content).toContain("The current Goal is ACTIVE.")
        expect(request.at(-1).content).toContain('call update_goal with status "complete"')
        expect(JSON.stringify(request).match(/The current Goal is /g)).toHaveLength(1)
      }
      expect(JSON.stringify(inputs[3])).not.toContain("The current Goal is ")

      const messages = yield* MessageV2.filterCompactedEffect(session.id)
      expect(JSON.stringify(messages)).not.toContain("The current Goal is ")
      expect(goalToolOutputs(messages)[0]).toContain("finish the interrupted task")
      expect(
        messages.some((message) =>
          message.parts.some(
            (part) => part.type === "text" && part.synthetic === true && part.text.includes("Continue working toward"),
          ),
        ),
      ).toBe(true)
    }),
  30_000,
)

it.instance(
  "update_goal does not reactivate a completed goal",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig(providerCfg)
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const goals = yield* SessionGoal.Service
      const session = yield* sessions.create({
        title: "Completed goal resume",
        permission: [{ permission: "*", pattern: "*", action: "allow" }],
      })
      yield* startBoundGoal(session.id, "finished task")
      yield* goals.complete(session.id, "verified")

      yield* prompt.prompt({
        sessionID: session.id,
        agent: "build",
        noReply: true,
        parts: [{ type: "text", text: "继续" }],
      })
      yield* llm.tool("update_goal", { status: "active" })
      yield* llm.text("the goal is already done")

      yield* prompt.loop({ sessionID: session.id })
      expect(yield* llm.calls).toBe(2)
      expect((yield* goals.get(session.id))?.status).toBe("complete")
      expect(JSON.stringify((yield* llm.inputs)[0])).not.toContain("paused DevEco goal")
      expect(goalToolOutputs(yield* MessageV2.filterCompactedEffect(session.id))[0]).toContain("already complete")
    }),
  30_000,
)

it.instance(
  "update_goal clears a paused goal the user no longer wants",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig(providerCfg)
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const goals = yield* SessionGoal.Service
      const session = yield* sessions.create({
        title: "Clear paused goal",
        permission: [{ permission: "*", pattern: "*", action: "allow" }],
      })
      yield* startBoundGoal(session.id, "abandoned task")
      yield* goals.pause(session.id, "interrupted by user")

      yield* prompt.prompt({
        sessionID: session.id,
        agent: "build",
        noReply: true,
        parts: [{ type: "text", text: "不用继续了" }],
      })
      yield* llm.tool("update_goal", { status: "cleared" })
      yield* llm.text("goal dropped")
      yield* prompt.loop({ sessionID: session.id })
      expect(yield* llm.calls).toBe(2)
      expect(yield* goals.get(session.id)).toBeNull()
      expect(goalToolOutputs(yield* MessageV2.filterCompactedEffect(session.id))[0]).toContain("discarded")

      // Once cleared, later turns no longer carry the paused goal prompt.
      yield* prompt.prompt({
        sessionID: session.id,
        agent: "build",
        noReply: true,
        parts: [{ type: "text", text: "hi" }],
      })
      yield* llm.text("hello")
      yield* prompt.loop({ sessionID: session.id })
      const inputs = yield* llm.inputs
      expect(JSON.stringify(inputs[0])).toContain("This session has a paused DevEco goal.")
      expect(JSON.stringify(inputs[2])).not.toContain("paused DevEco goal")
      expect(JSON.stringify(inputs.slice(1))).not.toContain("The current Goal is ")
    }),
  30_000,
)

it.instance(
  "update_goal clearing an active goal ends its loop",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig(providerCfg)
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const goals = yield* SessionGoal.Service
      const session = yield* sessions.create({
        title: "Clear active goal",
        permission: [{ permission: "*", pattern: "*", action: "allow" }],
      })
      yield* startBoundGoal(session.id, "task the user drops")

      yield* llm.tool("update_goal", { status: "cleared" })
      yield* llm.text("stopped working on it")
      yield* prompt.loop({ sessionID: session.id })
      // Without a goal there is no continuation turn after the reply.
      expect(yield* llm.calls).toBe(2)
      expect(yield* goals.get(session.id)).toBeNull()
    }),
  30_000,
)

it.instance(
  "the paused goal prompt is only shown to the agent that runs the goal",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig(providerCfg)
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const goals = yield* SessionGoal.Service
      const session = yield* sessions.create({
        title: "Paused goal other agent",
        permission: [{ permission: "*", pattern: "*", action: "allow" }],
      })
      yield* startBoundGoal(session.id, "build-only task")
      yield* goals.pause(session.id, "interrupted by user")

      yield* prompt.prompt({
        sessionID: session.id,
        agent: "plan",
        noReply: true,
        parts: [{ type: "text", text: "继续" }],
      })
      yield* llm.text("planning instead")

      yield* prompt.loop({ sessionID: session.id })
      expect(yield* llm.calls).toBe(1)
      const input = JSON.stringify((yield* llm.inputs)[0])
      expect(input).not.toContain("paused DevEco goal")
      expect(input).not.toContain("The current Goal is ")
      expect((yield* goals.get(session.id))?.status).toBe("paused")
    }),
  30_000,
)

it.instance(
  "a command that declares loop starts a goal loop session until update_goal completes it",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig((url) => ({
        ...providerCfg(url),
        command: { task_demo: { template: "Task: $ARGUMENTS", agent: "build", loop: true } },
      }))
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const goals = yield* SessionGoal.Service
      const session = yield* sessions.create({
        title: "Loop command",
        permission: [{ permission: "*", pattern: "*", action: "allow" }],
      })

      yield* llm.text("partial progress")
      yield* llm.tool("update_goal", { status: "complete", reason: "verified" })
      yield* llm.text("task finished")

      const result = yield* prompt.command({
        sessionID: session.id,
        command: "task_demo",
        arguments: "ship the demo",
      })
      expect(yield* llm.calls).toBe(3)
      expect(yield* goals.get(session.id)).toMatchObject({
        objective: "ship the demo",
        status: "complete",
        agent: "build",
      })
      expect(JSON.stringify((yield* llm.inputs)[0])).toContain("Task: ship the demo")
      expect(result.parts.some((part) => part.type === "text" && part.text === "task finished")).toBe(true)

      const messages = yield* MessageV2.filterCompactedEffect(session.id)
      expect(
        messages.some((message) =>
          message.parts.some(
            (part) => part.type === "text" && part.synthetic === true && part.text.includes("Continue working toward"),
          ),
        ),
      ).toBe(true)
    }),
  30_000,
)

it.instance(
  "a loop command without an objective is rejected before a goal starts",
  () =>
    Effect.gen(function* () {
      yield* useServerConfig((url) => ({
        ...providerCfg(url),
        command: { task_demo: { template: "Task: $ARGUMENTS", agent: "build", loop: true } },
      }))
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const goals = yield* SessionGoal.Service
      const session = yield* sessions.create({ title: "Empty loop command" })

      const exit = yield* prompt
        .command({ sessionID: session.id, command: "task_demo", arguments: "  " })
        .pipe(Effect.exit)
      expect(Exit.isFailure(exit)).toBe(true)
      expect(yield* goals.get(session.id)).toBeNull()
    }),
  30_000,
)

it.instance(
  "update_goal is offered only while the session has a goal loop",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig(providerCfg)
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const session = yield* sessions.create({
        title: "No goal",
        permission: [{ permission: "*", pattern: "*", action: "allow" }],
      })
      yield* prompt.prompt({
        sessionID: session.id,
        agent: "build",
        noReply: true,
        parts: [{ type: "text", text: "hello" }],
      })
      yield* llm.text("hi")

      yield* prompt.loop({ sessionID: session.id })
      const input = JSON.stringify((yield* llm.inputs)[0])
      expect(input).toContain("glob")
      expect(input).not.toContain("update_goal")
    }),
  30_000,
)

it.instance(
  "a loop subagent run through the task tool keeps its own goal loop until update_goal completes it",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig((url) => ({
        ...providerCfg(url),
        agent: {
          // An allowlist-style permission set must still leave the loop its exit.
          looper: { mode: "subagent", description: "Loops until done", loop: true, permission: { "*": "deny" } },
        },
      }))
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const goals = yield* SessionGoal.Service
      const parent = yield* sessions.create({
        title: "Loop subagent",
        permission: [{ permission: "*", pattern: "*", action: "allow" }],
      })

      yield* llm.tool("task", { description: "Build widget", prompt: "build the widget", subagent_type: "looper" })
      yield* llm.text("child progress")
      yield* llm.tool("update_goal", { status: "complete", reason: "widget verified" })
      yield* llm.text("child done")
      yield* llm.text("parent done")

      yield* prompt.prompt({ sessionID: parent.id, agent: "build", parts: [{ type: "text", text: "delegate it" }] })
      expect(yield* llm.calls).toBe(5)

      const task = (yield* MessageV2.filterCompactedEffect(parent.id))
        .flatMap((message) => message.parts)
        .find((part) => part.type === "tool" && part.tool === "task")
      if (task?.type !== "tool" || task.state.status !== "completed") throw new Error("task tool did not complete")
      expect(task.state.output).toContain("child done")
      expect(task.state.output).toContain(`<goal status="complete">\nwidget verified\n</goal>`)

      const child = SessionID.make(String(task.state.metadata.sessionId))
      expect(yield* goals.get(child)).toMatchObject({
        objective: "build the widget",
        status: "complete",
        agent: "looper",
      })
      expect((yield* goals.get(child))?.command).toBeUndefined()
      expect(yield* goals.get(parent.id)).toBeNull()

      const inputs = yield* llm.inputs
      const parentTurns = inputs.filter((input) => JSON.stringify(input.messages).includes("delegate it"))
      const childTurns = inputs.filter((input) => !parentTurns.includes(input))
      expect(parentTurns).toHaveLength(2)
      expect(childTurns).toHaveLength(3)
      expect(childTurns.every((input) => JSON.stringify(input.tools).includes(`"update_goal"`))).toBe(true)
      expect(childTurns.some((input) => JSON.stringify(input).includes("<sdd_workflow>"))).toBe(false)
      expect(parentTurns.some((input) => JSON.stringify(input.tools).includes(`"update_goal"`))).toBe(false)
    }),
  30_000,
)

it.instance(
  "a resumed goal re-enters its interrupted loop subagent through its task_id",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig((url) => ({
        ...providerCfg(url),
        agent: { looper: { mode: "subagent", description: "Loops until done", loop: true } },
        command: { task_demo: { template: "Task: $ARGUMENTS", agent: "build", loop: true } },
      }))
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const goals = yield* SessionGoal.Service
      const parent = yield* sessions.create({
        title: "Resume loop subagent",
        permission: [{ permission: "*", pattern: "*", action: "allow" }],
      })

      yield* llm.tool("task", { description: "Build widget", prompt: "build the widget", subagent_type: "looper" })
      yield* llm.hang
      const fiber = yield* prompt
        .command({ sessionID: parent.id, command: "task_demo", arguments: "ship the demo" })
        .pipe(Effect.forkChild)
      yield* llm.wait(2)
      yield* goals.pause(parent.id, "stopped by user")
      yield* prompt.cancel(parent.id)
      yield* Fiber.await(fiber)

      const [child] = yield* sessions.children(parent.id)
      const paused = yield* goals.get(child.id)
      expect(paused?.status).toBe("paused")
      expect(SessionGoal.reminderMessages(paused, "looper")).toEqual([])
      const interrupted = yield* goals.interrupted(parent.id)
      expect(interrupted).toEqual([{ sessionID: child.id, agent: "looper", objective: "build the widget" }])

      yield* goals.resume(parent.id, {
        admitPrompt: (goal) =>
          prompt
            .prompt({
              sessionID: parent.id,
              agent: goal.agent,
              noReply: true,
              parts: [{ type: "text", text: SessionGoal.continuationPrompt(goal, interrupted), synthetic: true }],
            })
            .pipe(Effect.map((message) => message.info.id)),
      })
      yield* llm.tool("task", {
        description: "Resume widget",
        prompt: "continue",
        subagent_type: "looper",
        task_id: child.id,
      })
      yield* llm.tool("update_goal", { status: "complete", reason: "widget verified" })
      yield* llm.text("child done")
      yield* llm.tool("update_goal", { status: "complete", reason: "demo shipped" })
      yield* llm.text("parent done")

      yield* prompt.loop({ sessionID: parent.id })
      expect(JSON.stringify(yield* llm.inputs)).toContain(`task_id: ${child.id}, subagent_type: looper`)
      // The resumed loop keeps its objective; the new prompt is only a message.
      expect(yield* goals.get(child.id)).toMatchObject({ objective: "build the widget", status: "complete" })
      expect(yield* sessions.children(parent.id)).toHaveLength(1)
      expect((yield* goals.get(parent.id))?.status).toBe("complete")
      expect(yield* goals.interrupted(parent.id)).toEqual([])
    }),
  30_000,
)

it.instance(
  "a loop subagent cannot run in the background",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig((url) => ({
        ...providerCfg(url),
        agent: { looper: { mode: "subagent", description: "Loops until done", loop: true } },
      }))
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const parent = yield* sessions.create({
        title: "Background loop subagent",
        permission: [{ permission: "*", pattern: "*", action: "allow" }],
      })

      yield* llm.tool("task", {
        description: "Build widget",
        prompt: "build the widget",
        subagent_type: "looper",
        background: true,
      })
      yield* llm.text("parent done")

      yield* prompt.prompt({ sessionID: parent.id, agent: "build", parts: [{ type: "text", text: "delegate it" }] })
      const task = (yield* MessageV2.filterCompactedEffect(parent.id))
        .flatMap((message) => message.parts)
        .find((part) => part.type === "tool" && part.tool === "task")
      expect(task?.type === "tool" && task.state.status === "error").toBe(true)
      expect(yield* llm.calls).toBe(2)
    }),
  30_000,
)

it.instance(
  "a cancelled goal loop is paused instead of left active",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig((url) => ({
        ...providerCfg(url),
        command: { task_demo: { template: "Task: $ARGUMENTS", agent: "build", loop: true } },
      }))
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const goals = yield* SessionGoal.Service
      const session = yield* sessions.create({ title: "Cancelled loop" })
      yield* llm.hang

      const fiber = yield* prompt
        .command({ sessionID: session.id, command: "task_demo", arguments: "never finishes" })
        .pipe(Effect.forkChild)
      yield* llm.wait(1)
      yield* prompt.cancel(session.id)
      yield* Fiber.await(fiber)
      expect((yield* goals.get(session.id))?.status).toBe("paused")
    }),
  30_000,
)

it.instance(
  "the loop kernel adds its own rules and no workflow, whatever the command is called",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig((url) => ({
        ...providerCfg(url),
        command: { goal: { template: "$ARGUMENTS", agent: "build", loop: true } },
      }))
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const goals = yield* SessionGoal.Service
      const session = yield* sessions.create({
        title: "Kernel prompt",
        permission: [{ permission: "*", pattern: "*", action: "allow" }],
      })

      yield* llm.tool("update_goal", { status: "complete", reason: "done" })
      yield* llm.text("goal finished")

      yield* prompt.command({ sessionID: session.id, command: "goal", arguments: "goal objective" })
      // The command name is recorded so the plugin that owns it can add its workflow.
      expect(yield* goals.get(session.id)).toMatchObject({ status: "complete", command: "goal" })
      const input = JSON.stringify((yield* llm.inputs)[0])
      expect(input).toContain("DevEco goal mode is active.")
      expect(input).not.toContain("<sdd_workflow>")
    }),
  30_000,
)

it.instance("glob tool keeps instance context during prompt runs", () =>
  Effect.gen(function* () {
    const { dir, llm } = yield* useServerConfig(providerCfg)
    const prompt = yield* SessionPrompt.Service
    const sessions = yield* Session.Service
    const session = yield* sessions.create({
      title: "Glob context",
      permission: [{ permission: "*", pattern: "*", action: "allow" }],
    })
    const file = path.join(dir, "probe.txt")
    yield* writeText(file, "probe")

    yield* prompt.prompt({
      sessionID: session.id,
      agent: "build",
      noReply: true,
      parts: [{ type: "text", text: "find text files" }],
    })
    yield* llm.tool("glob", { pattern: "**/*.txt" })
    yield* llm.text("done")

    const result = yield* prompt.loop({ sessionID: session.id })
    expect(result.info.role).toBe("assistant")

    const msgs = yield* MessageV2.filterCompactedEffect(session.id)
    const tool = msgs
      .flatMap((msg) => msg.parts)
      .find(
        (part): part is CompletedToolPart =>
          part.type === "tool" && part.tool === "glob" && part.state.status === "completed",
      )
    if (!tool) return

    expect(tool.state.output).toContain(file)
    expect(tool.state.output).not.toContain("No context found for instance")
    expect(result.parts.some((part) => part.type === "text" && part.text === "done")).toBe(true)
  }),
)

it.instance("loop continues when finish is stop but assistant has tool parts", () =>
  Effect.gen(function* () {
    const { llm } = yield* useServerConfig(providerCfg)
    const prompt = yield* SessionPrompt.Service
    const sessions = yield* Session.Service
    const session = yield* sessions.create({
      title: "Pinned",
      permission: [{ permission: "*", pattern: "*", action: "allow" }],
    })
    yield* prompt.prompt({
      sessionID: session.id,
      agent: "build",
      noReply: true,
      parts: [{ type: "text", text: "hello" }],
    })
    yield* llm.push(reply().tool("first", { value: "first" }).stop())
    yield* llm.text("second")

    const result = yield* prompt.loop({ sessionID: session.id })
    expect(yield* llm.calls).toBe(2)
    expect(result.info.role).toBe("assistant")
    if (result.info.role === "assistant") {
      expect(result.parts.some((part) => part.type === "text" && part.text === "second")).toBe(true)
      expect(result.info.finish).toBe("stop")
    }
  }),
)

it.instance("failed subtask preserves metadata on error tool state", () =>
  Effect.gen(function* () {
    const { llm } = yield* useServerConfig((url) => ({
      ...providerCfg(url),
      agent: {
        general: {
          model: "test/missing-model",
        },
      },
    }))
    const prompt = yield* SessionPrompt.Service
    const sessions = yield* Session.Service
    const chat = yield* sessions.create({ title: "Pinned" })
    yield* llm.tool("task", {
      description: "inspect bug",
      prompt: "look into the cache key path",
      subagent_type: "general",
    })
    yield* llm.text("done")
    const msg = yield* user(chat.id, "hello")
    yield* addSubtask(chat.id, msg.id)

    const result = yield* prompt.loop({ sessionID: chat.id })
    expect(result.info.role).toBe("assistant")
    expect(yield* llm.calls).toBe(2)

    const msgs = yield* MessageV2.filterCompactedEffect(chat.id)
    const taskMsg = msgs.find((item) => item.info.role === "assistant" && item.info.agent === "general")
    expect(taskMsg?.info.role).toBe("assistant")
    if (!taskMsg || taskMsg.info.role !== "assistant") return

    const tool = errorTool(taskMsg.parts)
    if (!tool) return

    expect(tool.state.error).toContain("Tool execution failed")
    expect(tool.state.metadata).toBeDefined()
    expect(tool.state.metadata?.sessionId).toBeDefined()
    expect(tool.state.metadata?.model).toEqual({
      providerID: ProviderV2.ID.make("test"),
      modelID: ModelV2.ID.make("missing-model"),
    })
  }),
)

it.instance("subtask child inherits parent session external_directory allow", () =>
  Effect.gen(function* () {
    const { llm } = yield* useServerConfig(providerCfg)
    const prompt = yield* SessionPrompt.Service
    const sessions = yield* Session.Service
    const chat = yield* sessions.create({
      title: "Parent",
      permission: [{ permission: "external_directory", pattern: "/tmp/allowed/*", action: "allow" }],
    })
    yield* llm.text("done")
    const msg = yield* user(chat.id, "hello")
    yield* addSubtask(chat.id, msg.id)

    yield* prompt.loop({ sessionID: chat.id })

    const kids = yield* sessions.children(chat.id)
    expect(kids).toHaveLength(1)
    const child = kids[0]!
    const rules = child.permission ?? []
    expect(rules).toEqual(
      expect.arrayContaining([{ permission: "external_directory", pattern: "/tmp/allowed/*", action: "allow" }]),
    )
    expect(Permission.evaluate("external_directory", "/tmp/allowed/file", rules).action).toBe("allow")
    expect(Permission.evaluate("task", "anything", rules).action).toBe("deny")
  }),
)

noLLMServer.instance(
  "prompt tools replace previous prompt tool rules",
  () =>
    Effect.gen(function* () {
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const session = yield* sessions.create({ title: "Prompt tools" })

      yield* prompt.prompt({
        sessionID: session.id,
        agent: "build",
        noReply: true,
        tools: { bash: false },
        parts: [{ type: "text", text: "first" }],
      })
      yield* prompt.prompt({
        sessionID: session.id,
        agent: "build",
        noReply: true,
        tools: { read: true },
        parts: [{ type: "text", text: "second" }],
      })

      const reloaded = yield* sessions.get(session.id)
      expect(reloaded.permission).toEqual([{ permission: "read", pattern: "*", action: "allow" }])
      expect(Permission.evaluate("bash", "anything", reloaded.permission ?? []).action).toBe("ask")
    }),
  { config: cfg },
)

it.instance(
  "running subtask preserves metadata after tool-call transition",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig(providerCfg)
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const chat = yield* sessions.create({ title: "Pinned" })
      yield* llm.hang
      const msg = yield* user(chat.id, "hello")
      yield* addSubtask(chat.id, msg.id)

      const fiber = yield* prompt.loop({ sessionID: chat.id }).pipe(Effect.forkChild)

      const tool = yield* pollWithTimeout(
        Effect.gen(function* () {
          const msgs = yield* MessageV2.filterCompactedEffect(chat.id)
          const taskMsg = msgs.find((item) => item.info.role === "assistant" && item.info.agent === "general")
          const tool = taskMsg?.parts.find((part): part is SessionV1.ToolPart => part.type === "tool")
          if (tool?.state.status === "running" && tool.state.metadata?.sessionId) return tool
        }),
        "timed out waiting for running subtask metadata",
      )

      if (tool.state.status !== "running") return
      expect(typeof tool.state.metadata?.sessionId).toBe("string")
      expect(tool.state.title).toBeDefined()
      expect(tool.state.metadata?.model).toBeDefined()

      yield* prompt.cancel(chat.id)
      yield* Fiber.await(fiber)
    }),
  5_000,
)

it.instance(
  "running task tool preserves metadata after tool-call transition",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig(providerCfg)
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const chat = yield* sessions.create({
        title: "Pinned",
        permission: [{ permission: "*", pattern: "*", action: "allow" }],
      })
      yield* llm.tool("task", {
        description: "inspect bug",
        prompt: "look into the cache key path",
        subagent_type: "general",
      })
      yield* llm.hang
      yield* user(chat.id, "hello")

      const fiber = yield* prompt.loop({ sessionID: chat.id }).pipe(Effect.forkChild)

      const tool = yield* pollWithTimeout(
        Effect.gen(function* () {
          const msgs = yield* MessageV2.filterCompactedEffect(chat.id)
          const assistant = msgs.findLast((item) => item.info.role === "assistant" && item.info.agent === "build")
          const tool = assistant?.parts.find(
            (part): part is SessionV1.ToolPart => part.type === "tool" && part.tool === "task",
          )
          if (tool?.state.status === "running" && tool.state.metadata?.sessionId) return tool
        }),
        "timed out waiting for running task metadata",
      )

      if (tool.state.status !== "running") return
      expect(typeof tool.state.metadata?.sessionId).toBe("string")
      expect(tool.state.title).toBe("inspect bug")
      expect(tool.state.metadata?.model).toBeDefined()

      yield* prompt.cancel(chat.id)
      yield* Fiber.await(fiber)
    }),
  10_000,
)

it.instance(
  "loop sets status to busy then idle",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig(providerCfg)
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const status = yield* SessionStatus.Service

      yield* llm.hang

      const chat = yield* sessions.create({})
      yield* user(chat.id, "hi")

      const fiber = yield* prompt.loop({ sessionID: chat.id }).pipe(Effect.forkChild)
      yield* llm.wait(1)
      expect((yield* status.get(chat.id)).type).toBe("busy")
      yield* prompt.cancel(chat.id)
      yield* Fiber.await(fiber)
      expect((yield* status.get(chat.id)).type).toBe("idle")
    }),
  3_000,
)

it.instance(
  "title agent uses text after stray think closing tag and stays local for third-party providers",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig(providerCfg)
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service

      const isTitleHit = (hit: { body: Record<string, unknown> }) =>
        JSON.stringify(hit.body).includes("Generate a title for this conversation")
      yield* llm.textMatch((hit) => !isTitleHit(hit), "world")
      yield* llm.pushMatch(
        isTitleHit,
        reply()
          .text(
            'The user message is "你好" which means "hello" in Chinese.\n\nI will write the title in Chinese.</think>打招呼',
          )
          .stop()
          .item(),
      )

      const chat = yield* sessions.create({})
      yield* prompt.prompt({
        sessionID: chat.id,
        agent: "build",
        noReply: true,
        parts: [{ type: "text", text: "你好" }],
      })
      const result = yield* prompt.loop({ sessionID: chat.id })
      expect(result.info.role).toBe("assistant")

      const title = yield* pollWithTimeout(
        Effect.gen(function* () {
          const info = yield* sessions.get(chat.id)
          return Session.isDefaultTitle(info.title) ? undefined : info.title
        }),
        "timed out waiting for generated title",
        "5 seconds",
      )
      expect(title).toBe("打招呼")
      // The `test` provider is a third-party provider: its generated title is
      // saved locally but never reported to the DevEco credit gateway.
      expect(reportSessionTitleCalls.filter(([sessionID]) => sessionID === chat.id)).toHaveLength(0)
    }),
  10_000,
)

it.instance(
  "compensates a missing title on a later turn using the first user message",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig(providerCfg)
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service

      const isTitleHit = (hit: { body: Record<string, unknown> }) =>
        JSON.stringify(hit.body).includes("Generate a title for this conversation")
      yield* llm.textMatch((hit) => !isTitleHit(hit), "world")
      yield* llm.pushMatch(isTitleHit, reply().text("补偿标题").stop().item())

      const chat = yield* sessions.create({})
      const firstMessage = "hello " + "x".repeat(2_500) + " LONG_TITLE_END"
      yield* seed(chat.id, { text: firstMessage })
      yield* user(chat.id, "second message")
      const result = yield* prompt.loop({ sessionID: chat.id })
      expect(result.info.role).toBe("assistant")

      const title = yield* pollWithTimeout(
        Effect.gen(function* () {
          const info = yield* sessions.get(chat.id)
          return Session.isDefaultTitle(info.title) ? undefined : info.title
        }),
        "timed out waiting for compensated title",
        "5 seconds",
      )
      expect(title).toBe("补偿标题")

      const titleHits = (yield* llm.hits).filter(isTitleHit)
      expect(titleHits).toHaveLength(1)
      const body = JSON.stringify(titleHits[0]!.body)
      expect(body).toContain("hello")
      expect(body).toContain("LONG_TITLE_END")
      expect(body).not.toContain("second message")
    }),
  10_000,
)

it.instance(
  "does not generate a title for a side-chat branch",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig(providerCfg)
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service

      const isTitleHit = (hit: { body: Record<string, unknown> }) =>
        JSON.stringify(hit.body).includes("Generate a title for this conversation")
      yield* llm.textMatch((hit) => !isTitleHit(hit), "world")
      yield* llm.pushMatch(isTitleHit, reply().text("侧边标题").stop().item())

      const chat = yield* sessions.create({
        metadata: {
          sideChat: { inheritedMessages: 0, parentThreadId: "ses_parent" },
        },
      })
      yield* prompt.prompt({
        sessionID: chat.id,
        agent: "build",
        noReply: true,
        parts: [{ type: "text", text: "侧边聊天" }],
      })
      yield* prompt.loop({ sessionID: chat.id })
      yield* Effect.sleep("250 millis")

      expect((yield* llm.hits).filter(isTitleHit)).toHaveLength(0)
      expect(Session.isDefaultTitle((yield* sessions.get(chat.id)).title)).toBe(true)
    }),
  10_000,
)

it.instance(
  "does not report a title when local persistence fails",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig(providerCfg)
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service

      const isTitleHit = (hit: { body: Record<string, unknown> }) =>
        JSON.stringify(hit.body).includes("Generate a title for this conversation")
      yield* llm.textMatch((hit) => !isTitleHit(hit), "world")
      yield* llm.pushMatch(isTitleHit, reply().text("标题").stop().item())

      const chat = yield* sessions.create({})
      const reportCalls = reportSessionTitleCalls.length
      const originalSetTitle = sessions.setTitle
      let attempts = 0
      const setTitleSpy = spyOn(sessions, "setTitle").mockImplementation(() => {
        attempts++
        return Effect.die("title save failed")
      })
      try {
        yield* prompt.prompt({
          sessionID: chat.id,
          agent: "build",
          noReply: true,
          parts: [{ type: "text", text: "你好" }],
        })
        yield* prompt.loop({ sessionID: chat.id })
        yield* pollWithTimeout(
          Effect.sync(() => (attempts > 0 ? (true as const) : undefined)),
          "timed out waiting for title persistence",
          "5 seconds",
        )
        expect(reportSessionTitleCalls.length).toBe(reportCalls)
      } finally {
        setTitleSpy.mockRestore()
      }
    }),
  10_000,
)

it.instance(
  "manual title wins while the generated title request is delayed",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig(providerCfg)
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const gate = yield* Deferred.make<void>()
      const isTitleHit = (hit: { body: Record<string, unknown> }) =>
        JSON.stringify(hit.body).includes("Generate a title for this conversation")
      yield* llm.textMatch((hit) => !isTitleHit(hit), "world")
      const chat = yield* sessions.create({})
      const originalSetTitle = sessions.setTitle
      const writable = sessions as { -readonly [K in keyof typeof sessions]: (typeof sessions)[K] }
      let attempted = false
      writable.setTitle = (input) => {
        attempted ||= input.ifDefault === true
        return Effect.gen(function* () {
          const saved = yield* originalSetTitle(input)
          return saved
        })
      }
      yield* llm.pushMatch(isTitleHit, reply().text("B").stop().wait(deferredAsPromise(gate)))
      yield* prompt.prompt({
        sessionID: chat.id,
        agent: "build",
        noReply: true,
        parts: [{ type: "text", text: "first message" }],
      })
      const loop = yield* prompt.loop({ sessionID: chat.id }).pipe(Effect.forkChild)
      yield* llm.wait(2)

      try {
        expect(yield* sessions.setTitle({ sessionID: chat.id, title: "C" })).toBe(true)
        yield* Deferred.succeed(gate, void 0)
        yield* Fiber.await(loop)
        yield* pollWithTimeout(
          Effect.sync(() => (attempted ? (true as const) : undefined)),
          "timed out waiting for conditional title write",
          "5 seconds",
        )
        expect((yield* sessions.get(chat.id)).title).toBe("C")
        expect(
          reportSessionTitleCalls.filter(([sessionID, title]) => sessionID === chat.id && title === "B"),
        ).toHaveLength(0)
      } finally {
        writable.setTitle = originalSetTitle
      }
    }),
  10_000,
)

// Cancel semantics

it.instance(
  "cancel interrupts loop and resolves with an assistant message",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig(providerCfg)
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const chat = yield* sessions.create({ title: "Pinned" })
      yield* seed(chat.id)

      yield* llm.hang

      yield* user(chat.id, "more")

      const fiber = yield* prompt.loop({ sessionID: chat.id }).pipe(Effect.forkChild)
      yield* llm.wait(1)
      yield* prompt.cancel(chat.id)
      const exit = yield* Fiber.await(fiber)
      expect(Exit.isSuccess(exit)).toBe(true)
      if (Exit.isSuccess(exit)) {
        expect(exit.value.info.role).toBe("assistant")
      }
    }),
  10_000,
)

it.instance(
  "cancel records MessageAbortedError on interrupted process",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig(providerCfg)
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const chat = yield* sessions.create({ title: "Pinned" })
      yield* llm.hang
      yield* user(chat.id, "hello")

      const fiber = yield* prompt.loop({ sessionID: chat.id }).pipe(Effect.forkChild)
      yield* llm.wait(1)
      yield* prompt.cancel(chat.id)
      const exit = yield* Fiber.await(fiber)
      expect(Exit.isSuccess(exit)).toBe(true)
      if (Exit.isSuccess(exit)) {
        const info = exit.value.info
        if (info.role === "assistant") {
          expect(info.error?.name).toBe("MessageAbortedError")
        }
      }
    }),
  3_000,
)

raceNoLLMServer.instance(
  "finalizes assistant when cancelled before processor creation completes",
  () =>
    Effect.gen(function* () {
      processorCreateStarted.length = 0
      yield* Effect.addFinalizer(() =>
        Effect.sync(() => {
          processorCreateStarted.length = 0
        }),
      )

      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const chat = yield* sessions.create({ title: "Processor creation race" })

      yield* prompt.prompt({
        sessionID: chat.id,
        agent: "build",
        noReply: true,
        parts: [{ type: "text", text: "first" }],
      })

      const firstCreate = defer<void>()
      processorCreateStarted.push(firstCreate.resolve)
      const first = yield* prompt.loop({ sessionID: chat.id }).pipe(Effect.forkChild)
      yield* Effect.promise(() => firstCreate.promise)

      yield* prompt.cancel(chat.id)
      const firstExit = yield* Fiber.await(first)
      expect(Exit.isSuccess(firstExit)).toBe(true)

      let messages = yield* sessions.messages({ sessionID: chat.id })
      const firstInterrupted = messages.at(-1)
      expect(firstInterrupted?.info.role).toBe("assistant")
      expect(firstInterrupted?.parts).toHaveLength(0)
      if (firstInterrupted?.info.role === "assistant") {
        expect(firstInterrupted.info.finish).toBeUndefined()
        expect(firstInterrupted.info.time.completed).toBeNumber()
        expect(firstInterrupted.info.error?.name).toBe("MessageAbortedError")
      }

      yield* prompt.prompt({
        sessionID: chat.id,
        agent: "build",
        noReply: true,
        parts: [{ type: "text", text: "second" }],
      })

      const secondCreate = defer<void>()
      processorCreateStarted.push(secondCreate.resolve)
      const second = yield* prompt.loop({ sessionID: chat.id }).pipe(Effect.forkChild)
      yield* Effect.promise(() => secondCreate.promise)

      yield* prompt.cancel(chat.id)
      const secondExit = yield* Fiber.await(second)
      expect(Exit.isSuccess(secondExit)).toBe(true)

      messages = yield* sessions.messages({ sessionID: chat.id })
      const poisonMessages = messages.filter(
        (message) =>
          message.info.role === "assistant" &&
          message.parts.length === 0 &&
          !message.info.finish &&
          !message.info.time.completed &&
          !message.info.error,
      )
      expect(poisonMessages).toHaveLength(0)

      const interruptedMessages = messages.filter(
        (message) =>
          message.info.role === "assistant" &&
          message.parts.length === 0 &&
          message.info.time.completed &&
          message.info.error?.name === "MessageAbortedError",
      )
      expect(interruptedMessages).toHaveLength(2)

      const lastUser = messages.at(-2)
      const lastAssistant = messages.at(-1)
      expect(lastUser?.info.role).toBe("user")
      expect(lastAssistant?.info.role).toBe("assistant")
      if (lastUser?.info.role === "user" && lastAssistant?.info.role === "assistant") {
        expect(lastAssistant.info.parentID).toBe(lastUser?.info.id)
      }
    }),
  { config: cfg },
  3_000,
)

noLLMServer.instance(
  "cancel finalizes subtask tool state",
  () =>
    Effect.gen(function* () {
      const ready = yield* Deferred.make<void>()
      const aborted = yield* Deferred.make<void>()
      const registry = yield* ToolRegistry.Service
      const { task } = yield* registry.named()
      const original = task.execute
      task.execute = (_args, ctx) =>
        Effect.callback<never>((_resume) => {
          ctx.abort.addEventListener("abort", () => succeedVoid(aborted), { once: true })
          if (ctx.abort.aborted) succeedVoid(aborted)
          succeedVoid(ready)
          return Effect.sync(() => succeedVoid(aborted))
        })
      yield* Effect.addFinalizer(() => Effect.sync(() => void (task.execute = original)))

      const { prompt, chat } = yield* boot()
      const msg = yield* user(chat.id, "hello")
      yield* addSubtask(chat.id, msg.id)

      const fiber = yield* prompt.loop({ sessionID: chat.id }).pipe(Effect.forkChild)
      yield* awaitWithTimeout(Deferred.await(ready), "timed out waiting for task tool to start", "10 seconds")
      yield* prompt.cancel(chat.id)

      const exit = yield* Fiber.await(fiber)
      expect(Exit.isSuccess(exit)).toBe(true)
      yield* awaitWithTimeout(Deferred.await(aborted), "timed out waiting for task tool abort", "10 seconds")

      const msgs = yield* MessageV2.filterCompactedEffect(chat.id)
      const taskMsg = msgs.find((item) => item.info.role === "assistant" && item.info.agent === "general")
      expect(taskMsg?.info.role).toBe("assistant")
      if (!taskMsg || taskMsg.info.role !== "assistant") return

      const tool = toolPart(taskMsg.parts)
      expect(tool?.type).toBe("tool")
      if (!tool) return

      expect(tool.state.status).not.toBe("running")
      expect(taskMsg.info.time.completed).toBeDefined()
      expect(taskMsg.info.finish).toBeDefined()
    }),
  { config: cfg },
  30_000,
)

it.instance(
  "cancel propagates from slash command subtask to child session",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig(providerCfg)
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const status = yield* SessionStatus.Service
      const chat = yield* sessions.create({ title: "Pinned" })
      yield* llm.hang
      const msg = yield* user(chat.id, "hello")
      yield* addSubtask(chat.id, msg.id)

      const fiber = yield* prompt.loop({ sessionID: chat.id }).pipe(Effect.forkChild)
      yield* llm.wait(1)

      const msgs = yield* MessageV2.filterCompactedEffect(chat.id)
      const taskMsg = msgs.find((item) => item.info.role === "assistant" && item.info.agent === "general")
      const tool = taskMsg ? toolPart(taskMsg.parts) : undefined
      const sessionID = tool?.state.status === "running" ? tool.state.metadata?.sessionId : undefined
      expect(typeof sessionID).toBe("string")
      if (typeof sessionID !== "string") throw new Error("missing child session id")
      const childID = SessionID.make(sessionID)
      expect((yield* status.get(childID)).type).toBe("busy")

      yield* prompt.cancel(chat.id)
      const exit = yield* Fiber.await(fiber)
      expect(Exit.isSuccess(exit)).toBe(true)

      expect((yield* status.get(chat.id)).type).toBe("idle")
      expect((yield* status.get(childID)).type).toBe("idle")
    }),
  10_000,
)

it.instance(
  "cancel with queued callers resolves all cleanly",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig(providerCfg)
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const chat = yield* sessions.create({ title: "Pinned" })
      yield* llm.hang
      yield* user(chat.id, "hello")

      const a = yield* prompt.loop({ sessionID: chat.id }).pipe(Effect.forkChild)
      yield* llm.wait(1)
      const b = yield* prompt.loop({ sessionID: chat.id }).pipe(Effect.forkChild({ startImmediately: true }))
      yield* Effect.yieldNow

      yield* prompt.cancel(chat.id)
      const [exitA, exitB] = yield* Effect.all([Fiber.await(a), Fiber.await(b)])
      expect(Exit.isSuccess(exitA)).toBe(true)
      expect(Exit.isSuccess(exitB)).toBe(true)
      if (Exit.isSuccess(exitA) && Exit.isSuccess(exitB)) {
        expect(exitA.value.info.id).toBe(exitB.value.info.id)
      }
    }),
  { git: true },
  10_000,
)

// Queue semantics

noLLMServer.instance("concurrent loop callers get same result", () =>
  Effect.gen(function* () {
    const { prompt, run, chat } = yield* boot()
    yield* seed(chat.id, { finish: "stop" })

    const [a, b] = yield* Effect.all([prompt.loop({ sessionID: chat.id }), prompt.loop({ sessionID: chat.id })], {
      concurrency: "unbounded",
    })

    expect(a.info.id).toBe(b.info.id)
    expect(a.info.role).toBe("assistant")
    yield* run.assertNotBusy(chat.id)
  }),
)

it.instance(
  "concurrent loop callers all receive same error result",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig(providerCfg)
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const chat = yield* sessions.create({ title: "Pinned" })

      yield* llm.fail("boom")
      yield* user(chat.id, "hello")

      const [a, b] = yield* Effect.all([prompt.loop({ sessionID: chat.id }), prompt.loop({ sessionID: chat.id })], {
        concurrency: "unbounded",
      })
      expect(a.info.id).toBe(b.info.id)
      expect(a.info.role).toBe("assistant")
    }),
  3_000,
)

it.instance(
  "prompt submitted during an active run is included in the next LLM input",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig(providerCfg)
      const gate = yield* Deferred.make<void>()
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const chat = yield* sessions.create({ title: "Pinned" })

      yield* llm.hold("first", deferredAsPromise(gate))
      yield* llm.text("second")

      const a = yield* prompt
        .prompt({
          sessionID: chat.id,
          agent: "build",
          model: ref,
          parts: [{ type: "text", text: "first" }],
        })
        .pipe(Effect.forkChild)

      yield* llm.wait(1)

      const id = MessageID.ascending()
      const b = yield* prompt
        .prompt({
          sessionID: chat.id,
          messageID: id,
          agent: "build",
          model: ref,
          parts: [{ type: "text", text: "second" }],
        })
        .pipe(Effect.forkChild)

      yield* pollWithTimeout(
        sessions
          .messages({ sessionID: chat.id })
          .pipe(
            Effect.map((msgs) =>
              msgs.some((msg) => msg.info.role === "user" && msg.info.id === id) ? true : undefined,
            ),
          ),
        "timed out waiting for second prompt to save",
      )

      yield* Deferred.succeed(gate, void 0)

      const [ea, eb] = yield* Effect.all([Fiber.await(a), Fiber.await(b)])
      expect(Exit.isSuccess(ea)).toBe(true)
      expect(Exit.isSuccess(eb)).toBe(true)
      expect(yield* llm.calls).toBe(2)

      const msgs = yield* sessions.messages({ sessionID: chat.id })
      const assistants = msgs.filter((msg) => msg.info.role === "assistant")
      expect(assistants).toHaveLength(2)
      const last = assistants.at(-1)
      if (!last || last.info.role !== "assistant") throw new Error("expected second assistant")
      expect(last.info.parentID).toBe(id)
      expect(last.parts.some((part) => part.type === "text" && part.text === "second")).toBe(true)

      const inputs = yield* llm.inputs
      expect(inputs).toHaveLength(2)
      const messages = inputs.at(-1)?.messages
      if (!Array.isArray(messages)) throw new Error("expected LLM messages")
      const lastMsg = messages.at(-1)
      expect(typeof lastMsg?.content).toBe("string")
      expect(lastMsg?.content.startsWith("second")).toBe(true)
      expect(lastMsg?.content).toMatch(/\n\[turn_[0-9a-z]{6}\]$/)
    }),
  3_000,
)

it.instance(
  "assertNotBusy fails with BusyError when loop running",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig(providerCfg)
      const prompt = yield* SessionPrompt.Service
      const run = yield* SessionRunState.Service
      const sessions = yield* Session.Service
      yield* llm.hang

      const chat = yield* sessions.create({})
      yield* user(chat.id, "hi")

      const fiber = yield* prompt.loop({ sessionID: chat.id }).pipe(Effect.forkChild)
      yield* llm.wait(1)

      const exit = yield* run.assertNotBusy(chat.id).pipe(Effect.exit)
      expect(Exit.isFailure(exit)).toBe(true)
      if (Exit.isFailure(exit)) {
        expect(Cause.squash(exit.cause)).toBeInstanceOf(Session.BusyError)
        expect(Cause.squash(exit.cause)).toMatchObject({ _tag: "SessionBusyError", sessionID: chat.id })
      }

      yield* prompt.cancel(chat.id)
      yield* Fiber.await(fiber)
    }),
  3_000,
)

noLLMServer.instance("assertNotBusy succeeds when idle", () =>
  Effect.gen(function* () {
    const run = yield* SessionRunState.Service
    const sessions = yield* Session.Service

    const chat = yield* sessions.create({})
    const exit = yield* run.assertNotBusy(chat.id).pipe(Effect.exit)
    expect(Exit.isSuccess(exit)).toBe(true)
  }),
)

// Shell semantics

it.instance(
  "shell rejects with BusyError when loop running",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig(providerCfg)
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const chat = yield* sessions.create({ title: "Pinned" })
      yield* llm.hang
      yield* user(chat.id, "hi")

      const fiber = yield* prompt.loop({ sessionID: chat.id }).pipe(Effect.forkChild)
      yield* llm.wait(1)

      const exit = yield* prompt.shell({ sessionID: chat.id, agent: "build", command: "echo hi" }).pipe(Effect.exit)
      expect(Exit.isFailure(exit)).toBe(true)
      if (Exit.isFailure(exit)) {
        expect(Cause.squash(exit.cause)).toBeInstanceOf(Session.BusyError)
        expect(Cause.squash(exit.cause)).toMatchObject({ _tag: "SessionBusyError", sessionID: chat.id })
      }

      yield* prompt.cancel(chat.id)
      yield* Fiber.await(fiber)
    }),
  3_000,
)

unixNoLLMServer(
  "shell captures stdout and stderr in completed tool output",
  () =>
    Effect.gen(function* () {
      const { prompt, run, chat } = yield* boot()
      const result = yield* prompt.shell({
        sessionID: chat.id,
        agent: "build",
        command: "printf out && printf err >&2",
      })

      expect(result.info.role).toBe("assistant")
      const tool = completedTool(result.parts)
      if (!tool) return

      expect(tool.state.output).toContain("out")
      expect(tool.state.output).toContain("err")
      expect(tool.state.metadata.output).toContain("out")
      expect(tool.state.metadata.output).toContain("err")
      yield* run.assertNotBusy(chat.id)
    }),
  { config: cfg },
)

unixNoLLMServer(
  "shell completes a fast command on the preferred shell",
  () =>
    Effect.gen(function* () {
      const { directory: dir } = yield* TestInstance
      const { prompt, run, chat } = yield* boot()
      const result = yield* prompt.shell({
        sessionID: chat.id,
        agent: "build",
        command: "pwd",
      })

      expect(result.info.role).toBe("assistant")
      const tool = completedTool(result.parts)
      if (!tool) return

      expect(tool.state.input.command).toBe("pwd")
      expect(tool.state.output).toContain(dir)
      expect(tool.state.metadata.output).toContain(dir)
      yield* run.assertNotBusy(chat.id)
    }),
  { config: cfg },
)

unixNoLLMServer(
  "shell uses configured shell over env shell",
  () =>
    withSh(() =>
      Effect.gen(function* () {
        if (!(yield* hasBash)) return

        const { prompt, chat } = yield* boot()
        const result = yield* prompt.shell({
          sessionID: chat.id,
          agent: "build",
          command: "[[ 1 -eq 1 ]] && printf configured",
        })

        const tool = completedTool(result.parts)
        if (!tool) return
        expect(tool.state.output).toContain("configured")
      }),
    ),
  { config: { ...cfg, shell: "bash" } },
  30_000,
)

unixNoLLMServer(
  "shell commands can change directory after startup",
  () =>
    withSh(() =>
      Effect.gen(function* () {
        const { directory: dir } = yield* TestInstance
        const { prompt, run, chat } = yield* boot()
        const parent = path.dirname(dir)
        const result = yield* prompt.shell({
          sessionID: chat.id,
          agent: "build",
          command: "cd .. && pwd",
        })

        expect(result.info.role).toBe("assistant")
        const tool = completedTool(result.parts)
        if (!tool) return

        expect(tool.state.output).toContain(parent)
        expect(tool.state.metadata.output).toContain(parent)
        yield* run.assertNotBusy(chat.id)
      }),
    ),
  { config: cfg },
)

unixNoLLMServer(
  "shell lists files from the project directory",
  () =>
    Effect.gen(function* () {
      const { directory: dir } = yield* TestInstance
      const { prompt, run, chat } = yield* boot()
      yield* writeText(path.join(dir, "README.md"), "# e2e\n")

      const result = yield* prompt.shell({
        sessionID: chat.id,
        agent: "build",
        command: "command ls",
      })

      expect(result.info.role).toBe("assistant")
      const tool = completedTool(result.parts)
      if (!tool) return

      expect(tool.state.input.command).toBe("command ls")
      expect(tool.state.output).toContain("README.md")
      expect(tool.state.metadata.output).toContain("README.md")
      yield* run.assertNotBusy(chat.id)
    }),
  { config: cfg },
)

unixNoLLMServer(
  "shell captures stderr from a failing command",
  () =>
    Effect.gen(function* () {
      const { prompt, run, chat } = yield* boot()
      const result = yield* prompt.shell({
        sessionID: chat.id,
        agent: "build",
        command: "command -v __nonexistent_cmd_e2e__ || echo 'not found' >&2; exit 1",
      })

      expect(result.info.role).toBe("assistant")
      const tool = completedTool(result.parts)
      if (!tool) return

      expect(tool.state.output).toContain("not found")
      expect(tool.state.metadata.output).toContain("not found")
      yield* run.assertNotBusy(chat.id)
    }),
  { config: cfg },
)

unixNoLLMServer(
  "shell updates running metadata before process exit",
  () =>
    withSh(() =>
      Effect.gen(function* () {
        const { prompt, chat } = yield* boot()

        const fiber = yield* prompt
          .shell({ sessionID: chat.id, agent: "build", command: "printf first && sleep 0.2 && printf second" })
          .pipe(Effect.forkChild)

        yield* pollWithTimeout(
          Effect.gen(function* () {
            const msgs = yield* MessageV2.filterCompactedEffect(chat.id)
            const taskMsg = msgs.find((item) => item.info.role === "assistant")
            const tool = taskMsg ? toolPart(taskMsg.parts) : undefined
            if (tool?.state.status === "running" && tool.state.metadata?.output.includes("first")) return true
          }),
          "timed out waiting for running shell metadata",
        )

        const exit = yield* Fiber.await(fiber)
        expect(Exit.isSuccess(exit)).toBe(true)
      }),
    ),
  { config: cfg },
  30_000,
)

it.instance(
  "loop waits while shell runs and starts after shell exits",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig(providerCfg)
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const chat = yield* sessions.create({
        title: "Pinned",
        permission: [{ permission: "*", pattern: "*", action: "allow" }],
      })
      yield* llm.text("after-shell")

      const sh = yield* prompt
        .shell({ sessionID: chat.id, agent: "build", command: "sleep 0.2" })
        .pipe(Effect.forkChild)
      yield* waitForBusy(chat.id)

      const loop = yield* prompt.loop({ sessionID: chat.id }).pipe(Effect.forkChild)
      yield* Effect.sleep(50)

      expect(yield* llm.calls).toBe(0)

      yield* Fiber.await(sh)
      const exit = yield* Fiber.await(loop)

      expect(Exit.isSuccess(exit)).toBe(true)
      if (Exit.isSuccess(exit)) {
        expect(exit.value.info.role).toBe("assistant")
        expect(exit.value.parts.some((part) => part.type === "text" && part.text === "after-shell")).toBe(true)
      }
      expect(yield* llm.calls).toBe(1)
    }),
  { git: true },
  10_000,
)

it.instance(
  "shell completion resumes queued loop callers",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig(providerCfg)
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const chat = yield* sessions.create({
        title: "Pinned",
        permission: [{ permission: "*", pattern: "*", action: "allow" }],
      })
      yield* llm.text("done")

      const sh = yield* prompt
        .shell({ sessionID: chat.id, agent: "build", command: "sleep 0.2" })
        .pipe(Effect.forkChild)
      yield* waitForBusy(chat.id)

      const a = yield* prompt.loop({ sessionID: chat.id }).pipe(Effect.forkChild)
      const b = yield* prompt.loop({ sessionID: chat.id }).pipe(Effect.forkChild)
      yield* Effect.sleep(50)

      expect(yield* llm.calls).toBe(0)

      yield* Fiber.await(sh)
      const [ea, eb] = yield* Effect.all([Fiber.await(a), Fiber.await(b)])

      expect(Exit.isSuccess(ea)).toBe(true)
      expect(Exit.isSuccess(eb)).toBe(true)
      if (Exit.isSuccess(ea) && Exit.isSuccess(eb)) {
        expect(ea.value.info.id).toBe(eb.value.info.id)
        expect(ea.value.info.role).toBe("assistant")
      }
      expect(yield* llm.calls).toBe(1)
    }),
  { git: true },
  10_000,
)

unix(
  "command ! expansion uses configured shell over env shell",
  () =>
    withSh(() =>
      Effect.gen(function* () {
        if (!(yield* hasBash)) return
        const { llm } = yield* useServerConfig((url) => ({
          ...providerCfg(url),
          shell: "bash",
          command: {
            probe: {
              template: "Probe: !`[[ 1 -eq 1 ]] && printf configured`",
            },
          },
        }))

        const { prompt, chat } = yield* boot()
        yield* llm.text("done")

        const result = yield* prompt.command({
          sessionID: chat.id,
          command: "probe",
          arguments: "",
        })

        expect(result.info.role).toBe("assistant")
        const inputs = yield* llm.inputs
        expect(JSON.stringify(inputs.at(-1)?.messages)).toContain("configured")
      }),
    ),
  30_000,
)

unixNoLLMServer(
  "cancel interrupts shell and resolves cleanly",
  () =>
    withSh(() =>
      Effect.gen(function* () {
        const { prompt, run, chat } = yield* boot()

        const sh = yield* prompt
          .shell({ sessionID: chat.id, agent: "build", command: "sleep 30" })
          .pipe(Effect.forkChild)
        yield* waitForBusy(chat.id)

        yield* prompt.cancel(chat.id)

        const status = yield* SessionStatus.Service
        expect((yield* status.get(chat.id)).type).toBe("idle")
        const busy = yield* run.assertNotBusy(chat.id).pipe(Effect.exit)
        expect(Exit.isSuccess(busy)).toBe(true)

        const exit = yield* Fiber.await(sh)
        expect(Exit.isSuccess(exit)).toBe(true)
        if (Exit.isSuccess(exit)) {
          expect(exit.value.info.role).toBe("assistant")
          const tool = completedTool(exit.value.parts)
          if (tool) {
            expect(tool.state.output).toContain("User aborted the command")
          }
        }
      }),
    ),
  { git: true, config: cfg },
  30_000,
)

unixNoLLMServer(
  "cancel persists aborted shell result when shell ignores TERM",
  () =>
    withSh(() =>
      Effect.gen(function* () {
        const { prompt, chat } = yield* boot()
        const { directory: dir } = yield* TestInstance
        const afs = yield* FSUtil.Service
        const ready = path.join(dir, ".trap-ready")

        const sh = yield* prompt
          .shell({
            sessionID: chat.id,
            agent: "build",
            // Touch marker AFTER trap installs so the test waits for the actual
            // ignore-TERM state before cancelling; otherwise SIGTERM can arrive
            // before `trap` runs and the escalation path is never exercised.
            command: `trap '' TERM; touch "${ready}"; sleep 30`,
          })
          .pipe(Effect.forkChild)

        yield* Effect.gen(function* () {
          while (!(yield* afs.existsSafe(ready))) {
            yield* Effect.sleep(Duration.millis(10))
          }
        }).pipe(Effect.timeout(Duration.seconds(5)))

        yield* prompt.cancel(chat.id)

        const exit = yield* Fiber.await(sh)
        expect(Exit.isSuccess(exit)).toBe(true)
        if (Exit.isSuccess(exit)) {
          expect(exit.value.info.role).toBe("assistant")
          const tool = completedTool(exit.value.parts)
          if (tool) {
            expect(tool.state.output).toContain("User aborted the command")
          }
        }
      }),
    ),
  { git: true, config: cfg },
  30_000,
)

unix(
  "cancel finalizes interrupted bash tool output through normal truncation",
  () =>
    Effect.gen(function* () {
      const { dir, llm } = yield* useServerConfig(providerCfg)
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const chat = yield* sessions.create({
        title: "Interrupted bash truncation",
        permission: [{ permission: "*", pattern: "*", action: "allow" }],
      })

      yield* prompt.prompt({
        sessionID: chat.id,
        agent: "build",
        noReply: true,
        parts: [{ type: "text", text: "run bash" }],
      })

      yield* llm.tool("bash", {
        command:
          'i=0; while [ "$i" -lt 4000 ]; do printf "xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx %05d\\n" "$i"; i=$((i + 1)); done; printf truncation-ready; sleep 30',
        description: "Print many lines",
        timeout: 30_000,
        workdir: path.resolve(dir),
      })

      const run = yield* prompt.loop({ sessionID: chat.id }).pipe(Effect.forkChild)
      yield* llm.wait(1)
      yield* pollWithTimeout(
        Effect.gen(function* () {
          const msgs = yield* MessageV2.filterCompactedEffect(chat.id)
          const assistant = msgs.findLast((item) => item.info.role === "assistant")
          const tool = assistant ? toolPart(assistant.parts) : undefined
          if (tool?.state.status === "running" && tool.state.metadata?.output.includes("truncation-ready")) return true
        }),
        "timed out waiting for truncated shell output",
      )
      yield* prompt.cancel(chat.id)

      const exit = yield* Fiber.await(run)
      expect(Exit.isSuccess(exit)).toBe(true)
      if (Exit.isFailure(exit)) return

      const tool = completedTool(exit.value.parts)
      if (!tool) return

      expect(tool.state.metadata.truncated).toBe(true)
      expect(typeof tool.state.metadata.outputPath).toBe("string")
      expect(tool.state.output).toMatch(/\.\.\.output truncated\.\.\./)
      expect(tool.state.output).toMatch(/Full output saved to:\s+\S+/)
      expect(tool.state.output).not.toContain("Tool execution aborted")
    }),
  { git: true },
  30_000,
)

unixNoLLMServer(
  "cancel interrupts loop queued behind shell",
  () =>
    Effect.gen(function* () {
      const { prompt, chat } = yield* boot()

      const sh = yield* prompt.shell({ sessionID: chat.id, agent: "build", command: "sleep 30" }).pipe(Effect.forkChild)
      yield* waitForBusy(chat.id)

      const loop = yield* prompt.loop({ sessionID: chat.id }).pipe(Effect.forkChild)
      yield* Effect.sleep(50)

      yield* prompt.cancel(chat.id)

      const exit = yield* Fiber.await(loop)
      expect(Exit.isSuccess(exit)).toBe(true)
      if (Exit.isSuccess(exit)) {
        const tool = completedTool(exit.value.parts)
        expect(tool?.state.output).toContain("User aborted the command")
      }

      yield* Fiber.await(sh)
    }),
  { git: true, config: cfg },
  30_000,
)

unixNoLLMServer(
  "shell rejects when another shell is already running",
  () =>
    withSh(() =>
      Effect.gen(function* () {
        const { prompt, chat } = yield* boot()

        const a = yield* prompt
          .shell({ sessionID: chat.id, agent: "build", command: "sleep 30" })
          .pipe(Effect.forkChild)
        yield* waitForBusy(chat.id)

        const exit = yield* prompt.shell({ sessionID: chat.id, agent: "build", command: "echo hi" }).pipe(Effect.exit)
        expect(Exit.isFailure(exit)).toBe(true)
        if (Exit.isFailure(exit)) {
          expect(Cause.squash(exit.cause)).toBeInstanceOf(Session.BusyError)
        }

        yield* prompt.cancel(chat.id)
        yield* Fiber.await(a)
      }),
    ),
  { git: true, config: cfg },
  30_000,
)

// Abort signal propagation tests for inline tool execution

function hangUntilAborted(tool: { execute: (...args: any[]) => any }) {
  return Effect.gen(function* () {
    const ready = yield* Deferred.make<void>()
    const aborted = yield* Deferred.make<void>()
    const original = tool.execute
    tool.execute = (_args: any, ctx: any) => {
      ctx.abort.addEventListener("abort", () => succeedVoid(aborted), { once: true })
      if (ctx.abort.aborted) succeedVoid(aborted)
      succeedVoid(ready)
      return Effect.callback<never>(() => Effect.sync(() => succeedVoid(aborted)))
    }
    const restore = Effect.addFinalizer(() => Effect.sync(() => void (tool.execute = original)))
    return { ready, aborted, restore }
  })
}

noLLMServer.instance(
  "interrupt propagates abort signal to read tool via file part (text/plain)",
  () =>
    Effect.gen(function* () {
      const { directory: dir } = yield* TestInstance
      const registry = yield* ToolRegistry.Service
      const { read } = yield* registry.named()
      const { ready, restore } = yield* hangUntilAborted(read)
      yield* restore

      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const chat = yield* sessions.create({ title: "Abort Test" })

      const testFile = path.join(dir, "test.txt")
      yield* writeText(testFile, "hello world")

      const fiber = yield* prompt
        .prompt({
          sessionID: chat.id,
          agent: "build",
          parts: [
            { type: "text", text: "read this" },
            { type: "file", url: `file://${testFile}`, filename: "test.txt", mime: "text/plain" },
          ],
        })
        .pipe(Effect.forkChild)

      yield* awaitWithTimeout(Deferred.await(ready), "timed out waiting for read tool to start", "10 seconds")
      yield* prompt.cancel(chat.id)
      yield* Fiber.interrupt(fiber)
      const exit = yield* Fiber.await(fiber)
      expect(Exit.isFailure(exit)).toBe(true)
    }),
  { config: cfg },
  30_000,
)

noLLMServer.instance(
  "interrupt propagates abort signal to read tool via file part (directory)",
  () =>
    Effect.gen(function* () {
      const { directory: dir } = yield* TestInstance
      const registry = yield* ToolRegistry.Service
      const { read } = yield* registry.named()
      const { ready, restore } = yield* hangUntilAborted(read)
      yield* restore

      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const chat = yield* sessions.create({ title: "Abort Test" })

      const fiber = yield* prompt
        .prompt({
          sessionID: chat.id,
          agent: "build",
          parts: [
            { type: "text", text: "read this" },
            { type: "file", url: `file://${dir}`, filename: "dir", mime: "application/x-directory" },
          ],
        })
        .pipe(Effect.forkChild)

      yield* awaitWithTimeout(Deferred.await(ready), "timed out waiting for read tool to start", "10 seconds")
      yield* prompt.cancel(chat.id)
      yield* Fiber.interrupt(fiber)
      const exit = yield* Fiber.await(fiber)
      expect(Exit.isFailure(exit)).toBe(true)
    }),
  { config: cfg },
  30_000,
)

noLLMServer.instance(
  "rejects a direct file attachment outside the instance roots",
  () =>
    Effect.gen(function* () {
      const outside = yield* tmpdirScoped()
      const secret = path.join(outside, "secret.txt")
      yield* writeText(secret, "outside secret")
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const session = yield* sessions.create({})

      const exit = yield* prompt
        .prompt({
          sessionID: session.id,
          agent: "build",
          noReply: true,
          parts: [{ type: "file", mime: "text/plain", url: pathToFileURL(secret).href, filename: "secret.txt" }],
        })
        .pipe(Effect.exit)

      expect(Exit.isFailure(exit)).toBe(true)
      if (Exit.isFailure(exit)) expect(Cause.pretty(exit.cause)).toContain("outside the allowed roots")
    }),
  { config: cfg },
)

noLLMServer.instance(
  "does not resolve an external path extracted from a prompt template",
  () =>
    Effect.gen(function* () {
      const outside = yield* tmpdirScoped()
      const secret = path.join(outside, "secret.txt")
      yield* writeText(secret, "outside secret")
      const prompt = yield* SessionPrompt.Service

      const parts = yield* prompt.resolvePromptParts(`read @${secret}`)

      expect(parts.some((part) => part.type === "file")).toBe(false)
    }),
  { config: cfg },
)

unixNoLLMServer(
  "rejects a file attachment that escapes through a symlink",
  () =>
    Effect.gen(function* () {
      const { directory } = yield* TestInstance
      const outside = yield* tmpdirScoped()
      const secret = path.join(outside, "secret.txt")
      const linked = path.join(directory, "linked-secret.txt")
      yield* writeText(secret, "outside secret")
      yield* Effect.promise(() => symlink(secret, linked))
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const session = yield* sessions.create({})

      const exit = yield* prompt
        .prompt({
          sessionID: session.id,
          agent: "build",
          noReply: true,
          parts: [{ type: "file", mime: "text/plain", url: pathToFileURL(linked).href, filename: "secret.txt" }],
        })
        .pipe(Effect.exit)

      expect(Exit.isFailure(exit)).toBe(true)
      if (Exit.isFailure(exit)) expect(Cause.pretty(exit.cause)).toContain("outside the allowed roots")
    }),
  { config: cfg },
)

noLLMServer.instance(
  "allows an external attachment covered by an explicit external_directory rule",
  () =>
    Effect.gen(function* () {
      const outside = yield* tmpdirScoped()
      const secret = path.join(outside, "secret.txt")
      yield* writeText(secret, "allowed external content")
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const session = yield* sessions.create({
        permission: [{ permission: "external_directory", pattern: path.join(outside, "*"), action: "allow" }],
      })

      const message = yield* prompt.prompt({
        sessionID: session.id,
        agent: "build",
        noReply: true,
        parts: [{ type: "file", mime: "text/plain", url: pathToFileURL(secret).href, filename: "secret.txt" }],
      })

      expect(message.parts.some((part) => part.type === "text" && part.text.includes("allowed external content"))).toBe(
        true,
      )
    }),
  { config: cfg },
)

// Missing file handling

noLLMServer.instance(
  "does not fail the prompt when a file part is missing",
  () =>
    Effect.gen(function* () {
      const { directory: dir } = yield* TestInstance
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const session = yield* sessions.create({})

      const missing = path.join(dir, "does-not-exist.ts")
      const msg = yield* prompt.prompt({
        sessionID: session.id,
        agent: "build",
        noReply: true,
        parts: [
          { type: "text", text: "please review @does-not-exist.ts" },
          {
            type: "file",
            mime: "text/plain",
            url: `file://${missing}`,
            filename: "does-not-exist.ts",
          },
        ],
      })

      if (msg.info.role !== "user") throw new Error("expected user message")
      const hasFailure = msg.parts.some(
        (part) => part.type === "text" && part.synthetic && part.text.includes("Read tool failed to read"),
      )
      expect(hasFailure).toBe(true)

      yield* sessions.remove(session.id)
    }),
  { config: cfg },
)

noLLMServer.instance(
  "keeps stored part order stable when file resolution is async",
  () =>
    Effect.gen(function* () {
      const { directory: dir } = yield* TestInstance
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const session = yield* sessions.create({})

      const missing = path.join(dir, "still-missing.ts")
      const msg = yield* prompt.prompt({
        sessionID: session.id,
        agent: "build",
        noReply: true,
        parts: [
          {
            type: "file",
            mime: "text/plain",
            url: `file://${missing}`,
            filename: "still-missing.ts",
          },
          { type: "text", text: "after-file" },
        ],
      })

      if (msg.info.role !== "user") throw new Error("expected user message")

      const stored = yield* MessageV2.get({
        sessionID: session.id,
        messageID: msg.info.id,
      })
      const text = stored.parts.filter((part) => part.type === "text").map((part) => part.text)

      expect(text[0]?.startsWith("Called the Read tool with the following input:")).toBe(true)
      expect(text[1]?.includes("Read tool failed to read")).toBe(true)
      expect(text[2]).toBe("after-file")

      yield* sessions.remove(session.id)
    }),
  { config: cfg },
)

// Special characters in filenames

noLLMServer.instance(
  "handles filenames with # character",
  () =>
    Effect.gen(function* () {
      const { directory: dir } = yield* TestInstance
      yield* writeText(path.join(dir, "file#name.txt"), "special content\n")

      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const session = yield* sessions.create({})
      const parts = yield* prompt.resolvePromptParts("Read @file#name.txt")
      const fileParts = parts.filter((part) => part.type === "file")

      expect(fileParts.length).toBe(1)
      expect(fileParts[0].filename).toBe("file#name.txt")
      expect(fileParts[0].url).toContain("%23")

      const decodedPath = fileURLToPath(fileParts[0].url)
      expect(decodedPath).toBe(path.join(dir, "file#name.txt"))

      const message = yield* prompt.prompt({
        sessionID: session.id,
        parts,
        noReply: true,
      })
      const stored = yield* MessageV2.get({ sessionID: session.id, messageID: message.info.id })
      const textParts = stored.parts.filter((part) => part.type === "text")
      const hasContent = textParts.some((part) => part.text.includes("special content"))
      expect(hasContent).toBe(true)

      yield* sessions.remove(session.id)
    }),
  { git: true, config: cfg },
)

// Regression: empty assistant turn loop

it.instance("does not loop empty assistant turns for a simple reply", () =>
  Effect.gen(function* () {
    const { llm } = yield* useServerConfig(providerCfg)
    const prompt = yield* SessionPrompt.Service
    const sessions = yield* Session.Service
    const session = yield* sessions.create({ title: "Prompt regression" })

    yield* llm.text("packages/opencode/src/session/processor.ts")

    const result = yield* prompt.prompt({
      sessionID: session.id,
      agent: "build",
      parts: [{ type: "text", text: "Where is SessionProcessor?" }],
    })

    expect(result.info.role).toBe("assistant")
    expect(result.parts.some((part) => part.type === "text" && part.text.includes("processor.ts"))).toBe(true)

    const msgs = yield* sessions.messages({ sessionID: session.id })
    expect(msgs.filter((msg) => msg.info.role === "assistant")).toHaveLength(1)
    expect(yield* llm.calls).toBe(1)
  }),
)

it.instance("a configured analysis command runs its agent in an isolated sub-session", () =>
  Effect.gen(function* () {
    const { llm } = yield* useServerConfig((url) => ({
      ...providerCfg(url),
      agent: { "fixture-diagnosis": { mode: "subagent", hidden: true, prompt: "Analyze the supplied evidence." } },
      command: {
        "fixture-analyze": {
          agent: "fixture-diagnosis",
          subtask: true,
          template: "FIXTURE_ANALYSIS_ARGUMENTS\n$ARGUMENTS",
        },
      },
    }))
    const commands = yield* Command.Service
    const { prompt, sessions, chat } = yield* boot()
    const command = yield* commands.get("fixture-analyze")

    expect(command?.agent).toBe("fixture-diagnosis")
    expect(command?.subtask).toBe(true)

    yield* llm.text("analysis-summary")
    yield* prompt.command({
      sessionID: chat.id,
      command: "fixture-analyze",
      arguments: "analyze crash.log",
      agent: "build",
    })

    // The command creates a subtask part in the parent session...
    const messages = yield* sessions.messages({ sessionID: chat.id })
    expect(messages.some((message) => message.parts.some((part) => part.type === "subtask"))).toBe(true)
    // ...and runs the configured agent in a child session (analysis process isolated
    // from the root session; only the final summary returns).
    const children = yield* sessions.children(chat.id)
    expect(children).toHaveLength(1)
    expect(children[0]?.agent).toBe("fixture-diagnosis")
    // The host forwards configured templates and arguments to the subagent.
    const rendered = JSON.stringify((yield* llm.inputs).at(-1)?.messages)
    expect(rendered).toContain("FIXTURE_ANALYSIS_ARGUMENTS")
    expect(rendered).toContain("analyze crash.log")
    expect(rendered).toContain("analysis-summary")
  }),
)

it.instance(
  "explore command asks the main agent to dispatch a subagent",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig(providerCfg)
      const { prompt, sessions, chat } = yield* boot()

      yield* llm.text("I will dispatch the explorer.")
      const result = yield* prompt.command({
        sessionID: chat.id,
        command: "explore",
        arguments: "find the session parser",
        agent: "build",
      })

      expect(result.info.role).toBe("assistant")
      expect(result.info.agent).toBe("build")
      const messages = yield* sessions.messages({ sessionID: chat.id })
      const user = messages.find((message) => message.info.role === "user")
      expect(user?.parts.some((part) => part.type === "subtask")).toBe(false)
      expect(user?.parts.some((part) => part.type === "text" && part.text === "find the session parser")).toBe(true)
      expect(
        user?.parts.some(
          (part) => part.type === "text" && part.text.includes("call the task tool with subagent: explore"),
        ),
      ).toBe(true)
      expect(yield* sessions.children(chat.id)).toHaveLength(0)
      const rendered = JSON.stringify((yield* llm.inputs).at(-1)?.messages)
      expect(rendered).toContain("find the session parser")
      expect(rendered).toContain("call the task tool with subagent: explore")
    }),
  10_000,
)

it.instance(
  "records aborted errors when prompt is cancelled mid-stream",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig(providerCfg)
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const session = yield* sessions.create({ title: "Prompt cancel regression" })

      yield* llm.hang

      const fiber = yield* prompt
        .prompt({
          sessionID: session.id,
          agent: "build",
          parts: [{ type: "text", text: "Cancel me" }],
        })
        .pipe(Effect.forkChild)

      yield* llm.wait(1)
      yield* prompt.cancel(session.id)

      const exit = yield* Fiber.await(fiber)
      expect(Exit.isSuccess(exit)).toBe(true)
      if (Exit.isSuccess(exit)) {
        expect(exit.value.info.role).toBe("assistant")
        if (exit.value.info.role === "assistant") {
          expect(exit.value.info.error?.name).toBe("MessageAbortedError")
        }
      }

      const msgs = yield* sessions.messages({ sessionID: session.id })
      const last = msgs.findLast((msg) => msg.info.role === "assistant")
      expect(last?.info.role).toBe("assistant")
      if (last?.info.role === "assistant") {
        expect(last.info.error?.name).toBe("MessageAbortedError")
      }
    }),
  3_000,
)

// Agent variant

noLLMServer.instance(
  "applies agent variant only when using agent model",
  () =>
    Effect.gen(function* () {
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const session = yield* sessions.create({})

      const other = yield* prompt.prompt({
        sessionID: session.id,
        agent: "build",
        model: { providerID: ProviderV2.ID.make("opencode"), modelID: ModelV2.ID.make("kimi-k2.5-free") },
        noReply: true,
        parts: [{ type: "text", text: "hello" }],
      })
      if (other.info.role !== "user") throw new Error("expected user message")
      expect(other.info.model.variant).toBeUndefined()

      const match = yield* prompt.prompt({
        sessionID: session.id,
        agent: "build",
        noReply: true,
        parts: [{ type: "text", text: "hello again" }],
      })
      if (match.info.role !== "user") throw new Error("expected user message")
      expect(match.info.model).toEqual({
        providerID: ProviderV2.ID.make("test"),
        modelID: ModelV2.ID.make("test-model"),
        variant: "xhigh",
      })
      expect(match.info.model.variant).toBe("xhigh")

      const override = yield* prompt.prompt({
        sessionID: session.id,
        agent: "build",
        noReply: true,
        variant: "high",
        parts: [{ type: "text", text: "hello third" }],
      })
      if (override.info.role !== "user") throw new Error("expected user message")
      expect(override.info.model.variant).toBe("high")

      yield* sessions.remove(session.id)
    }),
  {
    config: {
      ...cfg,
      provider: {
        ...cfg.provider,
        test: {
          ...cfg.provider.test,
          models: {
            "test-model": {
              ...cfg.provider.test.models["test-model"],
              variants: { xhigh: {}, high: {} },
            },
          },
        },
      },
      agent: {
        build: {
          model: "test/test-model",
          variant: "xhigh",
        },
      },
    },
  },
)

// Agent / command resolution errors

noLLMServer.instance(
  "unknown agent throws typed error",
  () =>
    Effect.gen(function* () {
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const session = yield* sessions.create({})
      const exit = yield* prompt
        .prompt({
          sessionID: session.id,
          agent: "nonexistent-agent-xyz",
          noReply: true,
          parts: [{ type: "text", text: "hello" }],
        })
        .pipe(Effect.exit)

      expect(Exit.isFailure(exit)).toBe(true)
      if (Exit.isFailure(exit)) {
        const err = Cause.squash(exit.cause)
        expect(err).not.toBeInstanceOf(TypeError)
        expect(NamedError.Unknown.isInstance(err)).toBe(true)
        if (NamedError.Unknown.isInstance(err)) {
          expect(err.data.message).toContain('Agent not found: "nonexistent-agent-xyz"')
        }
      }
    }),
  30_000,
)

noLLMServer.instance(
  "unknown agent error includes available agent names",
  () =>
    Effect.gen(function* () {
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const session = yield* sessions.create({})
      const exit = yield* prompt
        .prompt({
          sessionID: session.id,
          agent: "nonexistent-agent-xyz",
          noReply: true,
          parts: [{ type: "text", text: "hello" }],
        })
        .pipe(Effect.exit)

      expect(Exit.isFailure(exit)).toBe(true)
      if (Exit.isFailure(exit)) {
        const err = Cause.squash(exit.cause)
        expect(NamedError.Unknown.isInstance(err)).toBe(true)
        if (NamedError.Unknown.isInstance(err)) {
          expect(err.data.message).toContain("build")
        }
      }
    }),
  30_000,
)

noLLMServer.instance(
  "unknown command throws typed error with available names",
  () =>
    Effect.gen(function* () {
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const session = yield* sessions.create({})
      const exit = yield* prompt
        .command({
          sessionID: session.id,
          command: "nonexistent-command-xyz",
          arguments: "",
        })
        .pipe(Effect.exit)

      expect(Exit.isFailure(exit)).toBe(true)
      if (Exit.isFailure(exit)) {
        const err = Cause.squash(exit.cause)
        expect(err).not.toBeInstanceOf(TypeError)
        expect(NamedError.Unknown.isInstance(err)).toBe(true)
        if (NamedError.Unknown.isInstance(err)) {
          expect(err.data.message).toContain('Command not found: "nonexistent-command-xyz"')
          expect(err.data.message).toContain("init")
        }
      }
    }),
  30_000,
)

noLLMServer.instance(
  "cancel defers background task results into the next user prompt",
  () =>
    Effect.gen(function* () {
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const chat = yield* sessions.create({})

      yield* prompt.cancel(chat.id)
      yield* prompt.deliverBackground({
        sessionID: chat.id,
        agent: "build",
        text: '<task id="ses_child" state="cancelled">The background task was cancelled and produced no result.</task>',
      })

      expect((yield* sessions.messages({ sessionID: chat.id }).pipe(Effect.orDie)).length).toBe(0)

      const msg = yield* prompt.prompt({
        sessionID: chat.id,
        agent: "build",
        noReply: true,
        parts: [{ type: "text", text: "what changed?" }],
      })

      if (msg.info.role !== "user") throw new Error("expected user message")
      const texts = msg.parts.filter((p) => p.type === "text").map((p) => p.text)
      expect(texts).toContain("what changed?")
      expect(texts.some((t) => t.includes("The background task was cancelled"))).toBe(true)

      yield* sessions.remove(chat.id)
    }),
  { config: cfg },
)

it.instance("deliverBackground wakes the session immediately when it was not cancelled", () =>
  Effect.gen(function* () {
    const { llm } = yield* useServerConfig(providerCfg)
    const prompt = yield* SessionPrompt.Service
    const sessions = yield* Session.Service
    const chat = yield* sessions.create({
      title: "Pinned",
      permission: [{ permission: "*", pattern: "*", action: "allow" }],
    })
    yield* llm.text("world")

    yield* prompt.deliverBackground({
      sessionID: chat.id,
      agent: "build",
      text: '<task id="ses_child" state="completed">background done</task>',
    })

    yield* llm.wait(1)
    yield* pollWithTimeout(
      Effect.gen(function* () {
        const msgs = yield* sessions.messages({ sessionID: chat.id }).pipe(Effect.orDie)
        return msgs.some(
          (m) => m.info.role === "assistant" && m.parts.some((p) => p.type === "text" && p.text.includes("world")),
        )
          ? (true as const)
          : undefined
      }),
      "background delivery never woke the session",
    )

    const msgs = yield* sessions.messages({ sessionID: chat.id }).pipe(Effect.orDie)
    const user = msgs.find((m) => m.info.role === "user")
    expect(user?.parts.some((p) => p.type === "text" && p.text.includes("background done"))).toBe(true)

    yield* sessions.remove(chat.id)
  }),
)

describe("formatReloadSkillsSummary", () => {
  bunIt("formats added and removed counts", () => {
    expect(SessionPrompt.formatReloadSkillsSummary({ total: 5, added: ["a", "b"], removed: ["c"] })).toBe(
      "已重载 skills：共 5 个（新增 2: a, b；移除 1: c）",
    )
    expect(SessionPrompt.formatReloadSkillsSummary({ total: 5, added: ["a"], removed: [] })).toBe(
      "已重载 skills：共 5 个（新增 1: a）",
    )
    expect(SessionPrompt.formatReloadSkillsSummary({ total: 5, added: [], removed: ["c"] })).toBe(
      "已重载 skills：共 5 个（移除 1: c）",
    )
    expect(SessionPrompt.formatReloadSkillsSummary({ total: 5, added: [], removed: [] })).toBe(
      "已重载 skills：共 5 个（无变化）",
    )
  })
})

it.instance(
  "/reload-skills echoes a summary without invoking the model",
  () =>
    Effect.gen(function* () {
      const { llm } = yield* useServerConfig((url) => ({ ...providerCfg(url) }))
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const session = yield* sessions.create({ title: "Reload skills" })

      const result = yield* prompt.command({
        sessionID: session.id,
        command: "reload-skills",
        arguments: "",
      })

      expect(result.info.role).toBe("user")
      expect(
        result.parts.some((part) => part.type === "text" && part.text.includes("已重载 skills")),
      ).toBe(true)
      expect(yield* llm.calls).toBe(0)
    }),
  30_000,
)

// Provider/model/skill config changes refresh the instance's config-derived
// caches instead of disposing it: an in-flight provider turn must survive the
// refresh (the old dispose path cancelled it via the run-state finalizer).
it.instance("provider config changes mid-turn do not interrupt the in-flight prompt", () =>
  Effect.gen(function* () {
    const { dir, llm } = yield* useServerConfig(providerCfg)
    const config = yield* Config.Service
    const prompt = yield* SessionPrompt.Service
    const sessions = yield* Session.Service
    yield* config.get()
    const chat = yield* sessions.create({ title: "Refresh in flight" })

    const gate = defer<string>()
    yield* llm.hold("held reply", gate.promise)
    const turn = yield* prompt
      .prompt({
        sessionID: chat.id,
        agent: "build",
        parts: [{ type: "text", text: "say hi" }],
      })
      .pipe(Effect.forkScoped)
    // The provider turn is in flight, parked mid-stream on the gate.
    yield* llm.wait(1)

    // Config change + selective refresh while the turn runs: only the
    // config-derived caches drop and rebuild; the runner must survive.
    yield* writeConfig(dir, { ...providerCfg(llm.url), username: "refreshed-user" })
    yield* Effect.promise(() => refreshConfigInstance(dir))
    expect((yield* config.get()).username).toBe("refreshed-user")

    gate.resolve("release")
    const result = yield* Fiber.join(turn)
    expect(result.info.role === "assistant" && result.info.error).toBeUndefined()
    expect(yield* llm.calls).toBe(1)
  }),
  30_000,
)

// Deleting the in-use model fails the loop at the next step boundary (the
// in-flight step already resolved its model). That failure must become durable:
// without a persisted terminal message every rebuild shows the turn as
// normally completed and the IDE loses the error card after a reload.
it.instance("a mid-turn model deletion persists a terminal error message for the turn", () =>
  Effect.gen(function* () {
    const { dir, llm } = yield* useServerConfig(providerCfg)
    const prompt = yield* SessionPrompt.Service
    const sessions = yield* Session.Service
    const session = yield* sessions.create({
      title: "Model deleted mid-turn",
      permission: [{ permission: "*", pattern: "*", action: "allow" }],
    })
    const file = path.join(dir, "probe.txt")
    yield* writeText(file, "probe")

    // Step 1 streams a tool call parked on the gate, so the deletion lands
    // between step 1 (model already resolved) and step 2 (getModel re-reads
    // the refreshed provider state).
    const gate = defer<string>()
    yield* llm.push(reply().tool("glob", { pattern: "**/*.txt" }).wait(gate.promise))
    const turn = yield* prompt
      .prompt({
        sessionID: session.id,
        agent: "build",
        parts: [{ type: "text", text: "find text files" }],
      })
      .pipe(Effect.forkScoped)
    yield* llm.wait(1)

    const withoutModel = providerCfg(llm.url)
    yield* writeConfig(dir, {
      ...withoutModel,
      provider: { test: { ...withoutModel.provider.test, models: {} } },
    })
    yield* Effect.promise(() => refreshConfigInstance(dir))

    gate.resolve("release")
    const exit = yield* Fiber.join(turn).pipe(Effect.exit)
    expect(Exit.isFailure(exit)).toBe(true)
    expect(yield* llm.calls).toBe(1)

    const failed = yield* pollWithTimeout(
      Effect.gen(function* () {
        const msgs = yield* MessageV2.filterCompactedEffect(session.id)
        return msgs.find((msg) => msg.info.role === "assistant" && msg.info.error)
      }),
      "expected a persisted terminal error message for the deleted-model turn",
    )
    const msgs = yield* MessageV2.filterCompactedEffect(session.id)
    const user = msgs.find((msg) => msg.info.role === "user")
    if (failed.info.role !== "assistant" || user === undefined) return
    expect(failed.info.parentID).toBe(user.info.id)
    expect(failed.info.modelID).toBe(ref.modelID)
    expect(failed.info.providerID).toBe(ref.providerID)
    // The durable turn carries the structured error, so replay and async
    // clients get the wire shape the SDK declares.
    expect(failed.info.error).toMatchObject({
      name: "ProviderModelNotFoundError",
      data: { providerID: ref.providerID, modelID: ref.modelID },
    })
    expect(failed.info.time.completed).toBeDefined()
  }),
  30_000,
)

// The subtask's own model resolution (task.model) dies before the subtask's
// assistant message exists — the same step-boundary shape as the main loop's
// getModel, one branch later. That failure must become durable too, or every
// rebuild shows the turn as normally completed and the IDE loses the card.
it.instance(
  "a subtask model deletion persists a terminal error message for the turn",
  () =>
    Effect.gen(function* () {
      const subtaskModel = ModelV2.ID.make("subtask-model")
      const { dir, llm } = yield* useServerConfig((url) => {
        const base = providerCfg(url)
        return {
          ...base,
          provider: {
            ...base.provider,
            test: {
              ...base.provider.test,
              models: {
                ...base.provider.test.models,
                "subtask-model": {
                  ...base.provider.test.models["test-model"]!,
                  id: "subtask-model",
                  name: "Subtask Model",
                },
              },
            },
          },
        }
      })
      const prompt = yield* SessionPrompt.Service
      const sessions = yield* Session.Service
      const chat = yield* sessions.create({ title: "Subtask model deleted" })

      // Only the subtask's model entry is removed; the turn's own model stays
      // valid, so the loop reaches the subtask resolution and dies there.
      const msg = yield* user(chat.id, "inspect the cache key path")
      yield* addSubtask(chat.id, msg.id, { providerID: ref.providerID, modelID: subtaskModel })
      yield* writeConfig(dir, providerCfg(llm.url))
      yield* Effect.promise(() => refreshConfigInstance(dir))

      const exit = yield* prompt.loop({ sessionID: chat.id }).pipe(Effect.exit)
      expect(Exit.isFailure(exit)).toBe(true)

      const failed = yield* pollWithTimeout(
        Effect.gen(function* () {
          const msgs = yield* MessageV2.filterCompactedEffect(chat.id)
          return msgs.find((item) => item.info.role === "assistant" && item.info.error)
        }),
        "expected a persisted terminal error message for the deleted subtask model",
      )
      if (failed.info.role !== "assistant") return
      expect(failed.info.parentID).toBe(msg.id)
      expect(failed.info.providerID).toBe(ref.providerID)
      expect(failed.info.modelID).toBe(subtaskModel)
      expect(failed.info.agent).toBe("general")
      expect(failed.info.error).toMatchObject({
        name: "ProviderModelNotFoundError",
        data: { providerID: ref.providerID, modelID: subtaskModel },
      })
      expect(failed.info.time.completed).toBeDefined()
    }),
  30_000,
)
