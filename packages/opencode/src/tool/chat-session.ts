import { SessionV1 } from "@opencode-ai/core/v1/session"
import { Effect, Schema } from "effect"
import { Session } from "@/session/session"
import { SessionID } from "@/session/schema"
import * as Tool from "./tool"

const DEFAULT_LIST_LIMIT = 20
const MAX_LIST_LIMIT = 100
const DEFAULT_READ_LIMIT = 50
const MAX_READ_LIMIT = 200
const MAX_TEXT_CHARS = 2000
const MAX_TOOL_OUTPUT_CHARS = 600
const SessionIDString = Schema.String.check(Schema.isStartsWith("ses"))

const listParameters = Schema.Struct({
  limit: Schema.optional(
    Schema.Int.check(Schema.isGreaterThanOrEqualTo(1)).annotate({
      description: "Maximum number of sessions to return (default 20, max 100).",
    }),
  ),
  search: Schema.optional(Schema.String).annotate({
    description: "Only return sessions whose title contains this text.",
  }),
  roots: Schema.optional(Schema.Boolean).annotate({
    description: "Only return top-level sessions and hide child sessions (default true).",
  }),
  parentID: Schema.optional(SessionIDString).annotate({
    description: "Only return direct child sessions of this session ID. Use this to inspect subagents.",
  }),
})

const readParameters = Schema.Struct({
  sessionID: SessionIDString.annotate({
    description: "The session ID to read, for example a value returned by list_chat_sessions.",
  }),
  limit: Schema.optional(
    Schema.Int.check(Schema.isGreaterThanOrEqualTo(1)).annotate({
      description: "Maximum number of recent messages to read (default 50, max 200).",
    }),
  ),
})

type ListMetadata = {
  count: number
  sessionIDs: SessionID[]
}

type ReadMetadata = {
  sessionID: SessionID
  messageCount: number
  title?: string
  status?: SessionReadStatus
}

type SessionReadStatus = "empty" | "running" | "interrupted" | "completed" | "failed"

function formatTime(time: number) {
  return new Date(time).toISOString().replace(".000Z", "Z")
}

function sessionStatus(message: SessionV1.WithParts | undefined): SessionReadStatus {
  if (!message || message.info.role !== "assistant") return "empty"
  if (message.info.error) return message.info.error.name === "MessageAbortedError" ? "interrupted" : "failed"
  return message.info.time.completed ? "completed" : "running"
}

function clip(text: string, max: number) {
  const value = text.trim()
  if (value.length <= max) return value
  return `${value.slice(0, max)}... (${value.length - max} chars truncated)`
}

function renderPart(part: SessionV1.Part) {
  if (part.type === "text") {
    if (part.synthetic || part.ignored || !part.text.trim()) return
    return clip(part.text, MAX_TEXT_CHARS)
  }
  if (part.type === "tool") {
    if (part.state.status === "completed") {
      return `[tool] ${part.tool} (completed): ${clip(part.state.output || part.state.title, MAX_TOOL_OUTPUT_CHARS)}`
    }
    if (part.state.status === "error") {
      return `[tool] ${part.tool} (error): ${clip(part.state.error, MAX_TOOL_OUTPUT_CHARS)}`
    }
    if (part.state.status === "running") {
      return `[tool] ${part.tool} (running)${part.state.title ? `: ${clip(part.state.title, MAX_TOOL_OUTPUT_CHARS)}` : ""}`
    }
    return `[tool] ${part.tool} (pending)`
  }
  if (part.type === "file") return `[file] ${part.filename ?? part.url}`
  if (part.type === "subtask") return `[subagent] ${part.agent}: ${part.description}`
  if (part.type === "compaction") return "[compaction]"
  if (part.type === "patch") return `[patch] ${part.files.join(", ")}`
}

function renderSession(session: Session.Info) {
  return [
    `- ${session.id} | ${session.title} | updated ${formatTime(session.time.updated)}`,
    session.agent ? ` | agent ${session.agent}` : "",
    session.parentID ? ` | parent ${session.parentID}` : "",
  ].join("")
}

function renderMessage(message: SessionV1.WithParts) {
  const body = message.parts.map(renderPart).filter((part): part is string => Boolean(part))
  if (message.info.role === "assistant" && message.info.error) body.push(`[error] ${message.info.error.name}`)
  if (body.length === 0) return
  return [`[${message.info.role}]`, ...body].join("\n")
}

export const ListChatSessionsTool = Tool.define<typeof listParameters, ListMetadata, Session.Service>(
  "list_chat_sessions",
  Effect.gen(function* () {
    const sessions = yield* Session.Service

    return {
      description:
        "List chat sessions in the current workspace so you can inspect another conversation or a subagent. This returns session metadata only and does not read messages. Use read_chat_session with a returned session ID to read the conversation. Top-level sessions are listed by default; set roots to false to include child sessions, or pass parentID to list the direct children of one session.",
      parameters: listParameters,
      execute: (params: Schema.Schema.Type<typeof listParameters>, ctx: Tool.Context<ListMetadata>) =>
        Effect.gen(function* () {
          yield* ctx.ask({
            permission: "read",
            patterns: ["*"],
            always: ["*"],
            metadata: {
              search: params.search,
              parentID: params.parentID,
            },
          })

          const limit = Math.min(params.limit ?? DEFAULT_LIST_LIMIT, MAX_LIST_LIMIT)
          const search = params.search?.trim().toLowerCase()
          const items = yield* params.parentID
            ? sessions.children(SessionID.make(params.parentID))
            : sessions
                .get(ctx.sessionID)
                .pipe(Effect.orDie)
                .pipe(Effect.map((current) => current.directory))
                .pipe(
                  Effect.flatMap((directory) =>
                    sessions.list({
                      directory,
                      roots: params.roots ?? true,
                      search: params.search,
                      limit: MAX_LIST_LIMIT,
                    }),
                  ),
                )

          const filtered = items
            .filter((session) => session.time.archived === undefined)
            .filter((session) => !search || session.title.toLowerCase().includes(search))
            .toSorted((a, b) => b.time.updated - a.time.updated)
            .slice(0, limit)

          const output =
            filtered.length === 0
              ? "No chat sessions found."
              : [`Found ${filtered.length} chat session(s):`, ...filtered.map(renderSession)].join("\n")

          return {
            title: `${filtered.length} chat session(s)`,
            output,
            metadata: {
              count: filtered.length,
              sessionIDs: filtered.map((session) => session.id),
            },
          }
        }),
    } satisfies Tool.DefWithoutID<typeof listParameters, ListMetadata>
  }),
)

export const ReadChatSessionTool = Tool.define<typeof readParameters, ReadMetadata, Session.Service>(
  "read_chat_session",
  Effect.gen(function* () {
    const sessions = yield* Session.Service

    return {
      description:
        "Read the recent messages of a chat session returned by list_chat_sessions. Use this to inspect another conversation's progress, questions, results, or a subagent's work. The output includes user and assistant text plus compact tool activity, and omits reasoning and raw tool payloads.",
      parameters: readParameters,
      execute: (params: Schema.Schema.Type<typeof readParameters>, ctx: Tool.Context<ReadMetadata>) =>
        Effect.gen(function* () {
          const sessionID = SessionID.make(params.sessionID)
          const session = yield* sessions
            .get(sessionID)
            .pipe(Effect.catchTag("NotFoundError", () => Effect.succeed(undefined)))

          if (!session) {
            return {
              title: "Session not found",
              output: `No chat session found with ID: ${params.sessionID}`,
              metadata: {
                sessionID,
                messageCount: 0,
              },
            }
          }

          yield* ctx.ask({
            permission: "read",
            patterns: [session.id],
            always: ["*"],
            metadata: {
              sessionID: session.id,
              title: session.title,
            },
          })

          const limit = Math.min(params.limit ?? DEFAULT_READ_LIMIT, MAX_READ_LIMIT)
          const messages = yield* sessions.messages({ sessionID: session.id, limit }).pipe(Effect.orDie)
          const lastAssistant = messages.findLast((message) => message.info.role === "assistant")
          const transcript = messages
            .map(renderMessage)
            .filter((message): message is string => Boolean(message))
            .join("\n\n")

          return {
            title: session.title,
            output: [
              `Session: ${session.title}`,
              `ID: ${session.id}`,
              `Parent: ${session.parentID ?? "none"}`,
              `Agent: ${session.agent ?? "unknown"}`,
              `Updated: ${formatTime(session.time.updated)}`,
              `Messages: ${messages.length}${messages.length === limit ? " (latest)" : ""}`,
              "",
              "---",
              "",
              transcript || "(no readable text or tool activity)",
            ].join("\n"),
            metadata: {
              sessionID: session.id,
              messageCount: messages.length,
              title: session.title,
              status: sessionStatus(lastAssistant),
            },
          }
        }),
    } satisfies Tool.DefWithoutID<typeof readParameters, ReadMetadata>
  }),
)
