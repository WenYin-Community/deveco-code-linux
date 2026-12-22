import { Agent } from "@/agent/agent"
import { ProviderError } from "@/provider/error"
import { Provider } from "@/provider/provider"
import { LLM } from "@/session/llm"
import { MessageV2 } from "@/session/message-v2"
import { MessageID, SessionID } from "@/session/schema"
import { SessionPromptProfile } from "@/session/prompt/profile"
import { isRecord } from "@/util/record"
import { Database } from "@opencode-ai/core/database/database"
import { ModelV2 } from "@opencode-ai/core/model"
import { Logging } from "@opencode-ai/core/observability/logging"
import { SessionV1 } from "@opencode-ai/core/v1/session"
import { Cause, Context, Duration, Effect, Exit, Layer, Stream } from "effect"

export type SuggestionsInput = {
  sessionID: SessionID
  revertMessageID?: MessageID
  model?: string
  userMessageID: MessageID
  assistantMessageIDs: readonly MessageID[]
}

export interface Interface {
  readonly suggestions: (input: SuggestionsInput) => Effect.Effect<readonly string[]>
}

type SuggestionResult = {
  suggestions: string[]
  reason:
    | "SUCCESS"
    | "NO_SUGGESTION"
    | "NO_USER_TEXT"
    | "NO_ASSISTANT_TEXT"
    | "MESSAGE_NOT_FOUND"
    | "TURN_MISMATCH"
    | "EMPTY_OUTPUT"
    | "NO_VALID_RESULT"
    | "MODEL_ERROR"
    | "SERVICE_ERROR"
  errorType?: string
  status?: number
}

export class Service extends Context.Service<Service, Interface>()("@opencode/SuggestionsService") {}

const MAX_SUGGESTIONS = 3
const MAX_SUGGESTION_LENGTH = 160
const NO_SUGGESTION = "NO_SUGGESTION"

const live = Layer.effect(
  Service,
  Effect.gen(function* () {
    const database = yield* Database.Service
    const llm = yield* LLM.Service
    const agent = yield* Agent.Service
    const provider = yield* Provider.Service

    const generate = Effect.fnUntraced(function* (request: LLM.StreamInput) {
      let output = ""
      const generation = yield* llm.stream(request).pipe(
        Stream.runForEach((event) => {
          if (event.type === "text-delta") output += event.text
          return Effect.void
        }),
        Effect.exit,
      )
      if (Exit.isSuccess(generation)) return parseResult(output)
      const error = Cause.squash(generation.cause)
      const normalized =
        typeof error === "string" ? MessageV2.fromError(error, { providerID: request.model.providerID }) : error
      if (SessionV1.QueueError.isInstance(normalized)) {
        return { suggestions: [], reason: "MODEL_ERROR", errorType: "QUEUE" } satisfies SuggestionResult
      }
      return failure("MODEL_ERROR", generation.cause)
    })

    const suggestions = Effect.fn("SuggestionsService.suggestions")(function* (input: SuggestionsInput) {
      const sessionID = input.sessionID
      const messageIDs = [input.userMessageID, ...new Set(input.assistantMessageIDs)]
      const messages = yield* MessageV2.textByIDs({ sessionID, messageIDs, beforeID: input.revertMessageID }).pipe(
        Effect.provideService(Database.Service, database),
      )
      if (messages.length !== messageIDs.length) {
        return emptyResult("MESSAGE_NOT_FOUND")
      }
      const transcript = suggestionTranscript(messages, input.userMessageID)
      if (transcript.reason) return emptyResult(transcript.reason)

      const currentAgentName = yield* agent.defaultAgent()
      const agentInfo = yield* agent.get(currentAgentName)

      let model: Provider.Model
      if (input.model) {
        const parsed = ModelV2.parse(input.model)
        model = yield* provider.getModel(parsed.providerID, parsed.modelID)
      } else if (agentInfo.model) {
        model = yield* provider.getModel(agentInfo.model.providerID, agentInfo.model.modelID)
      } else {
        const defaultModel = yield* provider.defaultModel()
        model = yield* provider.getModel(defaultModel.providerID, defaultModel.modelID)
      }

      const request: LLM.StreamInput = {
        user: {
          id: MessageID.ascending(),
          sessionID,
          role: "user",
          time: { created: Date.now() },
          agent: currentAgentName,
          model: { providerID: model.providerID, modelID: model.id },
        },
        sessionID,
        model,
        agent: { ...agentInfo, temperature: 0.3 },
        system: [SessionPromptProfile.current.suggestions],
        messages: [{ role: "user", content: transcript.content }],
        tools: {},
        toolChoice: "none",
      }

      return yield* generate(request)
    })

    return Service.of({
      suggestions: Effect.fnUntraced(function* (input) {
        const [duration, result] = yield* suggestions(input).pipe(
          Effect.catchCause((cause) => Effect.succeed(failure("SERVICE_ERROR", cause))),
          Effect.timed,
        )
        const fields = {
          sessionId: input.sessionID,
          requestId: crypto.randomUUID(),
          model: input.model ?? "<default>",
          reason: result.reason,
          count: result.suggestions.length,
          durationMs: Math.round(Duration.toMillis(duration)),
          ...(result.errorType && { errorType: result.errorType }),
          ...(result.status && { status: result.status }),
        }
        const log = result.errorType ? Effect.logWarning : Effect.logInfo
        yield* log("[Suggestions]", fields).pipe(Logging.withoutStderr, Effect.ignoreCause)
        return result.suggestions
      }),
    })
  }),
)

function emptyResult(
  reason: "MESSAGE_NOT_FOUND" | "TURN_MISMATCH" | "NO_USER_TEXT" | "NO_ASSISTANT_TEXT",
): SuggestionResult {
  return { suggestions: [], reason }
}

function failure(reason: "MODEL_ERROR" | "SERVICE_ERROR", cause: Cause.Cause<unknown>): SuggestionResult {
  const error = Cause.squash(cause)
  const detail = isRecord(error) && isRecord(error.lastError) ? error.lastError : error
  if (!isRecord(detail)) return { suggestions: [], reason, errorType: "UNKNOWN" }
  const native = detail._tag === "LLM.Error" && isRecord(detail.reason) ? detail.reason : undefined
  const http = isRecord(native?.http) ? native.http : undefined
  const status = detail.statusCode ?? (isRecord(http?.response) ? http.response.status : native?.status)
  return {
    suggestions: [],
    reason,
    errorType: errorType(detail, native?._tag, status, http?.body),
    status:
      typeof status === "number" && Number.isInteger(status) && status >= 400 && status <= 599 ? status : undefined,
  }
}

function errorType(detail: Record<string, unknown>, tag: unknown, status: unknown, body: unknown) {
  const credit = ProviderError.structuredCreditFailure(body ?? detail)
  if (credit) return credit.kind
  if (tag === "QuotaExceeded") return "CreditInsufficient"
  if (tag === "RateLimit" || status === 429) return "RATE_LIMITED"
  if (status === 403) return "FORBIDDEN"
  if (tag === "Authentication" || status === 401) return "AUTH_FAILED"
  if (
    status === 408 ||
    status === 504 ||
    detail instanceof ProviderError.HeaderTimeoutError ||
    detail.name === "TimeoutError"
  ) {
    return "TIMEOUT"
  }
  if (detail._tag === "ProviderModelNotFoundError") return "MODEL_NOT_FOUND"
  return "UNKNOWN"
}

function visibleText(message: TranscriptMessage) {
  return message.parts.flatMap((part) => {
    if (part.type !== "text" || part.ignored || part.synthetic) return []
    const text = part.text?.trim()
    return text ? [text] : []
  })
}

export function suggestionTranscript(messages: readonly TranscriptMessage[], userMessageID: string) {
  const user = messages.find((message) => message.info.id === userMessageID)
  const replies = messages.filter((message) => message.info.id !== userMessageID)
  if (
    user?.info.role !== "user" ||
    replies.some((reply) => reply.info.role !== "assistant" || reply.info.parentID !== userMessageID)
  ) {
    return { reason: "TURN_MISMATCH" } as const
  }
  const question = visibleText(user).join("\n\n")
  if (!question) return { reason: "NO_USER_TEXT" } as const
  const answer = replies.flatMap(visibleText).join("\n\n")
  if (!answer) return { reason: "NO_ASSISTANT_TEXT" } as const
  return { content: `User: ${question}\n\nAssistant: ${answer}` }
}

type TranscriptMessage = {
  readonly info: {
    readonly id: string
    readonly role: string
    readonly parentID?: string
  }
  readonly parts: readonly {
    readonly type: string
    readonly text?: string
    readonly synthetic?: boolean
    readonly ignored?: boolean
  }[]
}

export function parseSuggestionOutput(output: string): string[] {
  return parseResult(output).suggestions
}

function parseResult(output: string): SuggestionResult {
  const seen = new Set<string>()
  const suggestions: string[] = []
  let declined = false
  for (const rawLine of output.split(/\r?\n/)) {
    const line = rawLine
      .trim()
      .replace(/^[-*•]\s+/, "")
      .replace(/^\d+[.)]\s+/, "")
      .replace(/^user:\s*/i, "")
      .replace(/^["'`]|["'`]$/g, "")
      .trim()
    if (!line) continue
    if (line.toUpperCase() === NO_SUGGESTION) {
      declined = true
      continue
    }
    if (line.length > MAX_SUGGESTION_LENGTH) continue
    const key = line.toLocaleLowerCase()
    if (seen.has(key)) continue
    seen.add(key)
    suggestions.push(line)
    if (suggestions.length === MAX_SUGGESTIONS) break
  }
  if (suggestions.length) return { suggestions, reason: "SUCCESS" }
  if (declined) return { suggestions, reason: "NO_SUGGESTION" }
  return { suggestions, reason: output.trim() ? "NO_VALID_RESULT" : "EMPTY_OUTPUT" }
}

export const defaultLayer = live.pipe(
  Layer.provide(Database.defaultLayer),
  Layer.provide(LLM.defaultLayer),
  Layer.provide(Agent.defaultLayer),
  Layer.provide(Provider.defaultLayer),
)

export * as SuggestionsService from "./suggestions"
