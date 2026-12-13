import { describe, expect, it } from "bun:test"
import type { AgentSideConnection } from "@agentclientprotocol/sdk"
import type {
  Event,
  EventSessionError,
  Message,
  OpencodeClient,
  Part,
  SessionMessageResponse,
  ToolPart,
} from "@opencode-ai/sdk/v2"
import { Effect, ManagedRuntime } from "effect"
import { ACPEvent } from "@/acp/event"
import * as ACPService from "@/acp/service"
import { Directory } from "@/acp/directory"
import { ACPSession } from "@/acp/session"
import { UsageService } from "@/acp/usage"

type SessionUpdateParams = Parameters<AgentSideConnection["sessionUpdate"]>[0]
type ToolSessionUpdateParams = SessionUpdateParams & {
  update: Extract<SessionUpdateParams["update"], { sessionUpdate: "tool_call" | "tool_call_update" }>
}
type GlobalEventEnvelope = {
  payload?: Event
}
type DeltaPartType = Extract<Part, { type: "text" | "reasoning" }>["type"]

const pollUntil = async (
  check: () => boolean | Promise<boolean>,
  message: string,
  opts?: { timeoutMs?: number; intervalMs?: number },
) => {
  const started = Date.now()
  while (true) {
    if (await check()) return
    if (Date.now() - started > (opts?.timeoutMs ?? 2000)) throw new Error(message)
    await new Promise((resolve) => setTimeout(resolve, opts?.intervalMs ?? 5))
  }
}

function makeSessionService() {
  return ManagedRuntime.make(ACPSession.defaultLayer).runSync(
    ACPSession.Service.use((service) => Effect.succeed(service)),
  )
}

function createEventStream() {
  const queue: GlobalEventEnvelope[] = []
  const waiters: Array<(value: GlobalEventEnvelope | undefined) => void> = []
  const state = { closed: false }

  const push = (event: GlobalEventEnvelope) => {
    const waiter = waiters.shift()
    if (waiter) {
      waiter(event)
      return
    }
    queue.push(event)
  }

  const close = () => {
    state.closed = true
    for (const waiter of waiters.splice(0)) {
      waiter(undefined)
    }
  }

  const stream = async function* (signal?: AbortSignal) {
    while (true) {
      if (signal?.aborted) return
      const next = queue.shift()
      if (next) {
        yield next
        continue
      }
      if (state.closed) return
      const value = await new Promise<GlobalEventEnvelope | undefined>((resolve) => {
        waiters.push(resolve)
        signal?.addEventListener("abort", () => resolve(undefined), { once: true })
      })
      if (!value) return
      yield value
    }
  }

  return { push, close, stream }
}

function createHarness(messages: Record<string, SessionMessageResponse> = {}) {
  const updates: SessionUpdateParams[] = []
  const calls = {
    eventSubscribe: 0,
    message: 0,
  }
  const events = createEventStream()
  const sdk = {
    global: {
      event: (options?: { signal?: AbortSignal }) => {
        calls.eventSubscribe++
        return Promise.resolve({ stream: events.stream(options?.signal) })
      },
    },
    session: {
      message: (input: { messageID: string }) => {
        calls.message++
        return Promise.resolve({ data: messages[input.messageID] })
      },
      get: () => Promise.resolve({ data: { id: "ses_loaded" } }),
      messages: () => Promise.resolve({ data: [] }),
    },
  } as unknown as OpencodeClient
  const connection = {
    sessionUpdate: (params: SessionUpdateParams) => {
      updates.push(params)
      return Promise.resolve()
    },
    unstable_createElicitation: () => Promise.resolve({ action: "decline" }),
  } satisfies Pick<AgentSideConnection, "sessionUpdate" | "unstable_createElicitation">
  const session = makeSessionService()
  const usagePushes: Array<{
    sessionID: string
    directory: string
    message: UsageService.AssistantMessage
  }> = []
  const usage = UsageService.Service.of({
    buildUsage: UsageService.buildUsage,
    latestAssistantMessage: UsageService.latestAssistantMessage,
    totalSessionCost: UsageService.totalSessionCost,
    contextLimit: () => Effect.succeed(128000),
    sendUpdate: () => Effect.void,
    sendFromAssistantMessage: (input) =>
      Effect.sync(() => {
        usagePushes.push({ sessionID: input.sessionID, directory: input.directory, message: input.message })
      }),
  })
  const subscription = new ACPEvent.Subscription({ sdk, connection, session, usage })

  return { calls, connection, events, sdk, session, subscription, updates, usagePushes }
}

function textDelta(sessionID: string, messageID: string, partID: string, delta: string): Event {
  return {
    id: `evt_${sessionID}_${messageID}_${partID}_${delta}`,
    type: "message.part.delta",
    properties: {
      sessionID,
      messageID,
      partID,
      field: "text",
      delta,
    },
  }
}

function sessionError(
  sessionID: string,
  id: string,
  error: NonNullable<EventSessionError["properties"]["error"]>,
): Event {
  return { id, type: "session.error", properties: { sessionID, error } }
}

// Minimal assistant-message envelope for message.updated; overrides patch the
// fields a test cares about (tokens, time.completed, role). The cast stands in
// for the full assistant Message shape, which the handler never reads beyond
// role/time/tokens/provider/model ids.
function assistantMessageUpdated(sessionID: string, id: string, overrides: Record<string, unknown> = {}): Event {
  return {
    id: `evt_${id}`,
    type: "message.updated",
    properties: {
      sessionID,
      info: {
        id,
        sessionID,
        role: "assistant",
        providerID: "deveco",
        modelID: "GLM-5.3",
        tokens: { input: 0, output: 0, reasoning: 0, cache: { read: 0, write: 0 } },
        time: { created: Date.now(), completed: Date.now() },
        ...overrides,
      },
    },
  } as Event
}

function userMessageUpdated(sessionID: string, id: string): Event {
  return {
    id: `evt_${id}`,
    type: "message.updated",
    properties: {
      sessionID,
      info: {
        id,
        sessionID,
        role: "user",
      },
    },
  } as Event
}

function partUpdated(sessionID: string, messageID: string, partID: string, type: DeltaPartType): Event {
  return {
    id: `evt_${sessionID}_${messageID}_${partID}`,
    type: "message.part.updated",
    properties: {
      sessionID,
      time: Date.now(),
      part:
        type === "text"
          ? {
              id: partID,
              sessionID,
              messageID,
              type: "text",
              text: "",
            }
          : {
              id: partID,
              sessionID,
              messageID,
              type: "reasoning",
              text: "",
              time: { start: Date.now() },
            },
    },
  }
}

function toolUpdated(part: ToolPart): Event {
  return {
    id: `evt_${part.sessionID}_${part.messageID}_${part.id}_${part.state.status}`,
    type: "message.part.updated",
    properties: {
      sessionID: part.sessionID,
      time: Date.now(),
      part,
    },
  }
}

function assistantMessage(sessionID: string, messageID: string, partID: string, type: DeltaPartType) {
  return {
    info: {
      id: messageID,
      sessionID,
      role: "assistant",
      time: { created: Date.now() },
      parentID: "msg_parent",
      modelID: "model",
      providerID: "provider",
      mode: "build",
      agent: "build",
      path: { cwd: "/workspace", root: "/workspace" },
      cost: 0,
      tokens: { input: 0, output: 0, reasoning: 0, cache: { read: 0, write: 0 } },
    },
    parts: [
      type === "text"
        ? {
            id: partID,
            sessionID,
            messageID,
            type: "text",
            text: "",
          }
        : {
            id: partID,
            sessionID,
            messageID,
            type: "reasoning",
            text: "",
            time: { start: Date.now() },
          },
    ],
  } satisfies SessionMessageResponse
}

function assistantToolMessage(part: ToolPart) {
  return {
    info: {
      id: part.messageID,
      sessionID: part.sessionID,
      role: "assistant",
      time: { created: Date.now() },
      parentID: "msg_parent",
      modelID: "model",
      providerID: "provider",
      mode: "build",
      agent: "build",
      path: { cwd: "/workspace", root: "/workspace" },
      cost: 0,
      tokens: { input: 0, output: 0, reasoning: 0, cache: { read: 0, write: 0 } },
    },
    parts: [part],
  } satisfies SessionMessageResponse
}

function runningTool(
  sessionID: string,
  callID: string,
  output?: string,
  input: Record<string, unknown> = { cmd: "printf hello" },
) {
  return {
    id: `part_${callID}`,
    sessionID,
    messageID: `msg_${callID}`,
    type: "tool",
    callID,
    tool: "bash",
    state: {
      status: "running",
      input,
      title: "bash",
      ...(output !== undefined ? { metadata: { output } } : {}),
      time: { start: Date.now() },
    },
  } satisfies ToolPart
}

function completedTool(
  sessionID: string,
  callID: string,
  output = "done",
  attachments: Extract<ToolPart["state"], { status: "completed" }>["attachments"] = [],
  options: {
    readonly tool?: string
    readonly input?: Record<string, unknown>
    readonly metadata?: Record<string, unknown>
  } = {},
) {
  return {
    id: `part_${callID}`,
    sessionID,
    messageID: `msg_${callID}`,
    type: "tool",
    callID,
    tool: options.tool ?? "bash",
    state: {
      status: "completed",
      input: options.input ?? { cmd: "printf done" },
      output,
      title: "bash",
      metadata: options.metadata ?? { exit: 0 },
      time: { start: Date.now() - 1, end: Date.now() },
      ...(attachments.length ? { attachments } : {}),
    },
  } satisfies ToolPart
}

function errorTool(sessionID: string, callID: string, tool = "bash") {
  return {
    id: `part_${callID}`,
    sessionID,
    messageID: `msg_${callID}`,
    type: "tool",
    callID,
    tool,
    state: {
      status: "error",
      input: { cmd: "exit 1" },
      error: "failed hard",
      metadata: { exit: 1 },
      time: { start: Date.now() - 1, end: Date.now() },
    },
  } satisfies ToolPart
}

function toolUpdates(updates: SessionUpdateParams[]) {
  return updates.filter((item): item is ToolSessionUpdateParams => {
    return item.update.sessionUpdate === "tool_call" || item.update.sessionUpdate === "tool_call_update"
  })
}

async function createKnownSession(
  session: ACPSession.Interface,
  sessionId: string,
  part: { messageId: string; partId: string; partType: Part["type"]; role?: Message["role"] },
) {
  await Effect.runPromise(session.create({ id: sessionId, cwd: "/workspace" }))
  await Effect.runPromise(
    session.recordPartMetadata({
      sessionId,
      messageId: part.messageId,
      partId: part.partId,
      partType: part.partType,
      role: part.role ?? "assistant",
    }),
  )
}

describe("acp event routing", () => {
  it("routes message.part.delta by sessionID without cross-session pollution", async () => {
    const harness = createHarness()
    await createKnownSession(harness.session, "ses_a", { messageId: "msg_a", partId: "part_a", partType: "text" })
    await createKnownSession(harness.session, "ses_b", { messageId: "msg_b", partId: "part_b", partType: "text" })

    await harness.subscription.handle(textDelta("ses_b", "msg_b", "part_b", "hello"))

    expect(harness.updates.map((update) => update.sessionId)).toEqual(["ses_b"])
    expect(harness.updates[0]?.update.sessionUpdate).toBe("agent_message_chunk")
  })

  it("emits admission only for the exact client edit message id", async () => {
    const harness = createHarness()
    await Effect.runPromise(harness.session.create({ id: "ses_edit", cwd: "/workspace" }))

    harness.subscription.expectAdmission("ses_edit", "msg_edit_client")
    // A background or unrelated user prompt must not satisfy the edit admission.
    await harness.subscription.handle(userMessageUpdated("ses_edit", "msg_server_allocated"))
    expect(harness.updates).toHaveLength(0)

    await harness.subscription.handle(userMessageUpdated("ses_edit", "msg_edit_client"))

    expect(harness.updates).toEqual([
      {
        sessionId: "ses_edit",
        update: {
          sessionUpdate: "session_info_update",
          _meta: { deveco: { admission: "msg_edit_client" } },
        },
      },
    ])

    await harness.subscription.handle(userMessageUpdated("ses_edit", "msg_other"))
    expect(harness.updates).toHaveLength(1)

    harness.subscription.expectAdmission("ses_edit", "msg_cleared")
    harness.subscription.clearAdmission("ses_edit", "msg_cleared")
    await harness.subscription.handle(userMessageUpdated("ses_edit", "msg_cleared"))
    expect(harness.updates).toHaveLength(1)
  })

  it("pushes a per-step usage update when an assistant message completes", async () => {
    const harness = createHarness()
    await Effect.runPromise(harness.session.create({ id: "ses_usage", cwd: "/workspace" }))

    await harness.subscription.handle(
      assistantMessageUpdated("ses_usage", "msg_step1", {
        tokens: { input: 100, output: 5, reasoning: 0, cache: { read: 41000, write: 0 } },
      }),
    )

    expect(harness.usagePushes).toHaveLength(1)
    expect(harness.usagePushes[0]?.sessionID).toBe("ses_usage")
    expect(harness.usagePushes[0]?.directory).toBe("/workspace")
    expect(harness.usagePushes[0]?.message.modelID).toBe("GLM-5.3")
    expect(harness.usagePushes[0]?.message.tokens.cache.read).toBe(41000)
  })

  it("skips usage pushes for incomplete, zero-token, user, and unregistered-session messages", async () => {
    const harness = createHarness()
    await Effect.runPromise(harness.session.create({ id: "ses_usage", cwd: "/workspace" }))
    const tokens = { input: 10, output: 1, reasoning: 0, cache: { read: 10, write: 0 } }

    // still streaming: no time.completed yet
    await harness.subscription.handle(assistantMessageUpdated("ses_usage", "msg_live", { time: { created: Date.now() } }))
    // completed but empty (abandoned placeholder step)
    await harness.subscription.handle(assistantMessageUpdated("ses_usage", "msg_zero"))
    // user messages never drive the ring
    await harness.subscription.handle(assistantMessageUpdated("ses_usage", "msg_user", { role: "user", tokens }))
    // task subagent session (not ACP-registered): its tokens stay off the parent's ring
    await harness.subscription.handle(assistantMessageUpdated("ses_ghost", "msg_sub", { tokens }))

    expect(harness.usagePushes).toHaveLength(0)
  })

  it("dedupes a repeated completion for the same message and tokens", async () => {
    const harness = createHarness()
    await Effect.runPromise(harness.session.create({ id: "ses_usage", cwd: "/workspace" }))
    const event = assistantMessageUpdated("ses_usage", "msg_step1", {
      tokens: { input: 0, output: 3, reasoning: 0, cache: { read: 22000, write: 0 } },
    })

    await harness.subscription.handle(event)
    await harness.subscription.handle({ ...event, id: "evt_repeat" })

    expect(harness.usagePushes).toHaveLength(1)
  })

  it("drops a step completion that lands inside the rate-limit interval", async () => {
    const harness = createHarness()
    await Effect.runPromise(harness.session.create({ id: "ses_usage", cwd: "/workspace" }))

    await harness.subscription.handle(
      assistantMessageUpdated("ses_usage", "msg_step1", {
        tokens: { input: 100, output: 5, reasoning: 0, cache: { read: 0, write: 0 } },
      }),
    )
    // A different message completing inside the 1.5s floor is dropped, so a
    // burst of fast steps can push at most one update per interval; the
    // end-of-turn sendUpdate is the authoritative catch-up.
    await harness.subscription.handle(
      assistantMessageUpdated("ses_usage", "msg_step2", {
        tokens: { input: 200, output: 5, reasoning: 0, cache: { read: 0, write: 0 } },
      }),
    )

    expect(harness.usagePushes).toHaveLength(1)
    expect(harness.usagePushes[0]?.message.tokens.input).toBe(100)
  })

  it("forwards a session error as an agent chunk so the turn is not silently empty", async () => {
    const harness = createHarness()
    await createKnownSession(harness.session, "ses_a", { messageId: "msg_a", partId: "part_a", partType: "text" })

    await harness.subscription.handle(
      sessionError("ses_a", "evt_1", { name: "UnknownError", data: { message: "model unavailable" } }),
    )

    expect(harness.updates).toHaveLength(1)
    expect(harness.updates[0]?.sessionId).toBe("ses_a")
    expect(harness.updates[0]?.update).toEqual({
      sessionUpdate: "agent_message_chunk",
      messageId: "error-evt_1",
      content: { type: "text", text: "model unavailable" },
      _meta: { error: { name: "UnknownError" } },
    })
  })

  it("carries the gateway error type and status for terminal classification", async () => {
    const harness = createHarness()
    await createKnownSession(harness.session, "ses_a", { messageId: "msg_a", partId: "part_a", partType: "text" })

    await harness.subscription.handle(
      sessionError("ses_a", "evt_2", {
        name: "APIError",
        data: {
          message: "quota exceeded",
          statusCode: 403,
          isRetryable: false,
          responseBody: JSON.stringify({ error: { type: "QuotaExhausted", message: "quota exceeded" } }),
        },
      }),
    )

    expect(harness.updates[0]?.update).toEqual({
      sessionUpdate: "agent_message_chunk",
      messageId: "error-evt_2",
      content: { type: "text", text: "quota exceeded" },
      _meta: { error: { name: "APIError", type: "QuotaExhausted", statusCode: 403 } },
    })
  })

  it("normalizes a gateway credit code onto the structured type name", async () => {
    for (const [code, eventId] of [
      ["insufficient_credit", "evt_code_insufficient"],
      ["CreditExhausted", "evt_code_exhausted"],
    ] as const) {
      const harness = createHarness()
      await createKnownSession(harness.session, "ses_a", { messageId: "msg_a", partId: "part_a", partType: "text" })

      await harness.subscription.handle(
        sessionError("ses_a", eventId, {
          name: "APIError",
          data: {
            message: "积分已耗尽",
            statusCode: 403,
            isRetryable: false,
            responseBody: JSON.stringify({ error: { code } }),
          },
        }),
      )

      // The gateway reports exhaustion through `error.code` on some routes; the
      // client must see the normalized type it matches its credit card on.
      expect(harness.updates[0]?.update).toEqual({
        sessionUpdate: "agent_message_chunk",
        messageId: `error-${eventId}`,
        content: { type: "text", text: "积分已耗尽" },
        _meta: { error: { name: "APIError", type: "CreditInsufficient", statusCode: 403 } },
      })
    }
  })

  it("classifies FreeUsageLimitError and GoUsageLimitError from responseBody substrings", async () => {
    const harness = createHarness()
    await createKnownSession(harness.session, "ses_a", { messageId: "msg_a", partId: "part_a", partType: "text" })

    await harness.subscription.handle(
      sessionError("ses_a", "evt_free", {
        name: "APIError",
        data: {
          message: "free tier limit",
          statusCode: 403,
          isRetryable: false,
          responseBody: JSON.stringify({ error: { type: "FreeUsageLimitError", message: "free tier limit" } }),
        },
      }),
    )

    expect(harness.updates[0]?.update).toEqual({
      sessionUpdate: "agent_message_chunk",
      messageId: "error-evt_free",
      content: { type: "text", text: "free tier limit" },
      _meta: { error: { name: "APIError", type: "FreeUsageLimitError", statusCode: 403 } },
    })
  })

  it("skips aborted turns and unregistered subagent sessions for session errors", async () => {
    const harness = createHarness()
    await createKnownSession(harness.session, "ses_a", { messageId: "msg_a", partId: "part_a", partType: "text" })

    await harness.subscription.handle(
      sessionError("ses_a", "evt_1", { name: "MessageAbortedError", data: { message: "aborted" } }),
    )
    await harness.subscription.handle(
      sessionError("ses_child", "evt_2", { name: "UnknownError", data: { message: "subagent blew up" } }),
    )

    expect(harness.updates).toHaveLength(0)
  })

  it("skips transient ContextOverflowError in the live path (auto-compaction will retry)", async () => {
    const harness = createHarness()
    await createKnownSession(harness.session, "ses_a", { messageId: "msg_a", partId: "part_a", partType: "text" })

    await harness.subscription.handle(
      sessionError("ses_a", "evt_ctx", { name: "ContextOverflowError", data: { message: "context length exceeded" } }),
    )

    expect(harness.updates).toHaveLength(0)
  })

  it("replays a persisted turn error so a reconnected client still sees the failure text", async () => {
    const harness = createHarness()
    await createKnownSession(harness.session, "ses_a", { messageId: "msg_a", partId: "part_a", partType: "text" })

    const failed = {
      info: {
        id: "msg_err",
        sessionID: "ses_a",
        role: "assistant",
        time: { created: Date.now() },
        parentID: "msg_parent",
        modelID: "model",
        providerID: "provider",
        mode: "build",
        agent: "build",
        path: { cwd: "/workspace", root: "/workspace" },
        cost: 0,
        tokens: { input: 0, output: 0, reasoning: 0, cache: { read: 0, write: 0 } },
        error: {
          name: "APIError",
          data: {
            message: "quota exceeded",
            statusCode: 403,
            isRetryable: false,
            responseBody: JSON.stringify({ error: { type: "QuotaExhausted", message: "quota exceeded" } }),
          },
        },
      },
      parts: [],
    } satisfies SessionMessageResponse

    await harness.subscription.replayMessage(failed)

    expect(harness.updates).toHaveLength(1)
    expect(harness.updates[0]?.sessionId).toBe("ses_a")
    expect(harness.updates[0]?.update).toEqual({
      sessionUpdate: "agent_message_chunk",
      messageId: "msg_err",
      content: { type: "text", text: "quota exceeded" },
      _meta: { error: { name: "APIError", type: "QuotaExhausted", statusCode: 403 } },
    })
  })

  it("does not replay aborted turns or clean assistant messages as errors", async () => {
    const harness = createHarness()
    await createKnownSession(harness.session, "ses_a", { messageId: "msg_a", partId: "part_a", partType: "text" })

    const base = {
      id: "msg_x",
      sessionID: "ses_a",
      role: "assistant" as const,
      time: { created: Date.now() },
      parentID: "msg_parent",
      modelID: "model",
      providerID: "provider",
      mode: "build",
      agent: "build",
      path: { cwd: "/workspace", root: "/workspace" },
      cost: 0,
      tokens: { input: 0, output: 0, reasoning: 0, cache: { read: 0, write: 0 } },
    }
    const aborted = {
      info: { ...base, id: "msg_abort", error: { name: "MessageAbortedError", data: { message: "aborted" } } },
      parts: [],
    } satisfies SessionMessageResponse
    const clean = { info: { ...base, id: "msg_ok" }, parts: [] } satisfies SessionMessageResponse

    await harness.subscription.replayMessage(aborted)
    await harness.subscription.replayMessage(clean)

    expect(harness.updates).toHaveLength(0)
  })

  it("keeps interleaved sessions isolated for text and reasoning deltas", async () => {
    const harness = createHarness()
    await createKnownSession(harness.session, "ses_a", { messageId: "msg_a", partId: "part_a", partType: "text" })
    await createKnownSession(harness.session, "ses_b", {
      messageId: "msg_b",
      partId: "part_b",
      partType: "reasoning",
    })

    await harness.subscription.handle(textDelta("ses_a", "msg_a", "part_a", "A1"))
    await harness.subscription.handle(textDelta("ses_b", "msg_b", "part_b", "B1"))
    await harness.subscription.handle(textDelta("ses_a", "msg_a", "part_a", "A2"))
    await harness.subscription.handle(textDelta("ses_b", "msg_b", "part_b", "B2"))

    expect(
      harness.updates.filter((update) => update.sessionId === "ses_a").map((update) => update.update.sessionUpdate),
    ).toEqual(["agent_message_chunk", "agent_message_chunk"])
    expect(
      harness.updates.filter((update) => update.sessionId === "ses_b").map((update) => update.update.sessionUpdate),
    ).toEqual(["agent_thought_chunk", "agent_thought_chunk"])
  })

  it("does not create extra subscriptions on repeated loadSession", async () => {
    const harness = createHarness()
    let subscription: ACPEvent.Subscription | undefined
    const service = ACPService.make({
      sdk: harness.sdk,
      connection: harness.connection,
      directory: {
        get: () =>
          Effect.succeed(
            Directory.build({
              directory: "/workspace",
              providers: {},
              modes: [],
              defaultModeID: "build",
              commands: [],
            }),
          ),
        refresh: () =>
          Effect.succeed(
            Directory.build({
              directory: "/workspace",
              providers: {},
              modes: [],
              defaultModeID: "build",
              commands: [],
            }),
          ),
        variants: Directory.variants,
        invalidate: () => Effect.void,
      },
      session: harness.session,
      eventSubscription: (started) => {
        subscription = started
      },
    })

    await pollUntil(() => harness.calls.eventSubscribe === 1, "event subscription did not start")
    await Effect.runPromise(service.loadSession({ cwd: "/workspace", sessionId: "ses_loaded", mcpServers: [] }))
    await Effect.runPromise(service.loadSession({ cwd: "/workspace", sessionId: "ses_loaded", mcpServers: [] }))
    await Effect.runPromise(service.loadSession({ cwd: "/workspace", sessionId: "ses_loaded", mcpServers: [] }))

    expect(harness.calls.eventSubscribe).toBe(1)
    subscription?.stop()
    harness.events.close()
  })

  it("does not call sdk.session.message repeatedly when metadata is known", async () => {
    const harness = createHarness()
    await createKnownSession(harness.session, "ses_a", { messageId: "msg_a", partId: "part_a", partType: "text" })

    for (const delta of ["a", "b", "c", "d", "e"]) {
      await harness.subscription.handle(textDelta("ses_a", "msg_a", "part_a", delta))
    }

    expect(harness.calls.message).toBe(0)
    expect(harness.updates).toHaveLength(5)
  })

  it("fetches unknown part metadata once and reuses it for later deltas", async () => {
    const harness = createHarness({
      msg_a: assistantMessage("ses_a", "msg_a", "part_a", "text"),
    })
    await Effect.runPromise(harness.session.create({ id: "ses_a", cwd: "/workspace" }))

    await harness.subscription.handle(partUpdated("ses_a", "msg_a", "part_a", "text"))
    await harness.subscription.handle(textDelta("ses_a", "msg_a", "part_a", "a"))
    await harness.subscription.handle(textDelta("ses_a", "msg_a", "part_a", "b"))

    expect(harness.calls.message).toBe(1)
    expect(harness.updates).toHaveLength(2)
  })

  it("replays loaded session messages sequentially and continues after update failures", async () => {
    const events = createEventStream()
    const updates: SessionUpdateParams[] = []
    const connection = {
      sessionUpdate: (params: SessionUpdateParams) => {
        if (params.update.sessionUpdate === "tool_call" && params.update.toolCallId === "call_slow") {
          return new Promise<void>((resolve) => {
            setTimeout(() => {
              updates.push(params)
              resolve()
            }, 20)
          })
        }

        if (params.update.sessionUpdate === "tool_call_update" && params.update.toolCallId === "call_slow") {
          return Promise.reject(new Error("replay send failed"))
        }

        updates.push(params)
        return Promise.resolve()
      },
      unstable_createElicitation: () => Promise.resolve({ action: "decline" }),
    } satisfies Pick<AgentSideConnection, "sessionUpdate" | "unstable_createElicitation">
    let subscription: ACPEvent.Subscription | undefined
    const service = ACPService.make({
      sdk: {
        global: {
          event: (options?: { signal?: AbortSignal }) => Promise.resolve({ stream: events.stream(options?.signal) }),
        },
        session: {
          get: () => Promise.resolve({ data: { id: "ses_loaded" } }),
          messages: () =>
            Promise.resolve({
              data: [
                assistantToolMessage(completedTool("ses_loaded", "call_slow", "slow")),
                assistantToolMessage(completedTool("ses_loaded", "call_after", "after")),
              ],
            }),
        },
      } as unknown as OpencodeClient,
      connection,
      directory: {
        get: () =>
          Effect.succeed(
            Directory.build({
              directory: "/workspace",
              providers: {},
              modes: [],
              defaultModeID: "build",
              commands: [],
            }),
          ),
        refresh: () =>
          Effect.succeed(
            Directory.build({
              directory: "/workspace",
              providers: {},
              modes: [],
              defaultModeID: "build",
              commands: [],
            }),
          ),
        variants: Directory.variants,
        invalidate: () => Effect.void,
      },
      eventSubscription: (started) => {
        subscription = started
      },
    })

    await Effect.runPromise(service.loadSession({ cwd: "/workspace", sessionId: "ses_loaded", mcpServers: [] }))

    expect(toolUpdates(updates).map((item) => item.update.toolCallId)).toEqual([
      "call_slow",
      "call_after",
      "call_after",
    ])
    subscription?.stop()
    events.close()
  })

  it("ignores unknown sessions and live user parts without user_message_chunk duplication", async () => {
    const harness = createHarness()
    await createKnownSession(harness.session, "ses_user", {
      messageId: "msg_user",
      partId: "part_user",
      partType: "text",
      role: "user",
    })

    await harness.subscription.handle(textDelta("ses_missing", "msg_missing", "part_missing", "ignored"))
    await harness.subscription.handle(partUpdated("ses_user", "msg_user", "part_live", "text"))
    await harness.subscription.handle(textDelta("ses_user", "msg_user", "part_user", "hello"))

    expect(harness.updates).toHaveLength(0)
  })

  it("exposes the shell command on the synthetic pending tool call", async () => {
    const harness = createHarness()
    await Effect.runPromise(harness.session.create({ id: "ses_tool", cwd: "/workspace" }))

    await harness.subscription.handle(toolUpdated(runningTool("ses_tool", "call_1", "hello")))

    expect(toolUpdates(harness.updates).map((item) => item.update.sessionUpdate)).toEqual([
      "tool_call",
      "tool_call_update",
    ])
    expect(harness.updates[0]?.update).toMatchObject({
      status: "pending",
      toolCallId: "call_1",
      title: "printf hello",
      kind: "execute",
      locations: [{ path: "/workspace" }],
      rawInput: { cmd: "printf hello", cwd: "/workspace" },
    })
    expect(harness.updates[1]?.update).toMatchObject({ status: "in_progress", toolCallId: "call_1" })
  })

  it("includes available input in the synthetic pending tool call", async () => {
    const harness = createHarness()
    await Effect.runPromise(harness.session.create({ id: "ses_pending_input", cwd: "/workspace" }))

    await harness.subscription.handle(
      toolUpdated({
        id: "part_call_read",
        sessionID: "ses_pending_input",
        messageID: "msg_call_read",
        type: "tool",
        callID: "call_read",
        tool: "read",
        state: {
          status: "running",
          input: { filePath: "/workspace/file.ts" },
          title: "Read file.ts",
          time: { start: Date.now() },
        },
      } satisfies ToolPart),
    )

    expect(harness.updates[0]?.update).toMatchObject({
      sessionUpdate: "tool_call",
      toolCallId: "call_read",
      status: "pending",
      title: "Read file.ts",
      kind: "read",
      rawInput: { filePath: "/workspace/file.ts" },
      locations: [{ path: "/workspace/file.ts" }],
    })
  })

  it("does not emit duplicate synthetic pending after a replayed running tool", async () => {
    const harness = createHarness()
    await Effect.runPromise(harness.session.create({ id: "ses_replay", cwd: "/workspace" }))

    await harness.subscription.replayMessage(assistantToolMessage(runningTool("ses_replay", "call_replay", "first")))
    await harness.subscription.handle(toolUpdated(runningTool("ses_replay", "call_replay", "second")))

    expect(toolUpdates(harness.updates).filter((item) => item.update.sessionUpdate === "tool_call")).toHaveLength(1)
    expect(toolUpdates(harness.updates).map((item) => item.update.sessionUpdate)).toEqual([
      "tool_call",
      "tool_call_update",
      "tool_call_update",
    ])
  })

  it("dedupes shell output snapshots while still sending status-only running updates", async () => {
    const harness = createHarness()
    await Effect.runPromise(harness.session.create({ id: "ses_shell", cwd: "/workspace" }))

    await harness.subscription.handle(toolUpdated(runningTool("ses_shell", "call_shell", "same")))
    await harness.subscription.handle(toolUpdated(runningTool("ses_shell", "call_shell", "same")))

    const updates = toolUpdates(harness.updates)
    expect(updates).toHaveLength(3)
    expect(updates[1]?.update).toMatchObject({
      sessionUpdate: "tool_call_update",
      content: [{ type: "content", content: { type: "text", text: "same" } }],
    })
    expect(updates[2]?.update).toMatchObject({ sessionUpdate: "tool_call_update", status: "in_progress" })
    expect("content" in updates[2]!.update).toBe(false)
  })

  it("clears shell snapshot marker when a tool returns to pending", async () => {
    const harness = createHarness()
    await Effect.runPromise(harness.session.create({ id: "ses_pending", cwd: "/workspace" }))

    await harness.subscription.handle(toolUpdated(runningTool("ses_pending", "call_pending", "repeat")))
    await harness.subscription.handle(
      toolUpdated({
        id: "part_call_pending",
        sessionID: "ses_pending",
        messageID: "msg_call_pending",
        type: "tool",
        callID: "call_pending",
        tool: "bash",
        state: {
          status: "pending",
          input: { cmd: "printf repeat" },
          raw: '{"cmd":"printf repeat"}',
        },
      }),
    )
    await harness.subscription.handle(toolUpdated(runningTool("ses_pending", "call_pending", "repeat")))

    expect(
      toolUpdates(harness.updates)
        .filter((item) => item.update.sessionUpdate === "tool_call_update")
        .map((item) => ("content" in item.update ? item.update.content : undefined)),
    ).toEqual([
      [{ type: "content", content: { type: "text", text: "repeat" } }],
      [{ type: "content", content: { type: "text", text: "repeat" } }],
    ])
  })

  it("emits completed tool output and rawOutput", async () => {
    const harness = createHarness()
    await Effect.runPromise(harness.session.create({ id: "ses_done", cwd: "/workspace" }))

    await harness.subscription.handle(toolUpdated(completedTool("ses_done", "call_done", "finished")))

    expect(harness.updates.at(-1)?.update).toMatchObject({
      sessionUpdate: "tool_call_update",
      toolCallId: "call_done",
      status: "completed",
      content: [{ type: "content", content: { type: "text", text: "finished" } }],
      rawOutput: { output: "finished", metadata: { exit: 0 } },
    })
  })

  it("emits clean read display content and preserves rawOutput", async () => {
    const harness = createHarness()
    await Effect.runPromise(harness.session.create({ id: "ses_read", cwd: "/workspace" }))
    const output = [
      "<path>/workspace/file.ts</path>",
      "<type>file</type>",
      "<content>",
      "1: import { value } from './value'",
      "2: export { value }",
      "",
      "(End of file - total 2 lines)",
      "</content>",
    ].join("\n")
    const metadata = {
      display: {
        type: "file",
        path: "/workspace/file.ts",
        text: "import { value } from './value'\nexport { value }",
        lineStart: 1,
        lineEnd: 2,
        totalLines: 2,
        truncated: false,
      },
    }

    await harness.subscription.handle(
      toolUpdated(
        completedTool("ses_read", "call_read", output, [], {
          tool: "read",
          input: { filePath: "/workspace/file.ts" },
          metadata,
        }),
      ),
    )

    expect(harness.updates.at(-1)?.update).toMatchObject({
      sessionUpdate: "tool_call_update",
      toolCallId: "call_read",
      status: "completed",
      content: [
        {
          type: "content",
          content: { type: "text", text: "import { value } from './value'\nexport { value }" },
        },
      ],
      rawOutput: { output, metadata },
    })
  })

  it("emits error tool output", async () => {
    const harness = createHarness()
    await Effect.runPromise(harness.session.create({ id: "ses_error", cwd: "/workspace" }))

    await harness.subscription.handle(toolUpdated(errorTool("ses_error", "call_error")))

    expect(harness.updates.at(-1)?.update).toMatchObject({
      sessionUpdate: "tool_call_update",
      toolCallId: "call_error",
      status: "failed",
      content: [{ type: "content", content: { type: "text", text: "failed hard" } }],
      rawOutput: { error: "failed hard", metadata: { exit: 1 } },
    })
  })

  it("emits image attachments as ACP image content for live and replayed completed tool updates", async () => {
    const harness = createHarness()
    const image = Buffer.from("image-data").toString("base64")
    const attachment = {
      id: "file_image",
      sessionID: "ses_image",
      messageID: "msg_image",
      type: "file",
      mime: "image/png",
      filename: "image.png",
      url: `data:image/png;base64,${image}`,
    } as const
    await Effect.runPromise(harness.session.create({ id: "ses_image", cwd: "/workspace" }))

    await harness.subscription.handle(toolUpdated(completedTool("ses_image", "call_live", "live", [attachment])))
    await harness.subscription.replayMessage(
      assistantToolMessage(completedTool("ses_image", "call_replayed", "replayed", [attachment])),
    )

    expect(
      toolUpdates(harness.updates)
        .filter((item) => item.update.sessionUpdate === "tool_call_update" && item.update.status === "completed")
        .map((item) => ("content" in item.update ? item.update.content : [])),
    ).toEqual([
      [
        { type: "content", content: { type: "text", text: "live" } },
        { type: "content", content: { type: "image", mimeType: "image/png", data: image } },
      ],
      [
        { type: "content", content: { type: "text", text: "replayed" } },
        { type: "content", content: { type: "image", mimeType: "image/png", data: image } },
      ],
    ])
  })

  it("mirrors a completed plan_exit into current_mode_update so the client leaves plan mode", async () => {
    const harness = createHarness()
    await Effect.runPromise(harness.session.create({ id: "ses_plan", cwd: "/workspace", modeId: "plan" }))

    await harness.subscription.handle(
      toolUpdated(completedTool("ses_plan", "call_exit", "switched", [], { tool: "plan_exit" })),
    )

    expect(await Effect.runPromise(harness.session.getMode("ses_plan"))).toBe("build")
    expect(harness.updates.at(-1)?.update).toEqual({
      sessionUpdate: "current_mode_update",
      currentModeId: "build",
    })

    await harness.subscription.handle(
      toolUpdated(completedTool("ses_plan", "call_exit", "switched", [], { tool: "plan_exit" })),
    )

    expect(harness.updates.filter((item) => item.update.sessionUpdate === "current_mode_update")).toHaveLength(1)
  })

  it("mirrors plan_enter back to plan mode on live events only", async () => {
    const harness = createHarness()
    await Effect.runPromise(harness.session.create({ id: "ses_build", cwd: "/workspace", modeId: "build" }))

    await harness.subscription.replayMessage(
      assistantToolMessage(completedTool("ses_build", "call_replayed", "switched", [], { tool: "plan_enter" })),
    )

    expect(await Effect.runPromise(harness.session.getMode("ses_build"))).toBe("build")
    expect(harness.updates.some((item) => item.update.sessionUpdate === "current_mode_update")).toBe(false)

    await harness.subscription.handle(
      toolUpdated(completedTool("ses_build", "call_live", "switched", [], { tool: "plan_enter" })),
    )

    expect(await Effect.runPromise(harness.session.getMode("ses_build"))).toBe("plan")
    expect(harness.updates.at(-1)?.update).toEqual({
      sessionUpdate: "current_mode_update",
      currentModeId: "plan",
    })
  })

  it("leaves the mode alone when the switch tool fails", async () => {
    const harness = createHarness()
    await Effect.runPromise(harness.session.create({ id: "ses_denied", cwd: "/workspace", modeId: "plan" }))

    await harness.subscription.handle(toolUpdated(errorTool("ses_denied", "call_exit", "plan_exit")))

    expect(await Effect.runPromise(harness.session.getMode("ses_denied"))).toBe("plan")
    expect(harness.updates.some((item) => item.update.sessionUpdate === "current_mode_update")).toBe(false)
  })
})
