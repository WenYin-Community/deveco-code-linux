import { LayerNode } from "@opencode-ai/core/effect/layer-node"
import { Effect, Layer, Context, Schema } from "effect"
import { SessionV1 } from "@opencode-ai/core/v1/session"
import { EventV2Bridge } from "@/event-v2-bridge"
import { Snapshot } from "../snapshot"
import { Storage } from "@/storage/storage"
import { Session } from "./session"
import { MessageV2 } from "./message-v2"
import { SessionID, MessageID, PartID } from "./schema"
import { SessionRunState } from "./run-state"
import { SessionSummary } from "./summary"

export const RevertInput = Schema.Struct({
  sessionID: SessionID,
  messageID: MessageID,
  partID: Schema.optional(PartID),
  // Reverts only the conversation boundary and leaves the worktree untouched.
  // The plugin uses this after the leave-side precheck reports a conflict so a
  // user edit cannot block resending an edited prompt.
  skipFiles: Schema.optional(Schema.Boolean),
  // Plugin opt-in for the manual-edit precheck and file-range recording.
  // Legacy callers (TUI/app) omit it and keep the whole-tree revert behavior.
  checkConflicts: Schema.optional(Schema.Boolean),
})
export type RevertInput = Schema.Schema.Type<typeof RevertInput>

export class ConflictError extends Schema.TaggedErrorClass<ConflictError>()(
  "SessionRevertConflictError",
  {
    sessionID: SessionID,
    files: Schema.Array(Schema.String),
    message: Schema.String,
  },
) {}

export interface Interface {
  readonly revert: (input: RevertInput) => Effect.Effect<Session.Info, Session.BusyError | ConflictError>
  readonly unrevert: (input: { sessionID: SessionID }) => Effect.Effect<Session.Info, Session.BusyError>
  readonly cleanup: (session: Session.Info) => Effect.Effect<void>
}

export class Service extends Context.Service<Service, Interface>()("@opencode/SessionRevert") {}

export const layer = Layer.effect(
  Service,
  Effect.gen(function* () {
    const sessions = yield* Session.Service
    const snap = yield* Snapshot.Service
    const storage = yield* Storage.Service
    const events = yield* EventV2Bridge.Service
    const summary = yield* SessionSummary.Service
    const state = yield* SessionRunState.Service

    const revert = Effect.fn("SessionRevert.revert")(function* (input: RevertInput) {
      yield* state.assertNotBusy(input.sessionID)
      const all = yield* sessions.messages({ sessionID: input.sessionID }).pipe(Effect.orDie)
      let lastUser: SessionV1.User | undefined
      const session = yield* sessions.get(input.sessionID).pipe(Effect.orDie)

      let rev: Session.Info["revert"]
      const patches: Snapshot.Patch[] = []
      for (const msg of all) {
        if (msg.info.role === "user") lastUser = msg.info
        const remaining = []
        for (const part of msg.parts) {
          if (rev) {
            if (part.type === "patch") patches.push(part)
            continue
          }

          if (!rev) {
            if ((msg.info.id === input.messageID && !input.partID) || part.id === input.partID) {
              const partID = remaining.some((item) => ["text", "tool"].includes(item.type)) ? input.partID : undefined
              rev = {
                messageID: !partID && lastUser ? lastUser.id : msg.info.id,
                partID,
              }
            }
            remaining.push(part)
          }
        }
      }

      if (!rev) return session

      if (!session.revert && input.checkConflicts === true && input.skipFiles !== true) {
        const conflicts = yield* snap.conflicts(patches)
        if (conflicts.length) {
          return yield* new ConflictError({
            sessionID: input.sessionID,
            files: conflicts,
            message: `Refusing to revert files changed after the turn: ${conflicts.join(", ")}`,
          })
        }
      }

      if (input.skipFiles === true) {
        // Keep the pending revert conversation-only. An empty files array makes
        // unrevert a no-op for the worktree, while cleanup still removes the
        // messages after the edited prompt on the next prompt.
        rev.files = []
      } else {
        const files = Array.from(new Set(patches.flatMap((item) => item.files)))
        rev.snapshot = session.revert?.snapshot ?? (yield* snap.track())
        // A pending revert is being re-applied from its original tree; keep the
        // old file range so unrevert still covers everything it restored. Legacy
        // pending reverts have no range and keep the whole-tree restore path,
        // and only checkConflicts starts a new range.
        rev.files = session.revert
          ? session.revert.files === undefined
            ? undefined
            : Array.from(new Set([...session.revert.files, ...files]))
          : input.checkConflicts === true
            ? files
            : undefined
        if (session.revert?.snapshot) yield* snap.restore(session.revert.snapshot)
        yield* snap.revert(patches)
        if (rev.snapshot) rev.diff = yield* snap.diff(rev.snapshot)
      }
      const index = all.findIndex((msg) => msg.info.id === rev.messageID)
      const range = index < 0 ? [] : all.slice(index)
      const diffs = yield* summary.computeDiff({ messages: range })
      yield* storage.write(["session_diff", input.sessionID], diffs).pipe(Effect.ignore)
      yield* events.publish(Session.Event.Diff, { sessionID: input.sessionID, diff: diffs })
      yield* sessions.setRevert({
        sessionID: input.sessionID,
        revert: rev,
        summary: {
          additions: diffs.reduce((sum, x) => sum + x.additions, 0),
          deletions: diffs.reduce((sum, x) => sum + x.deletions, 0),
          files: diffs.length,
        },
      })
      return yield* sessions.get(input.sessionID).pipe(Effect.orDie)
    })

    const unrevert = Effect.fn("SessionRevert.unrevert")(function* (input: { sessionID: SessionID }) {
      yield* Effect.logInfo("unreverting", { sessionID: input.sessionID })
      yield* state.assertNotBusy(input.sessionID)
      const session = yield* sessions.get(input.sessionID).pipe(Effect.orDie)
      if (!session.revert) return session
      if (session.revert.snapshot && session.revert.files !== undefined) {
        if (session.revert.files.length) {
          yield* snap.revert([{ hash: session.revert.snapshot, files: session.revert.files }])
        }
      } else if (session.revert.snapshot) {
        yield* snap.restore(session.revert.snapshot)
      }
      yield* sessions.clearRevert(input.sessionID)
      return yield* sessions.get(input.sessionID).pipe(Effect.orDie)
    })

    const cleanup = Effect.fn("SessionRevert.cleanup")(function* (session: Session.Info) {
      if (!session.revert) return
      const sessionID = session.id
      const msgs = yield* sessions.messages({ sessionID }).pipe(Effect.orDie)
      const messageID = session.revert.messageID
      const index = msgs.findIndex((msg) => msg.info.id === messageID)
      const target = index < 0 ? undefined : msgs[index]
      const remove = index < 0 ? [] : msgs.slice(index + (session.revert.partID ? 1 : 0))
      for (const msg of remove) {
        yield* sessions.removeMessage({ sessionID, messageID: msg.info.id })
      }
      if (session.revert.partID && target) {
        const partID = session.revert.partID
        const idx = target.parts.findIndex((part) => part.id === partID)
        if (idx >= 0) {
          const removeParts = target.parts.slice(idx)
          target.parts = target.parts.slice(0, idx)
          for (const part of removeParts) {
            yield* sessions.removePart({ sessionID, messageID: target.info.id, partID: part.id })
          }
        }
      }
      yield* sessions.clearRevert(sessionID)
    })

    return Service.of({ revert, unrevert, cleanup })
  }),
)

export const defaultLayer = Layer.suspend(() =>
  layer.pipe(
    Layer.provide(SessionRunState.defaultLayer),
    Layer.provide(Session.defaultLayer),
    Layer.provide(Snapshot.defaultLayer),
    Layer.provide(Storage.defaultLayer),
    Layer.provide(EventV2Bridge.defaultLayer),
    Layer.provide(SessionSummary.defaultLayer),
  ),
)

export const node = LayerNode.make(layer, [
  Session.node,
  Snapshot.node,
  Storage.node,
  EventV2Bridge.node,
  SessionSummary.node,
  SessionRunState.node,
])

export * as SessionRevert from "./revert"
