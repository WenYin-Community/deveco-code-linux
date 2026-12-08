import { FinishReason, LLMEvent, ProviderMetadata, ToolResultValue, isContextOverflow } from "@opencode-ai/llm"
import { Effect, Schema } from "effect"
import { type streamText } from "ai"
import { errorMessage } from "@/util/error"

type Result = Awaited<ReturnType<typeof streamText>>
type AISDKEvent = Result["fullStream"] extends AsyncIterable<infer T> ? T : never
type EventOf<T extends AISDKEvent["type"]> = Extract<AISDKEvent, { type: T }>
type NoopEvent = EventOf<
  "start" | "abort" | "source" | "file" | "tool-output-denied" | "tool-approval-request"
>
type TextEvent = EventOf<"text-start" | "text-delta" | "text-end">
type ReasoningEvent = EventOf<"reasoning-start" | "reasoning-delta" | "reasoning-end">
type ToolInputEvent = EventOf<"tool-input-start" | "tool-input-delta" | "tool-input-end">
type ToolEvent = EventOf<"tool-call" | "tool-result" | "tool-error">

export function adapterState() {
  return {
    step: 0,
    text: 0,
    reasoning: 0,
    currentTextID: undefined as string | undefined,
    currentReasoningID: undefined as string | undefined,
    toolNames: new Map<string, string>(),
    copilotTotalNanoAiu: undefined as number | undefined,
    creditError: undefined as unknown,
    overflowError: undefined as unknown,
  }
}

// Returns the mapped reason plus, when the value was not one we recognize, the
// most specific original we can still see.
//
// `value` is the AI SDK's already-normalized word, which flattens two very
// different situations into the same `other`: a gateway that sent a
// non-standard finish_reason, and a stream that ended without sending one at
// all (the SDK seeds its finish reason to `other` and only overwrites it when a
// chunk carries the field). `raw` is the provider's untouched string, which the
// SDK keeps alongside as `rawFinishReason` and is undefined in the second case.
//
// Preferring `raw` is what makes a truncated stream legible: the 0904 task12
// turn recorded providerFinishReason "other" and nothing else, so a 598s think
// cut off by an upstream timeout was indistinguishable from a gateway with
// unusual vocabulary. Falling back to `value` keeps that "the provider told us
// nothing" case marked rather than dropping it to null.
function finishReason(value: string | undefined, raw: string | undefined) {
  if (Schema.is(FinishReason)(value)) return { reason: value, raw: undefined }
  return { reason: "unknown" as const, raw: raw ?? value }
}

function providerMetadata(value: unknown): ProviderMetadata | undefined {
  if (value == null) return undefined
  return Schema.is(ProviderMetadata)(value) ? value : undefined
}

function creditStreamError(value: unknown) {
  if (!value || typeof value !== "object") return undefined
  const raw = value as { type?: unknown; error?: unknown }
  const nested = raw.error && typeof raw.error === "object" ? (raw.error as { type?: unknown; error?: unknown }) : undefined
  const error = nested?.error && typeof nested.error === "object" ? nested.error : nested ?? raw
  if (
    !["CreditInsufficient", "CreditAccountNotFound", "CreditAccountUnavailable", "CreditServiceUnavailable"].includes(
      String((error as { type?: unknown }).type),
    )
  ) {
    return undefined
  }
  return { type: "error", error }
}

// The DevEco gateway keeps the structured context-overflow error in a raw chunk,
// then fails the stream with only its bare message. Capture the structure so the
// downstream error classifier can trigger auto-compaction instead of an UnknownError.
function overflowStreamError(value: unknown) {
  if (!value || typeof value !== "object") return undefined
  const raw = value as { error?: unknown }
  const error = raw.error && typeof raw.error === "object" ? raw.error : value
  if (String((error as { type?: unknown }).type) !== "OverLimitRequestBody") return undefined
  return { type: "error", error }
}

// Temporary AI SDK bridge: Copilot billing survives only in raw provider chunks here.
// Move this extraction into @opencode-ai/llm when Copilot is handled by the native runtime.
function copilotTotalNanoAiu(value: unknown) {
  if (!value || typeof value !== "object") return
  const raw = value as Record<string, unknown>
  const response =
    raw.response && typeof raw.response === "object" ? (raw.response as Record<string, unknown>) : undefined
  const usage = raw.copilot_usage ?? response?.copilot_usage
  if (!usage || typeof usage !== "object") return
  const total = (usage as Record<string, unknown>).total_nano_aiu
  if (typeof total !== "number" || !Number.isFinite(total) || total < 0) return
  return total
}

function usage(value: unknown) {
  if (!value || typeof value !== "object") return undefined
  const item = value as {
    inputTokens?: number
    outputTokens?: number
    totalTokens?: number
    reasoningTokens?: number
    cachedInputTokens?: number
    inputTokenDetails?: { cacheReadTokens?: number; cacheWriteTokens?: number }
    outputTokenDetails?: { reasoningTokens?: number }
  }
  const entries = Object.entries({
    inputTokens: item.inputTokens,
    outputTokens: item.outputTokens,
    totalTokens: item.totalTokens,
    reasoningTokens: item.outputTokenDetails?.reasoningTokens ?? item.reasoningTokens,
    cacheReadInputTokens: item.inputTokenDetails?.cacheReadTokens ?? item.cachedInputTokens,
    cacheWriteInputTokens: item.inputTokenDetails?.cacheWriteTokens,
  }).filter((entry) => entry[1] !== undefined)
  return entries.length === 0 ? undefined : Object.fromEntries(entries)
}

function currentTextID(state: ReturnType<typeof adapterState>, id: string | undefined) {
  state.currentTextID = id ?? state.currentTextID ?? `text-${state.text++}`
  return state.currentTextID
}

function currentReasoningID(state: ReturnType<typeof adapterState>, id: string | undefined) {
  state.currentReasoningID = id ?? state.currentReasoningID ?? `reasoning-${state.reasoning++}`
  return state.currentReasoningID
}

const NOOP_EVENT_TYPES = new Set<AISDKEvent["type"]>([
  "start",
  "abort",
  "source",
  "file",
  "tool-output-denied",
  "tool-approval-request",
])
const TEXT_EVENT_TYPES = new Set<AISDKEvent["type"]>(["text-start", "text-delta", "text-end"])
const REASONING_EVENT_TYPES = new Set<AISDKEvent["type"]>(["reasoning-start", "reasoning-delta", "reasoning-end"])
const TOOL_INPUT_EVENT_TYPES = new Set<AISDKEvent["type"]>(["tool-input-start", "tool-input-delta", "tool-input-end"])
const TOOL_EVENT_TYPES = new Set<AISDKEvent["type"]>(["tool-call", "tool-result", "tool-error"])

function isNoopEvent(event: AISDKEvent): event is NoopEvent {
  return NOOP_EVENT_TYPES.has(event.type)
}

function isTextEvent(event: AISDKEvent): event is TextEvent {
  return TEXT_EVENT_TYPES.has(event.type)
}

function isReasoningEvent(event: AISDKEvent): event is ReasoningEvent {
  return REASONING_EVENT_TYPES.has(event.type)
}

function isToolInputEvent(event: AISDKEvent): event is ToolInputEvent {
  return TOOL_INPUT_EVENT_TYPES.has(event.type)
}

function isToolEvent(event: AISDKEvent): event is ToolEvent {
  return TOOL_EVENT_TYPES.has(event.type)
}

export function toLLMEvents(
  state: ReturnType<typeof adapterState>,
  event: AISDKEvent,
): Effect.Effect<ReadonlyArray<LLMEvent>, unknown> {
  if (isNoopEvent(event)) return Effect.succeed([])
  if (isTextEvent(event)) return textEffect(state, event)
  if (isReasoningEvent(event)) return reasoningEffect(state, event)
  if (isToolInputEvent(event)) return toolInputEffect(state, event)
  if (isToolEvent(event)) return toolEffect(state, event)

  switch (event.type) {
    case "start-step":
      return Effect.succeed([LLMEvent.stepStart({ index: state.step })])

    case "finish-step":
      return stepFinishEffect(state, event)

    case "finish":
      return finishEffect(state, event)

    case "error":
      return streamErrorEffect(state, event)

    case "raw":
      return rawEffect(state, event)

    default: {
      const _exhaustive: never = event
      void _exhaustive
      return Effect.succeed([])
    }
  }
}

function stepFinishEffect(
  state: ReturnType<typeof adapterState>,
  event: EventOf<"finish-step">,
): Effect.Effect<ReadonlyArray<LLMEvent>, unknown> {
  return Effect.sync(() => {
    const original = providerMetadata(event.providerMetadata)
    const metadata =
      state.copilotTotalNanoAiu === undefined
        ? original
        : {
            ...original,
            copilot: {
              ...original?.copilot,
              totalNanoAiu: state.copilotTotalNanoAiu,
            },
          }
    state.copilotTotalNanoAiu = undefined
    return [
      LLMEvent.stepFinish({
        index: state.step++,
        ...finishReason(event.finishReason, event.rawFinishReason),
        usage: usage(event.usage),
        providerMetadata: metadata,
      }),
    ]
  })
}

function finishEffect(
  state: ReturnType<typeof adapterState>,
  event: EventOf<"finish">,
): Effect.Effect<ReadonlyArray<LLMEvent>, unknown> {
  return Effect.sync(() => {
    const events = [
      LLMEvent.finish({
        ...finishReason(event.finishReason, event.rawFinishReason),
        usage: usage(event.totalUsage),
        providerMetadata: "providerMetadata" in event ? providerMetadata(event.providerMetadata) : undefined,
      }),
    ]
    // Reset so the adapter can be reused for a follow-up stream without leaking
    // counters or block IDs. adapterState() is the single source of truth for shape.
    Object.assign(state, adapterState())
    return events
  })
}

function textEffect(
  state: ReturnType<typeof adapterState>,
  event: TextEvent,
): Effect.Effect<ReadonlyArray<LLMEvent>, unknown> {
  switch (event.type) {
    case "text-start":
      return Effect.sync(() => {
        state.currentTextID = currentTextID(state, event.id)
        return [
          LLMEvent.textStart({
            id: state.currentTextID,
            providerMetadata: providerMetadata(event.providerMetadata),
          }),
        ]
      })
    case "text-delta":
      return Effect.succeed([
        LLMEvent.textDelta({
          id: currentTextID(state, event.id),
          text: event.text,
          providerMetadata: providerMetadata(event.providerMetadata),
        }),
      ])
    case "text-end":
      return Effect.sync(() => {
        const id = currentTextID(state, event.id)
        state.currentTextID = undefined
        return [
          LLMEvent.textEnd({
            id,
            providerMetadata: providerMetadata(event.providerMetadata),
          }),
        ]
      })
    default: {
      const _exhaustive: never = event
      void _exhaustive
      return Effect.succeed([])
    }
  }
}

function reasoningEffect(
  state: ReturnType<typeof adapterState>,
  event: ReasoningEvent,
): Effect.Effect<ReadonlyArray<LLMEvent>, unknown> {
  switch (event.type) {
    case "reasoning-start":
      return Effect.sync(() => {
        state.currentReasoningID = currentReasoningID(state, event.id)
        return [
          LLMEvent.reasoningStart({
            id: state.currentReasoningID,
            providerMetadata: providerMetadata(event.providerMetadata),
          }),
        ]
      })
    case "reasoning-delta":
      return Effect.succeed([
        LLMEvent.reasoningDelta({
          id: currentReasoningID(state, event.id),
          text: event.text,
          providerMetadata: providerMetadata(event.providerMetadata),
        }),
      ])
    case "reasoning-end":
      return Effect.sync(() => {
        const id = currentReasoningID(state, event.id)
        state.currentReasoningID = undefined
        return [
          LLMEvent.reasoningEnd({
            id,
            providerMetadata: providerMetadata(event.providerMetadata),
          }),
        ]
      })
    default: {
      const _exhaustive: never = event
      void _exhaustive
      return Effect.succeed([])
    }
  }
}

function toolInputEffect(
  state: ReturnType<typeof adapterState>,
  event: ToolInputEvent,
): Effect.Effect<ReadonlyArray<LLMEvent>, unknown> {
  switch (event.type) {
    case "tool-input-start":
      return Effect.sync(() => {
        state.toolNames.set(event.id, event.toolName)
        return [
          LLMEvent.toolInputStart({
            id: event.id,
            name: event.toolName,
            providerMetadata: providerMetadata(event.providerMetadata),
          }),
        ]
      })
    case "tool-input-delta":
      return Effect.succeed([
        LLMEvent.toolInputDelta({
          id: event.id,
          name: state.toolNames.get(event.id) ?? "unknown",
          text: event.delta ?? "",
        }),
      ])
    case "tool-input-end":
      return Effect.succeed([
        LLMEvent.toolInputEnd({
          id: event.id,
          name: state.toolNames.get(event.id) ?? "unknown",
          providerMetadata: providerMetadata(event.providerMetadata),
        }),
      ])
    default: {
      const _exhaustive: never = event
      void _exhaustive
      return Effect.succeed([])
    }
  }
}

function toolEffect(
  state: ReturnType<typeof adapterState>,
  event: ToolEvent,
): Effect.Effect<ReadonlyArray<LLMEvent>, unknown> {
  switch (event.type) {
    case "tool-call":
      return toolCallEffect(state, event)
    case "tool-result":
      return toolResultEffect(state, event)
    case "tool-error":
      return toolErrorEffect(state, event)
    default: {
      const _exhaustive: never = event
      void _exhaustive
      return Effect.succeed([])
    }
  }
}

function toolCallEffect(
  state: ReturnType<typeof adapterState>,
  event: EventOf<"tool-call">,
): Effect.Effect<ReadonlyArray<LLMEvent>, unknown> {
  return Effect.sync(() => {
    state.toolNames.set(event.toolCallId, event.toolName)
    return [
      LLMEvent.toolCall({
        id: event.toolCallId,
        name: event.toolName,
        input: event.input,
        providerExecuted: "providerExecuted" in event ? event.providerExecuted : undefined,
        providerMetadata: providerMetadata(event.providerMetadata),
      }),
    ]
  })
}

function toolResultEffect(
  state: ReturnType<typeof adapterState>,
  event: EventOf<"tool-result">,
): Effect.Effect<ReadonlyArray<LLMEvent>, unknown> {
  return Effect.sync(() => {
    const name = state.toolNames.get(event.toolCallId) ?? "unknown"
    state.toolNames.delete(event.toolCallId)
    return [
      LLMEvent.toolResult({
        id: event.toolCallId,
        name,
        result: ToolResultValue.make(event.output),
        providerExecuted: "providerExecuted" in event ? event.providerExecuted : undefined,
        providerMetadata: providerMetadata(event.providerMetadata),
      }),
    ]
  })
}

function toolErrorEffect(
  state: ReturnType<typeof adapterState>,
  event: EventOf<"tool-error">,
): Effect.Effect<ReadonlyArray<LLMEvent>, unknown> {
  return Effect.sync(() => {
    const name = state.toolNames.get(event.toolCallId) ?? ("toolName" in event ? event.toolName : "unknown")
    state.toolNames.delete(event.toolCallId)
    return [
      LLMEvent.toolError({
        id: event.toolCallId,
        name,
        message: errorMessage(event.error),
        error: event.error,
        providerMetadata: providerMetadata(event.providerMetadata),
      }),
    ]
  })
}

function rawEffect(
  state: ReturnType<typeof adapterState>,
  event: EventOf<"raw">,
): Effect.Effect<ReadonlyArray<LLMEvent>, unknown> {
  return Effect.gen(function* () {
    state.copilotTotalNanoAiu = copilotTotalNanoAiu(event.rawValue) ?? state.copilotTotalNanoAiu
    const error = creditStreamError(event.rawValue)
    if (error) state.creditError = error
    const overflow = overflowStreamError(event.rawValue)
    if (overflow) {
      state.overflowError = overflow
      yield* Effect.logInfo("context overflow raw chunk captured", {
        type: "OverLimitRequestBody",
        hasOriginalMessage:
          typeof (overflow.error as { param?: { originalMessage?: unknown } }).param?.originalMessage === "string",
      })
    }
    return []
  })
}

/** Some gateways report the structured credit error in a raw chunk and then fail the stream with its bare message. */
function deferredCreditError(state: ReturnType<typeof adapterState>, message: unknown) {
  if (!state.creditError || typeof message !== "string") return undefined
  const raw = creditStreamError(state.creditError)
  const matched = raw?.error && typeof raw.error === "object" && (raw.error as { message?: unknown }).message === message
  return matched ? raw : undefined
}

/** Same deferral as credit errors: the structured overflow arrives in a raw chunk, the stream then fails with its message. */
function deferredOverflowError(state: ReturnType<typeof adapterState>, message: unknown) {
  if (!state.overflowError || typeof message !== "string") return undefined
  const raw = overflowStreamError(state.overflowError)
  const matched = raw?.error && typeof raw.error === "object" && (raw.error as { message?: unknown }).message === message
  return matched ? raw : undefined
}

// The error event carries either a credit failure (surfaced immediately or
// deferred from an earlier raw chunk) or a plain provider error.
function streamErrorEffect(
  state: ReturnType<typeof adapterState>,
  event: Extract<AISDKEvent, { type: "error" }>,
): Effect.Effect<ReadonlyArray<LLMEvent>, unknown> {
  return Effect.gen(function* () {
    const overflow = overflowStreamError(event.error)
    if (overflow) {
      yield* Effect.logInfo("context overflow classified", { source: "error-event" })
      yield* Effect.fail(overflow)
      return []
    }
    const deferredOverflow = deferredOverflowError(state, event.error)
    if (deferredOverflow) {
      yield* Effect.logInfo("context overflow classified", { source: "raw-deferred" })
      yield* Effect.fail(deferredOverflow)
      return []
    }
    const credit = creditStreamError(event.error)
    if (credit) {
      yield* Effect.fail(credit)
      return []
    }
    const deferred = deferredCreditError(state, event.error)
    if (deferred) {
      yield* Effect.fail(deferred)
      return []
    }
    if (typeof event.error === "string" && isContextOverflow(event.error)) {
      yield* Effect.logWarning("context overflow from message only (no structured raw chunk)", {
        message: event.error,
      })
    }
    yield* Effect.fail(event.error)
    return []
  })
}

export * as LLMAISDK from "./ai-sdk"
