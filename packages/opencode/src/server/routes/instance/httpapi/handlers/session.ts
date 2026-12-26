import { PermissionV1 } from "@opencode-ai/core/v1/permission"
import { Agent } from "@/agent/agent"
import { SessionV1 } from "@opencode-ai/core/v1/session"
import { EventV2Bridge } from "@/event-v2-bridge"
import { Command } from "@/command"
import { Permission } from "@/permission"
import { SessionShare } from "@/share/session"
import { Session } from "@/session/session"
import { SessionCompaction } from "@/session/compaction"
import { SessionDebugState } from "@/session/debug-state"
import { MessageV2 } from "@/session/message-v2"
import { SessionPrompt } from "@/session/prompt"
import { SessionRevert } from "@/session/revert"
import { SessionRunState } from "@/session/run-state"
import { SideChat } from "@/session/side-chat"
import { SessionStatus } from "@/session/status"
import { SessionSummary } from "@/session/summary"
import { Todo } from "@/session/todo"
import { AsideService } from "@/session/aside"
import { SuggestionsService } from "@/session/suggestions"
import { SessionGoal } from "@/session/goal"
import {
  cleanupFileCaptures,
  deleteFileCaptureSession,
  fileCaptureCapabilities,
  listFileCaptures,
  readFileCaptureVersion,
} from "@/tool/file-capture"
import { MessageID, PartID, SessionID } from "@/session/schema"
import { NamedError } from "@opencode-ai/core/util/error"
import { Cause, Effect, Exit, Option, Schema, Scope } from "effect"
import * as Stream from "effect/Stream"
import { HttpServerRequest, HttpServerResponse } from "effect/unstable/http"
import { HttpApiBuilder, HttpApiError, HttpApiSchema } from "effect/unstable/httpapi"
import { InstanceHttpApi } from "../api"
import {
  BtwPayload,
  CommandPayload,
  DiffQuery,
  ForkPayload,
  GoalCommandPayload,
  InitPayload,
  ListQuery,
  MessagesQuery,
  PermissionResponsePayload,
  PromptPayload,
  RevertPayload,
  ShellPayload,
  SummarizePayload,
  UpdatePayload,
  SuggestionsPayload,
  FileCaptureCleanupPayload,
  FileCaptureCapabilities,
} from "../groups/session"
import { PermissionNotFoundError, ApiProviderModelNotFoundError } from "../errors"
import * as SessionError from "./session-errors"

// The user-visible half of an async prompt failure. The full cause carries
// Effect diagnostics (and can embed provider payloads), so it goes to the log
// only; leaving `Cause.pretty` in the message text exposed internals.
//
// Clients localize by `ref`, never by comparing the English message; the message
// is the fallback for clients that predate the ref.
const PROMPT_ASYNC_FAILED_MESSAGE = "Request failed. Check the logs for details."
export const PROMPT_ASYNC_FAILURE_REF = "prompt_async_failed"

const tryParseJson = (text: string) =>
  Effect.try({
    try: () => JSON.parse(text) as unknown,
    catch: () => new HttpApiError.BadRequest({}),
  })

// Match model-deletion defects by _tag (fiber boundaries lose class identity).
function modelNotFoundDefect(cause: Cause.Cause<unknown>) {
  const dieReason = (cause.reasons ?? []).find(Cause.isDieReason) as
    | { defect?: { _tag?: string; providerID?: string; modelID?: string; suggestions?: string[] } }
    | undefined
  const defect = dieReason?.defect
  if (defect?._tag !== "ProviderModelNotFoundError") return undefined
  // The defect originates from ModelNotFoundError, which always carries both
  // IDs; the loose structural view above just cannot express that.
  return defect as { _tag: "ProviderModelNotFoundError"; providerID: string; modelID: string; suggestions?: string[] }
}

export const sessionHandlers = HttpApiBuilder.group(InstanceHttpApi, "session", (handlers) =>
  Effect.gen(function* () {
    const session = yield* Session.Service
    const shareSvc = yield* SessionShare.Service
    const promptSvc = yield* SessionPrompt.Service
    const revertSvc = yield* SessionRevert.Service
    const compactSvc = yield* SessionCompaction.Service
    const debugStateSvc = yield* SessionDebugState.Service
    const runState = yield* SessionRunState.Service
    const agentSvc = yield* Agent.Service
    const permissionSvc = yield* Permission.Service
    const statusSvc = yield* SessionStatus.Service
    const todoSvc = yield* Todo.Service
    const summary = yield* SessionSummary.Service
    const goals = yield* SessionGoal.Service
    const events = yield* EventV2Bridge.Service
    const asideSvc = yield* AsideService.Service
    const suggestionsSvc = yield* SuggestionsService.Service
    const scope = yield* Scope.Scope

    const list = Effect.fn("SessionHttpApi.list")(function* (ctx: { query: typeof ListQuery.Type }) {
      return yield* session.list({
        directory: ctx.query.scope === "project" ? undefined : ctx.query.directory,
        scope: ctx.query.scope,
        path: ctx.query.path,
        roots: ctx.query.roots,
        start: ctx.query.start,
        search: ctx.query.search,
        limit: ctx.query.limit,
      })
    })

    const status = Effect.fn("SessionHttpApi.status")(function* () {
      return Object.fromEntries(yield* statusSvc.list())
    })

    const requireSession = Effect.fn("SessionHttpApi.requireSession")(function* (sessionID: SessionID) {
      return yield* SessionError.mapStorageNotFound(session.get(sessionID))
    })

    const get = Effect.fn("SessionHttpApi.get")(function* (ctx: { params: { sessionID: SessionID } }) {
      return yield* requireSession(ctx.params.sessionID)
    })

    const debugState = Effect.fn("SessionHttpApi.debugState")(function* (ctx: { params: { sessionID: SessionID } }) {
      yield* requireSession(ctx.params.sessionID)
      const state = yield* debugStateSvc.get(ctx.params.sessionID)
      if (!state) return { active: false as const }
      return { active: true as const, ...state }
    })

    const children = Effect.fn("SessionHttpApi.children")(function* (ctx: { params: { sessionID: SessionID } }) {
      yield* requireSession(ctx.params.sessionID)
      return yield* session.children(ctx.params.sessionID)
    })

    const todo = Effect.fn("SessionHttpApi.todo")(function* (ctx: { params: { sessionID: SessionID } }) {
      yield* requireSession(ctx.params.sessionID)
      return yield* todoSvc.get(ctx.params.sessionID)
    })

    const diff = Effect.fn("SessionHttpApi.diff")(function* (ctx: {
      params: { sessionID: SessionID }
      query: typeof DiffQuery.Type
    }) {
      return yield* summary.diff({
        sessionID: ctx.params.sessionID,
        messageID: ctx.query.messageID,
        scope: ctx.query.scope,
      })
    })

    const messages = Effect.fn("SessionHttpApi.messages")(function* (ctx: {
      params: { sessionID: SessionID }
      query: typeof MessagesQuery.Type
    }) {
      if (ctx.query.before && ctx.query.limit === undefined) return yield* new HttpApiError.BadRequest({})
      if (ctx.query.before) {
        const before = ctx.query.before
        yield* Effect.try({
          try: () => MessageV2.cursor.decode(before),
          catch: () => new HttpApiError.BadRequest({}),
        })
      }
      yield* requireSession(ctx.params.sessionID)
      if (ctx.query.limit === undefined || ctx.query.limit === 0) {
        return yield* SessionError.mapStorageNotFound(session.messages({ sessionID: ctx.params.sessionID }))
      }

      const page = yield* SessionError.mapStorageNotFound(
        MessageV2.page({
          sessionID: ctx.params.sessionID,
          limit: ctx.query.limit,
          before: ctx.query.before,
        }),
      )
      if (!page.cursor) return page.items

      const request = yield* HttpServerRequest.HttpServerRequest
      // toURL() honors the Host + x-forwarded-proto headers, so the Link
      // header echoes the real origin instead of a hard-coded localhost.
      const url = Option.getOrElse(HttpServerRequest.toURL(request), () => new URL(request.url, "http://localhost"))
      url.searchParams.set("limit", ctx.query.limit.toString())
      url.searchParams.set("before", page.cursor)
      return HttpServerResponse.jsonUnsafe(page.items, {
        headers: {
          "Access-Control-Expose-Headers": "Link, X-Next-Cursor",
          Link: `<${url.toString()}>; rel="next"`,
          "X-Next-Cursor": page.cursor,
        },
      })
    })

    const message = Effect.fn("SessionHttpApi.message")(function* (ctx: {
      params: { sessionID: SessionID; messageID: MessageID }
    }) {
      return yield* SessionError.mapStorageNotFound(
        MessageV2.get({ sessionID: ctx.params.sessionID, messageID: ctx.params.messageID }),
      )
    })

    const create = Effect.fn("SessionHttpApi.create")(function* (ctx: { payload?: Session.CreateInput }) {
      return yield* shareSvc.create(ctx.payload)
    })

    const createRaw = Effect.fn("SessionHttpApi.createRaw")(function* (ctx: {
      request: HttpServerRequest.HttpServerRequest
    }) {
      const body = yield* Effect.orDie(ctx.request.text)
      if (body.trim().length === 0) return yield* create({})

      const json = yield* tryParseJson(body)
      const decoded = yield* Schema.decodeUnknownEffect(Session.CreateInput)(json).pipe(
        Effect.mapError(() => new HttpApiError.BadRequest({})),
      )
      const payload = decoded
        ? {
            ...decoded,
            permission: decoded.permission ? [...decoded.permission] : undefined,
          }
        : decoded
      return yield* create({ payload })
    })

    const remove = Effect.fn("SessionHttpApi.remove")(function* (ctx: { params: { sessionID: SessionID } }) {
      const sessionID = ctx.params.sessionID
      const currentStatus = yield* statusSvc.get(sessionID)
      if (currentStatus.type !== "idle") yield* runState.cancel(sessionID)
      // Deleting a conversation clears its cloud title. Keep the same gates as
      // title updates: third-party, subagent, side-chat and memory-fork sessions
      // never touch the credit gateway. Preparation is best-effort so a title
      // report failure can never block the delete itself.
      const shouldReport = yield* Effect.gen(function* () {
        const current = yield* requireSession(sessionID)
        const { isForkedSession } = yield* Effect.promise(() => import("@/plugin/memory/util/forkManager"))
        if (isForkedSession(sessionID) || current.parentID || SideChat.fromMetadata(current.metadata)) return false
        return (yield* session.lastUsedProvider(sessionID)) === "deveco"
      }).pipe(
        Effect.catchCause((cause) =>
          Effect.logDebug("skipping deleted title report", { error: Cause.squash(cause) }).pipe(Effect.as(false)),
        ),
      )
      yield* SessionError.mapStorageNotFound(session.remove(sessionID))
      yield* Effect.promise(() => deleteFileCaptureSession(sessionID)).pipe(
        Effect.catchCause((cause) =>
          Effect.logWarning("failed to delete file capture history", { sessionID, error: Cause.squash(cause) }),
        ),
      )
      if (shouldReport) {
        yield* Effect.gen(function* () {
          const { reportSessionTitle } = yield* Effect.promise(() => import("@/plugin/deveco/usage-report"))
          yield* Effect.promise(() => reportSessionTitle(sessionID, ""))
        }).pipe(
          Effect.catchCause((cause) =>
            Effect.logWarning("failed to report deleted title", { error: Cause.squash(cause) }),
          ),
          Effect.forkIn(scope, { startImmediately: true }),
        )
      }
      return true
    })

    const update = Effect.fn("SessionHttpApi.update")(function* (ctx: {
      params: { sessionID: SessionID }
      payload: typeof UpdatePayload.Type
    }) {
      const current = yield* requireSession(ctx.params.sessionID)
      const title = ctx.payload.title
      if (title !== undefined) {
        yield* session.setTitle({ sessionID: ctx.params.sessionID, title })
        // Third-party providers never touch the credit gateway; memory-fork
        // renames are internal bookkeeping, not a user rename.
        const { isForkedSession } = yield* Effect.promise(() => import("@/plugin/memory/util/forkManager"))
        const memoryFork = isForkedSession(ctx.params.sessionID)
        if (!memoryFork && (yield* session.lastUsedProvider(ctx.params.sessionID)) === "deveco") {
          const { reportSessionTitle } = yield* Effect.promise(() => import("@/plugin/deveco/usage-report"))
          yield* Effect.promise(() => reportSessionTitle(ctx.params.sessionID, title)).pipe(
            Effect.catchCause((cause) => Effect.logWarning("failed to report updated title", { error: Cause.squash(cause) })),
            Effect.forkIn(scope, { startImmediately: true }),
          )
        }
      }
      if (ctx.payload.metadata !== undefined) {
        yield* session.setMetadata({ sessionID: ctx.params.sessionID, metadata: ctx.payload.metadata })
      }
      if (ctx.payload.permission !== undefined) {
        yield* session.setPermission({
          sessionID: ctx.params.sessionID,
          permission: Permission.merge(current.permission ?? [], ctx.payload.permission),
        })
      }
      if (ctx.payload.time?.archived !== undefined) {
        yield* session.setArchived({ sessionID: ctx.params.sessionID, time: ctx.payload.time.archived ?? undefined })
      }
      return yield* requireSession(ctx.params.sessionID)
    })

    const fork = Effect.fn("SessionHttpApi.fork")(function* (ctx: {
      params: { sessionID: SessionID }
      payload?: typeof ForkPayload.Type
    }) {
      return yield* SessionError.mapStorageNotFound(
        session.fork({
          sessionID: ctx.params.sessionID,
          messageID: ctx.payload?.messageID,
          sideChat: ctx.payload?.sideChat,
          btw: ctx.payload?.btw,
        }),
      )
    })

    const forkRaw = Effect.fn("SessionHttpApi.forkRaw")(function* (ctx: {
      params: { sessionID: SessionID }
      request: HttpServerRequest.HttpServerRequest
    }) {
      const body = yield* Effect.orDie(ctx.request.text)
      if (body.trim().length === 0) return yield* fork({ params: ctx.params })

      const json = yield* tryParseJson(body)
      const payload = yield* Schema.decodeUnknownEffect(ForkPayload)(json).pipe(
        Effect.mapError(() => new HttpApiError.BadRequest({})),
      )
      return yield* fork({ params: ctx.params, payload })
    })

    const abort = Effect.fn("SessionHttpApi.abort")(function* (ctx: { params: { sessionID: SessionID } }) {
      yield* goals.pause(ctx.params.sessionID, "interrupted by user").pipe(Effect.catchCause(() => Effect.void))
      yield* promptSvc.cancel(ctx.params.sessionID)
      return true
    })

    const init = Effect.fn("SessionHttpApi.init")(function* (ctx: {
      params: { sessionID: SessionID }
      payload: typeof InitPayload.Type
    }) {
      yield* requireSession(ctx.params.sessionID)
      yield* promptSvc
        .command({
          sessionID: ctx.params.sessionID,
          messageID: ctx.payload.messageID,
          model: `${ctx.payload.providerID}/${ctx.payload.modelID}`,
          command: Command.Default.INIT,
          arguments: "",
        })
        .pipe(Effect.mapError(() => new HttpApiError.BadRequest({})))
      return true
    })

    // share/unshare failures can be storage/network, not client-induced; map to a typed 500.
    const share = Effect.fn("SessionHttpApi.share")(function* (ctx: { params: { sessionID: SessionID } }) {
      yield* requireSession(ctx.params.sessionID)
      yield* shareSvc.share(ctx.params.sessionID).pipe(Effect.mapError(() => new HttpApiError.InternalServerError({})))
      return yield* requireSession(ctx.params.sessionID)
    })

    const unshare = Effect.fn("SessionHttpApi.unshare")(function* (ctx: { params: { sessionID: SessionID } }) {
      yield* requireSession(ctx.params.sessionID)
      yield* shareSvc
        .unshare(ctx.params.sessionID)
        .pipe(Effect.mapError(() => new HttpApiError.InternalServerError({})))
      return yield* requireSession(ctx.params.sessionID)
    })

    const summarize = Effect.fn("SessionHttpApi.summarize")(function* (ctx: {
      params: { sessionID: SessionID }
      payload: typeof SummarizePayload.Type
    }) {
      yield* revertSvc.cleanup(yield* requireSession(ctx.params.sessionID))
      const messages = yield* SessionError.mapStorageNotFound(session.messages({ sessionID: ctx.params.sessionID }))
      const defaultAgent = yield* agentSvc.defaultAgent()
      const currentAgent = messages.findLast((message) => message.info.role === "user")?.info.agent ?? defaultAgent

      yield* compactSvc.create({
        sessionID: ctx.params.sessionID,
        agent: currentAgent,
        model: {
          providerID: ctx.payload.providerID,
          modelID: ctx.payload.modelID,
        },
        auto: ctx.payload.auto ?? false,
      })
      yield* promptSvc.loop({ sessionID: ctx.params.sessionID })
      return true
    })

    const prompt = Effect.fn("SessionHttpApi.prompt")(function* (ctx: {
      params: { sessionID: SessionID }
      payload: typeof PromptPayload.Type
    }) {
      yield* requireSession(ctx.params.sessionID)
      const exit = yield* promptSvc
        .prompt({
          ...ctx.payload,
          sessionID: ctx.params.sessionID,
        })
        .pipe(
          Effect.mapError(() => new HttpApiError.BadRequest({})),
          Effect.exit,
        )
      if (Exit.isSuccess(exit)) {
        return HttpServerResponse.stream(Stream.make(JSON.stringify(exit.value)).pipe(Stream.encodeText), {
          contentType: "application/json",
        })
      }
      // Model deletion → client-correctable 400 (NamedError wire convention).
      const defect = modelNotFoundDefect(exit.cause)
      if (defect) {
        yield* Effect.logInfo("model not found", {
          providerID: defect.providerID,
          modelID: defect.modelID,
        })
        // The declared error replaces the hand-built 400 body; its schema is
        // the same {name, data} shape, so the wire contract is unchanged.
        return yield* new ApiProviderModelNotFoundError({
          name: "ProviderModelNotFoundError",
          data: {
            message: `model not found: ${defect.providerID}/${defect.modelID}`,
            providerID: defect.providerID,
            modelID: defect.modelID,
            ...(defect.suggestions ? { suggestions: defect.suggestions } : {}),
          },
        })
      }
      return yield* Effect.failCause(exit.cause)
    })

    const promptAsync = Effect.fn("SessionHttpApi.promptAsync")(function* (ctx: {
      params: { sessionID: SessionID }
      payload: typeof PromptPayload.Type
    }) {
      yield* requireSession(ctx.params.sessionID)
      if (ctx.payload.noReply) {
        // Tool handoffs must be visible to the running session before their
        // caller resumes. This branch only persists input; it runs no model.
        yield* promptSvc
          .prompt({ ...ctx.payload, sessionID: ctx.params.sessionID })
          .pipe(Effect.mapError(() => new HttpApiError.BadRequest({})))
        return HttpApiSchema.NoContent.make()
      }
      yield* promptSvc.prompt({ ...ctx.payload, sessionID: ctx.params.sessionID }).pipe(
        Effect.catchCause((cause) =>
          Effect.gen(function* () {
            // No duplicate publish: the loop's getModel already emitted it.
            const defect = modelNotFoundDefect(cause)
            if (defect) {
              yield* Effect.logInfo("model not found", {
                providerID: defect.providerID,
                modelID: defect.modelID,
              })
              return
            }
            yield* Effect.logError("prompt_async failed", { sessionID: ctx.params.sessionID, cause })
            yield* events.publish(Session.Event.Error, {
              sessionID: ctx.params.sessionID,
              error: new NamedError.Unknown({
                message: PROMPT_ASYNC_FAILED_MESSAGE,
                ref: PROMPT_ASYNC_FAILURE_REF,
              }).toObject(),
              ...Session.errorOrigin(ctx.payload.agent),
            })
          }),
        ),
        Effect.forkIn(scope, { startImmediately: true }),
      )
      return HttpApiSchema.NoContent.make()
    })

    const steer = Effect.fn("SessionHttpApi.steer")(function* (ctx: {
      params: { sessionID: SessionID }
      payload: typeof PromptPayload.Type
    }) {
      yield* requireSession(ctx.params.sessionID)
      const message = yield* promptSvc
        .prompt({ ...ctx.payload, sessionID: ctx.params.sessionID, noReply: true })
        .pipe(Effect.mapError(() => new HttpApiError.BadRequest({})))
      yield* Effect.gen(function* () {
        yield* promptSvc.loop({ sessionID: ctx.params.sessionID }).pipe(
          Effect.catchCause((cause) =>
            Effect.logWarning("session steer could not wait for the active turn", {
              sessionID: ctx.params.sessionID,
              cause,
            }),
          ),
        )
        const messages = yield* SessionError.mapStorageNotFound(session.messages({ sessionID: ctx.params.sessionID }))
        const latest = MessageV2.latest(messages)
        if (latest.user?.id !== message.info.id) return
        if (latest.assistant?.parentID === message.info.id) return
        yield* promptSvc.loop({ sessionID: ctx.params.sessionID })
      }).pipe(
        Effect.catchCause((cause) =>
          Effect.logError("session steer failed", { sessionID: ctx.params.sessionID, cause }),
        ),
        Effect.forkIn(scope, { startImmediately: true }),
      )
      return HttpApiSchema.NoContent.make()
    })

    const command = Effect.fn("SessionHttpApi.command")(function* (ctx: {
      params: { sessionID: SessionID }
      payload: typeof CommandPayload.Type
    }) {
      yield* requireSession(ctx.params.sessionID)
      const exit = yield* promptSvc
        .command({ ...ctx.payload, sessionID: ctx.params.sessionID })
        .pipe(
          Effect.mapError(() => new HttpApiError.BadRequest({})),
          Effect.exit,
        )
      if (Exit.isSuccess(exit)) return exit.value
      // Same interception as the sync route; the declared error's schema is
      // the SDK-declared NamedError wire convention.
      const defect = modelNotFoundDefect(exit.cause)
      if (defect) {
        yield* Effect.logInfo("model not found", {
          providerID: defect.providerID,
          modelID: defect.modelID,
        })
        return yield* new ApiProviderModelNotFoundError({
          name: "ProviderModelNotFoundError",
          data: {
            message: `model not found: ${defect.providerID}/${defect.modelID}`,
            providerID: defect.providerID,
            modelID: defect.modelID,
            ...(defect.suggestions ? { suggestions: defect.suggestions } : {}),
          },
        })
      }
      return yield* Effect.failCause(exit.cause)
    })

    const goal = Effect.fn("SessionHttpApi.goal")(function* (ctx: {
      params: { sessionID: SessionID }
      payload: typeof GoalCommandPayload.Type
    }) {
      yield* requireSession(ctx.params.sessionID)
      if (ctx.payload.action === "stop") {
        const current = yield* goals.pause(ctx.params.sessionID, "stopped by user")
        yield* promptSvc.cancel(ctx.params.sessionID)
        return { goal: current, replaced: false }
      }
      if (ctx.payload.action === "clear") {
        yield* goals.clear(ctx.params.sessionID)
        yield* promptSvc.cancel(ctx.params.sessionID)
        return { goal: null, replaced: false }
      }
      const current = yield* goals.resume(ctx.params.sessionID, {
        admitPrompt: Effect.fnUntraced(function* (goal) {
          const lastLoopPrompt = yield* session
            .findMessage(
              ctx.params.sessionID,
              (message) => message.info.role === "user" && message.info.agent === goal.agent,
            )
            .pipe(Effect.orDie)
          const previous = Option.getOrUndefined(lastLoopPrompt)?.info
          const model = previous?.role === "user" ? previous.model : undefined
          const message = yield* promptSvc
            .prompt({
              sessionID: ctx.params.sessionID,
              agent: goal.agent,
              model,
              variant: model?.variant,
              noReply: true,
              parts: [
                {
                  type: "text",
                  text: SessionGoal.continuationPrompt(goal, yield* goals.interrupted(ctx.params.sessionID)),
                  synthetic: true,
                },
              ],
            })
            .pipe(Effect.mapError(() => new HttpApiError.BadRequest({})))
          return message.info.id
        }),
      })
      if (current?.status === "active") {
        yield* promptSvc.loop({ sessionID: ctx.params.sessionID }).pipe(
          Effect.catchCause((cause) => Effect.logError("goal resume failed", { cause })),
          Effect.forkIn(scope, { startImmediately: true }),
        )
      }
      return { goal: current, replaced: false }
    })

    const shell = Effect.fn("SessionHttpApi.shell")(function* (ctx: {
      params: { sessionID: SessionID }
      payload: typeof ShellPayload.Type
    }) {
      yield* requireSession(ctx.params.sessionID)
      return yield* SessionError.mapBusy(promptSvc.shell({ ...ctx.payload, sessionID: ctx.params.sessionID }))
    })

    const revert = Effect.fn("SessionHttpApi.revert")(function* (ctx: {
      params: { sessionID: SessionID }
      payload: typeof RevertPayload.Type
    }) {
      yield* requireSession(ctx.params.sessionID)
      return yield* SessionError.mapRevert(revertSvc.revert({ sessionID: ctx.params.sessionID, ...ctx.payload }))
    })

    const unrevert = Effect.fn("SessionHttpApi.unrevert")(function* (ctx: { params: { sessionID: SessionID } }) {
      yield* requireSession(ctx.params.sessionID)
      return yield* SessionError.mapBusy(revertSvc.unrevert({ sessionID: ctx.params.sessionID }))
    })

    const permissionRespond = Effect.fn("SessionHttpApi.permissionRespond")(function* (ctx: {
      params: { sessionID: SessionID; permissionID: PermissionV1.ID }
      payload: typeof PermissionResponsePayload.Type
    }) {
      yield* requireSession(ctx.params.sessionID)
      yield* permissionSvc.reply({ requestID: ctx.params.permissionID, reply: ctx.payload.response }).pipe(
        Effect.catchTag("Permission.NotFoundError", (error) =>
          Effect.fail(
            new PermissionNotFoundError({
              requestID: String(error.requestID),
              message: `Permission request not found: ${error.requestID}`,
            }),
          ),
        ),
      )
      return true
    })

    const deleteMessage = Effect.fn("SessionHttpApi.deleteMessage")(function* (ctx: {
      params: { sessionID: SessionID; messageID: MessageID }
    }) {
      yield* requireSession(ctx.params.sessionID)
      yield* SessionError.mapBusy(runState.assertNotBusy(ctx.params.sessionID))
      yield* session.removeMessage(ctx.params)
      return true
    })

    const deletePart = Effect.fn("SessionHttpApi.deletePart")(function* (ctx: {
      params: { sessionID: SessionID; messageID: MessageID; partID: PartID }
    }) {
      yield* requireSession(ctx.params.sessionID)
      yield* session.removePart(ctx.params)
      return true
    })

    const updatePart = Effect.fn("SessionHttpApi.updatePart")(function* (ctx: {
      params: { sessionID: SessionID; messageID: MessageID; partID: PartID }
      payload: typeof SessionV1.Part.Type
    }) {
      yield* requireSession(ctx.params.sessionID)
      const payload = ctx.payload as SessionV1.Part
      if (
        payload.id !== ctx.params.partID ||
        payload.messageID !== ctx.params.messageID ||
        payload.sessionID !== ctx.params.sessionID
      ) {
        return yield* new HttpApiError.BadRequest({})
      }
      return yield* session.updatePart(payload)
    })

    const btw = Effect.fn("SessionHttpApi.btw")(function* (ctx: {
      params: { sessionID: SessionID }
      payload: typeof BtwPayload.Type
    }) {
      yield* requireSession(ctx.params.sessionID)
      // Fork the aside as a background fiber; return immediately
      yield* asideSvc
        .btw({
          sessionID: ctx.params.sessionID,
          asideID: ctx.payload.asideID,
          text: ctx.payload.text,
          model: ctx.payload.model,
        })
        .pipe(Effect.forkIn(scope, { startImmediately: true }))
      return { asideID: ctx.payload.asideID }
    })

    const suggestions = Effect.fn("SessionHttpApi.suggestions")(function* (ctx: {
      params: { sessionID: SessionID }
      payload: typeof SuggestionsPayload.Type
    }) {
      const current = yield* requireSession(ctx.params.sessionID)
      return {
        suggestions: yield* suggestionsSvc.suggestions({
          sessionID: ctx.params.sessionID,
          revertMessageID: current.revert?.messageID,
          model: ctx.payload.model,
          userMessageID: ctx.payload.userMessageID,
          assistantMessageIDs: ctx.payload.assistantMessageIDs,
        }),
      }
    })

    const fileCaptures = Effect.fn("SessionHttpApi.fileCaptures")(function* (ctx: {
      params: { sessionID: SessionID }
    }) {
      yield* requireSession(ctx.params.sessionID)
      return yield* Effect.promise(() => listFileCaptures(ctx.params.sessionID))
    })

    const fileCaptureVersion = Effect.fn("SessionHttpApi.fileCaptureVersion")(function* (ctx: {
      params: { sessionID: SessionID; versionID: string }
    }) {
      yield* requireSession(ctx.params.sessionID)
      const data = yield* Effect.promise(() => readFileCaptureVersion(ctx.params.sessionID, ctx.params.versionID))
      return data ? { versionId: ctx.params.versionID, data: Buffer.from(data).toString("base64") } : null
    })

    const cleanupFileCaptureHistory = Effect.fn("SessionHttpApi.cleanupFileCaptureHistory")(function* (ctx: {
      payload: typeof FileCaptureCleanupPayload.Type
    }) {
      yield* Effect.promise(() => cleanupFileCaptures(ctx.payload.activeSessionIDs, ctx.payload.retentionMillis))
      return true
    })

    const captureCapabilities = Effect.fn("SessionHttpApi.fileCaptureCapabilities")(function* () {
      return fileCaptureCapabilities() satisfies typeof FileCaptureCapabilities.Type
    })

    return handlers
      .handle("list", list)
      .handle("status", status)
      .handle("get", get)
      .handle("debugState", debugState)
      .handle("children", children)
      .handle("todo", todo)
      .handle("diff", diff)
      .handle("messages", messages)
      .handle("message", message)
      .handleRaw("create", createRaw)
      .handle("remove", remove)
      .handle("update", update)
      .handleRaw("fork", forkRaw)
      .handle("abort", abort)
      .handle("init", init)
      .handle("share", share)
      .handle("unshare", unshare)
      .handle("summarize", summarize)
      .handle("prompt", prompt)
      .handle("promptAsync", promptAsync)
      .handle("steer", steer)
      .handle("command", command)
      .handle("goal", goal)
      .handle("shell", shell)
      .handle("revert", revert)
      .handle("unrevert", unrevert)
      .handle("permissionRespond", permissionRespond)
      .handle("deleteMessage", deleteMessage)
      .handle("deletePart", deletePart)
      .handle("updatePart", updatePart)
      .handle("btw", btw)
      .handle("suggestions", suggestions)
      .handle("fileCaptures", fileCaptures)
      .handle("fileCaptureVersion", fileCaptureVersion)
      .handle("cleanupFileCaptures", cleanupFileCaptureHistory)
      .handle("fileCaptureCapabilities", captureCapabilities)
  }),
)
