import { afterEach, describe, expect } from "bun:test"
import { Effect, Layer } from "effect"
import { SessionV1 } from "@opencode-ai/core/v1/session"
import { ModelV2 } from "@opencode-ai/core/model"
import { ProviderV2 } from "@opencode-ai/core/provider"
import { BackgroundJob } from "@/background/job"
import { EventV2Bridge } from "@/event-v2-bridge"
import { Storage } from "@/storage/storage"
import { Session as SessionNs } from "@/session/session"
import { SessionSearch } from "@/session/search"
import { RuntimeFlags } from "@/effect/runtime-flags"
import { Database } from "@opencode-ai/core/database/database"
import { SessionProjector } from "@opencode-ai/core/session/projector"
import { MessageID, PartID, type SessionID } from "@/session/schema"
import { testEffect } from "../lib/effect"
import { disposeAllInstances, TestInstance } from "../fixture/fixture"

const layer = Layer.mergeAll(
  Database.defaultLayer,
  SessionNs.layer.pipe(
    Layer.provide(EventV2Bridge.defaultLayer),
    Layer.provide(Storage.defaultLayer),
    Layer.provide(Database.defaultLayer),
    Layer.provide(EventV2Bridge.defaultLayer),
    Layer.provide(SessionProjector.defaultLayer),
    Layer.provide(RuntimeFlags.layer({ experimentalWorkspaces: false })),
    Layer.provide(BackgroundJob.defaultLayer),
  ),
)
const it = testEffect(layer)

const withSession = (input?: Parameters<SessionNs.Interface["create"]>[0]) =>
  Effect.acquireRelease(SessionNs.use.create(input), (created) =>
    SessionNs.Service.use((session) => session.remove(created.id).pipe(Effect.ignore)),
  )

const addMessage = (
  sessionID: SessionID,
  text: string,
  input?: {
    summary?: {
      diffs: {
        file?: string
        patch?: string
        additions: number
        deletions: number
        status?: "added" | "deleted" | "modified"
      }[]
    }
  },
) =>
  Effect.gen(function* () {
    const service = yield* SessionNs.Service
    const info = yield* service.updateMessage({
      id: MessageID.ascending(),
      role: "user",
      sessionID,
      agent: "build",
      model: {
        providerID: ProviderV2.ID.make("test"),
        modelID: ModelV2.ID.make("test"),
      },
      time: { created: Date.now() },
      summary: input?.summary,
    } satisfies SessionV1.User)
    yield* service.updatePart({
      id: PartID.ascending(),
      sessionID,
      messageID: info.id,
      type: "text",
      text,
    } satisfies SessionV1.TextPart)
  })

afterEach(() => {
  SessionSearch.clearCache()
})

describe("SessionSearch", () => {
  it.instance(
    "finds sessions by body text, Chinese text, and multiple terms",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        const session = yield* withSession({ title: "Generic title" })
        yield* addMessage(session.id, "alpha beta 中文检索")

        const alpha = yield* SessionSearch.search({
          projectID: session.projectID,
          projectName: "Search Project",
          projectDirectory: test.directory,
          q: "ALPHA",
        })
        expect(alpha.sessions.map((hit) => hit.sessionID)).toContain(session.id)
        expect(alpha.sessions[0]?.snippet).toContain("alpha")

        const chinese = yield* SessionSearch.search({
          projectID: session.projectID,
          projectName: "Search Project",
          projectDirectory: test.directory,
          q: "中文",
        })
        expect(chinese.sessions.map((hit) => hit.sessionID)).toContain(session.id)

        const combined = yield* SessionSearch.search({
          projectID: session.projectID,
          projectName: "Search Project",
          projectDirectory: test.directory,
          q: "alpha beta",
        })
        expect(combined.sessions.map((hit) => hit.sessionID)).toContain(session.id)

        const split = yield* withSession({ title: "Alpha project" })
        yield* addMessage(split.id, "beta details")
        const crossField = yield* SessionSearch.search({
          projectID: session.projectID,
          projectName: "Search Project",
          projectDirectory: test.directory,
          q: "alpha beta",
        })
        expect(crossField.sessions.map((hit) => hit.sessionID)).toContain(split.id)

        const missing = yield* SessionSearch.search({
          projectID: session.projectID,
          projectName: "Search Project",
          projectDirectory: test.directory,
          q: "alpha gamma",
        })
        expect(missing.sessions).toHaveLength(0)
      }),
    { git: true },
  )

  it.instance(
    "returns groups, archived state, and added artifacts with type filters",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        const session = yield* withSession({ title: "Artifact work" })
        yield* addMessage(session.id, "created a guide", {
          summary: {
            diffs: [{ file: "docs/guide.md", additions: 12, deletions: 0, status: "added" }],
          },
        })
        yield* SessionNs.Service.use((service) => service.setArchived({ sessionID: session.id, time: Date.now() }))

        const all = yield* SessionSearch.search({
          projectID: session.projectID,
          projectName: "Search Project",
          projectDirectory: test.directory,
          q: "guide",
          limit: 20,
        })
        expect(all.sessions.find((hit) => hit.sessionID === session.id)?.archived).toBe(true)
        expect(all.artifacts).toHaveLength(1)
        expect(all.artifacts[0]?.name).toBe("guide.md")
        expect(all.artifacts[0]?.kind).toBe("markdown")
        expect(all.totals.artifacts).toBe(1)

        yield* SessionNs.Service.use((service) => service.setArchived({ sessionID: session.id, time: undefined }))
        const restored = yield* SessionSearch.search({
          projectID: session.projectID,
          projectName: "Search Project",
          projectDirectory: test.directory,
          q: "guide",
          limit: 20,
        })
        expect(restored.sessions.find((hit) => hit.sessionID === session.id)?.archived).toBe(false)

        const markdown = yield* SessionSearch.search({
          projectID: session.projectID,
          projectName: "Search Project",
          projectDirectory: test.directory,
          q: "guide",
          kind: "artifact",
          artifactKinds: ["markdown"],
        })
        expect(markdown.artifacts).toHaveLength(1)
        expect(markdown.sessions).toHaveLength(0)

        const pdfOnly = yield* SessionSearch.search({
          projectID: session.projectID,
          projectName: "Search Project",
          projectDirectory: test.directory,
          q: "guide",
          kind: "artifact",
          artifactKinds: ["pdf"],
        })
        expect(pdfOnly.artifacts).toHaveLength(0)
      }),
    { git: true },
  )

  it.instance(
    "finds the project group and refreshes changed sessions",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        const session = yield* withSession({ title: "Refresh target" })
        yield* addMessage(session.id, "initial text")

        const first = yield* SessionSearch.search({
          projectID: session.projectID,
          projectName: "Search Project",
          projectDirectory: test.directory,
          q: "search project",
          kind: "group",
        })
        expect(first.groups).toHaveLength(1)
        expect(first.groups[0]?.sessionCount).toBeGreaterThanOrEqual(1)

        yield* addMessage(session.id, "needle after refresh")
        yield* SessionNs.Service.use((service) => service.touch(session.id))
        const refreshed = yield* SessionSearch.search({
          projectID: session.projectID,
          projectName: "Search Project",
          projectDirectory: test.directory,
          q: "needle after refresh",
        })
        expect(refreshed.sessions.map((hit) => hit.sessionID)).toContain(session.id)
      }),
    { git: true },
  )
})

afterEach(async () => {
  await disposeAllInstances()
})
