/**
 * `scope=session` is an opt-in widening of GET /session/<id>/diff for the IDE
 * extension panel: it reports the whole conversation window (first step-start
 * snapshot to the newest step-finish) instead of one turn's stored summary.
 * The no-scope and messageID responses must stay exactly as they were, so the
 * Desktop caller and #26574 keep working.
 */
import { afterEach, describe, expect } from "bun:test"
import fs from "fs/promises"
import path from "path"
import { Effect, Layer } from "effect"
import { SessionPaths } from "@/server/routes/instance/httpapi/groups/session"
import { Session } from "@/session/session"
import { SessionSummary } from "@/session/summary"
import { Storage } from "@/storage/storage"
import { Snapshot } from "@/snapshot"
import { MessageID, PartID, SessionID } from "@/session/schema"
import { SessionV1 } from "@opencode-ai/core/v1/session"
import { ProviderV2 } from "@opencode-ai/core/provider"
import { ModelV2 } from "@opencode-ai/core/model"
import { CrossSpawnSpawner } from "@opencode-ai/core/cross-spawn-spawner"
import { resetDatabase } from "../fixture/db"
import { disposeAllInstances, TestInstance } from "../fixture/fixture"
import { testEffect } from "../lib/effect"
import { httpApiLayer, requestInDirectory } from "./httpapi-layer"

const it = testEffect(
  Layer.mergeAll(
    Session.defaultLayer,
    SessionSummary.defaultLayer,
    Snapshot.defaultLayer,
    Storage.defaultLayer,
    CrossSpawnSpawner.defaultLayer,
    httpApiLayer,
  ),
)

afterEach(async () => {
  await disposeAllInstances()
  await resetDatabase()
})

function diffPath(sessionID: string) {
  return SessionPaths.diff.replace(":sessionID", sessionID)
}

const withSession = (title: string) =>
  Effect.acquireRelease(Session.use.create({ title }), (created) => Session.use.remove(created.id).pipe(Effect.ignore))

const user = Effect.fn("test.user")(function* (sessionID: SessionID) {
  const info: SessionV1.User = {
    id: MessageID.ascending(),
    role: "user" as const,
    sessionID,
    agent: "default",
    model: { providerID: ProviderV2.ID.make("test"), modelID: ModelV2.ID.make("model") },
    time: { created: Date.now() },
  }
  yield* Session.use.updateMessage(info)
  return info
})

const assistant = Effect.fn("test.assistant")(function* (sessionID: SessionID, parentID: MessageID, directory: string) {
  return yield* Session.use.updateMessage({
    id: MessageID.ascending(),
    role: "assistant" as const,
    sessionID,
    mode: "default",
    agent: "default",
    path: { cwd: directory, root: directory },
    cost: 0,
    tokens: { input: 0, output: 0, reasoning: 0, cache: { read: 0, write: 0 } },
    modelID: ModelV2.ID.make("model"),
    providerID: ProviderV2.ID.make("test"),
    parentID,
    time: { created: Date.now() },
    finish: "end_turn",
  })
})

/** One agent step: snapshot, mutate the workspace, snapshot, record both ends. */
const step = Effect.fn("test.step")(function* (
  sessionID: SessionID,
  messageID: MessageID,
  directory: string,
  file: string,
  text: string,
) {
  const snapshot = yield* Snapshot.Service
  const before = yield* snapshot.track()
  if (!before) throw new Error("expected snapshot")
  yield* Effect.promise(() => fs.writeFile(path.join(directory, file), text))
  const after = yield* snapshot.track()
  if (!after) throw new Error("expected snapshot")
  yield* Session.use.updatePart({
    id: PartID.ascending(),
    messageID,
    sessionID,
    type: "step-start" as const,
    snapshot: before,
  })
  yield* Session.use.updatePart({
    id: PartID.ascending(),
    messageID,
    sessionID,
    type: "step-finish" as const,
    reason: "stop",
    snapshot: after,
    cost: 0,
    tokens: { input: 0, output: 0, reasoning: 0, cache: { read: 0, write: 0 } },
  })
})

describe("session diff scope", () => {
  it.instance(
    "scope=session spans every turn while the default response stays empty",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        const session = yield* withSession("scope-session")

        const first = yield* user(session.id)
        const firstAssistant = yield* assistant(session.id, first.id, test.directory)
        yield* step(session.id, firstAssistant.id, test.directory, "a.txt", "a1\n")

        const second = yield* user(session.id)
        const secondAssistant = yield* assistant(session.id, second.id, test.directory)
        yield* step(session.id, secondAssistant.id, test.directory, "b.txt", "b1\nb2\n")

        const plain = yield* requestInDirectory(diffPath(session.id), test.directory)
        expect(plain.status).toBe(200)
        expect(yield* plain.json).toEqual([])

        const scoped = yield* requestInDirectory(`${diffPath(session.id)}?scope=session`, test.directory)
        expect(scoped.status).toBe(200)
        const rows = (yield* scoped.json) as { file: string; additions: number; status: string }[]
        expect(rows.map((row) => row.file).sort()).toEqual(["a.txt", "b.txt"])
        expect(rows.every((row) => row.status === "added")).toBe(true)
        expect(rows.find((row) => row.file === "b.txt")?.additions).toBe(2)
      }),
    { git: true, config: { formatter: false, lsp: false } },
  )

  it.instance(
    "scope=session diffs the original snapshot against the latest workspace",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        const session = yield* withSession("scope-latest")
        const original = Array.from({ length: 50 }, (_, index) => `line ${String(index + 1).padStart(2, "0")}\n`).join(
          "",
        )
        const trimmed = Array.from({ length: 30 }, (_, index) => `line ${String(index + 21).padStart(2, "0")}\n`).join(
          "",
        )
        const newest = Array.from({ length: 40 }, (_, index) => `line ${String(index + 11).padStart(2, "0")}\n`).join(
          "",
        )

        const first = yield* user(session.id)
        const firstAssistant = yield* assistant(session.id, first.id, test.directory)
        yield* step(session.id, firstAssistant.id, test.directory, "large.txt", original)

        const second = yield* user(session.id)
        const secondAssistant = yield* assistant(session.id, second.id, test.directory)
        yield* step(session.id, secondAssistant.id, test.directory, "large.txt", trimmed)

        const afterTurn = yield* requestInDirectory(`${diffPath(session.id)}?scope=session`, test.directory)
        expect(afterTurn.status).toBe(200)
        const turnRows = (yield* afterTurn.json) as {
          file: string
          additions: number
          deletions: number
          status: string
          patch: string
        }[]
        expect(turnRows).toHaveLength(1)
        expect(turnRows[0]?.file).toBe("large.txt")
        expect(turnRows[0]?.additions).toBe(30)
        expect(turnRows[0]?.deletions).toBe(0)
        expect(turnRows[0]?.status).toBe("added")

        // The workspace may have moved past the last recorded step-finish.
        // The panel's next read must return that live version, not the old one.
        yield* Effect.promise(() => fs.writeFile(path.join(test.directory, "large.txt"), newest))
        const live = yield* requestInDirectory(`${diffPath(session.id)}?scope=session`, test.directory)
        expect(live.status).toBe(200)
        const liveRows = (yield* live.json) as {
          file: string
          additions: number
          deletions: number
          status: string
          patch: string
        }[]
        expect(liveRows).toHaveLength(1)
        expect(liveRows[0]?.additions).toBe(40)
        expect(liveRows[0]?.deletions).toBe(0)
        expect(liveRows[0]?.status).toBe("added")
        expect(liveRows[0]?.patch).toContain("+line 11")
        expect(liveRows[0]?.patch).not.toContain("+line 01")
      }),
    { git: true, config: { formatter: false, lsp: false } },
  )
})
