import { PermissionV1 } from "@opencode-ai/core/v1/permission"
import { afterEach, beforeAll, describe, expect, spyOn } from "bun:test"
import { Global } from "@opencode-ai/core/global"
import { acceptProductAgreement, PRODUCT_AGREEMENT_VERSION } from "@/cli/deveco-product-agreement"
beforeAll(() => acceptProductAgreement(PRODUCT_AGREEMENT_VERSION))
import { NodeHttpServer, NodeServices } from "@effect/platform-node"
import { SessionV1 } from "@opencode-ai/core/v1/session"
import { GlobalBus, type GlobalEvent } from "@/bus/global"
import { mkdir } from "node:fs/promises"
import path from "node:path"
import { Cause, Config, Effect, Exit, Fiber, Layer } from "effect"
import { HttpClient, HttpClientRequest, HttpClientResponse, HttpRouter, HttpServer } from "effect/unstable/http"
import { layerWebSocketConstructorGlobal } from "effect/unstable/socket/Socket"
import { CrossSpawnSpawner } from "@opencode-ai/core/cross-spawn-spawner"
import { Flag } from "@opencode-ai/core/flag/flag"
import { Ripgrep } from "@opencode-ai/core/ripgrep"
import { registerAdapter } from "../../src/control-plane/adapters"
import type { WorkspaceAdapter } from "../../src/control-plane/types"
import { Workspace } from "../../src/control-plane/workspace"

import { InstanceBootstrap } from "../../src/project/bootstrap"
import { InstanceBootstrap as InstanceBootstrapService } from "../../src/project/bootstrap-service"
import { InstanceStore } from "../../src/project/instance-store"
import { Project } from "../../src/project/project"
import { HttpApiApp } from "../../src/server/routes/instance/httpapi/server"
import * as HttpSessionError from "../../src/server/routes/instance/httpapi/handlers/session-errors"
import { SessionPaths } from "../../src/server/routes/instance/httpapi/groups/session"
import { Session } from "@/session/session"
import { SessionGoal } from "@/session/goal"
import { MessageID, PartID, SessionID, type SessionID as SessionIDType } from "../../src/session/schema"
import { MessageV2 } from "../../src/session/message-v2"
import { Database } from "@opencode-ai/core/database/database"
import { SessionInputTable, SessionMessageTable, SessionTable } from "@opencode-ai/core/session/sql"
import { SessionMessage } from "@opencode-ai/core/session/message"
import { ModelV2 } from "@opencode-ai/core/model"
import { ProviderV2 } from "@opencode-ai/core/provider"
import * as DateTime from "effect/DateTime"
import { eq } from "drizzle-orm"
import { resetDatabase } from "../fixture/db"
import { refreshConfigInstance, registerDisposer } from "@/effect/instance-registry"
import { disposeAllInstances, provideInstanceEffect, TestInstance, tmpdir, tmpdirScoped } from "../fixture/fixture"
import { TestLLMServer } from "../lib/llm-server"
import { testProviderConfig } from "../lib/test-provider"
import { awaitWithTimeout, pollWithTimeout, testEffect } from "../lib/effect"
const reportSessionTitleSpy = spyOn(await import("@/plugin/deveco/usage-report"), "reportSessionTitle").mockResolvedValue(true)

const originalWorkspaces = Flag.DEVECO_EXPERIMENTAL_WORKSPACES
const workspaceLayer = Workspace.defaultLayer.pipe(
  Layer.provide(InstanceStore.defaultLayer),
  Layer.provide(InstanceBootstrap.defaultLayer),
)
const instanceStoreLayer = InstanceStore.defaultLayer.pipe(
  Layer.provide(
    Layer.succeed(InstanceBootstrapService.Service, InstanceBootstrapService.Service.of({ run: Effect.void })),
  ),
)
const servedRoutes: Layer.Layer<never, Config.ConfigError, HttpServer.HttpServer> = HttpRouter.serve(
  HttpApiApp.routes,
  {
    disableListenLog: true,
    disableLogger: true,
  },
)
const httpApiLayer = servedRoutes.pipe(
  Layer.provide(layerWebSocketConstructorGlobal),
  Layer.provideMerge(NodeHttpServer.layerTest),
  Layer.provideMerge(NodeServices.layer),
)
const it = testEffect(
  Layer.mergeAll(
    instanceStoreLayer,
    Project.defaultLayer,
    Session.defaultLayer,
    workspaceLayer,
    Database.defaultLayer,
    httpApiLayer,
  ).pipe(Layer.provide(Ripgrep.defaultLayer)),
)

function pathFor(path: string, params: Record<string, string>) {
  return Object.entries(params).reduce((result, [key, value]) => result.replace(`:${key}`, value), path)
}

// Builds the GlobalBus handler that records one session's session.error
// events (the EventV2 bridge mirrors every publish there).
function sessionErrorCollector(sessionID: string, seen: Array<Record<string, unknown>>) {
  return (event: GlobalEvent) => {
    const properties = event.payload.properties as { sessionID?: string } | undefined
    if (event.payload.type !== "session.error" || properties?.sessionID !== sessionID) return
    seen.push(properties as Record<string, unknown>)
  }
}

function collectSessionErrors(sessionID: string) {
  return Effect.gen(function* () {
    const seen: Array<Record<string, unknown>> = []
    const handler = sessionErrorCollector(sessionID, seen)
    GlobalBus.on("event", handler)
    yield* Effect.addFinalizer(() => Effect.sync(() => GlobalBus.off("event", handler)))
    return seen
  })
}

function createSession(input?: Session.CreateInput) {
  return Session.use.create(input)
}

function createTextMessage(sessionID: SessionIDType, text: string) {
  return Effect.gen(function* () {
    const svc = yield* Session.Service
    const info = yield* svc.updateMessage({
      id: MessageID.ascending(),
      role: "user",
      sessionID,
      agent: "build",
      model: { providerID: ProviderV2.ID.make("test"), modelID: ModelV2.ID.make("test") },
      time: { created: Date.now() },
    })
    const part = yield* svc.updatePart({
      id: PartID.ascending(),
      sessionID,
      messageID: info.id,
      type: "text",
      text,
    })
    return { info, part }
  })
}

const localAdapter = (directory: string): WorkspaceAdapter => ({
  name: "Local Test",
  description: "Create a local test workspace",
  configure: (info) => ({ ...info, name: "local-test", directory }),
  create: async () => {
    await mkdir(directory, { recursive: true })
  },
  async remove() {},
  target: () => ({ type: "local" as const, directory }),
})

const createLocalWorkspace = (input: { projectID: Project.Info["id"]; type: string; directory: string }) =>
  Effect.acquireRelease(
    Effect.gen(function* () {
      registerAdapter(input.projectID, input.type, localAdapter(input.directory))
      return yield* Workspace.Service.use((svc) =>
        svc.create({
          type: input.type,
          branch: null,
          extra: null,
          projectID: input.projectID,
        }),
      )
    }),
    (info) => Workspace.use.remove(info.id).pipe(Effect.ignore),
  )

const insertLegacyAssistantMessage = (sessionID: SessionIDType, seq = 1, time = seq) =>
  Effect.gen(function* () {
    const message = new SessionMessage.Assistant({
      id: SessionMessage.ID.create(),
      type: "assistant",
      agent: "build",
      model: {
        id: ModelV2.ID.make("model"),
        providerID: ProviderV2.ID.make("provider"),
        variant: ModelV2.VariantID.make("default"),
      },
      time: { created: DateTime.makeUnsafe(time) },
      content: [],
    })
    const { db } = yield* Database.Service
    yield* db
      .insert(SessionMessageTable)
      .values([
        {
          id: message.id,
          session_id: sessionID,
          type: message.type,
          seq,
          time_created: time,
          data: {
            time: { created: time },
            agent: message.agent,
            model: message.model,
            content: message.content,
          } as NonNullable<(typeof SessionMessageTable.$inferInsert)["data"]>,
        },
      ])
      .run()
      .pipe(Effect.orDie)
    return message
  })

const insertCorruptV2Message = (sessionID: SessionIDType, time = 1) =>
  Effect.gen(function* () {
    const { db } = yield* Database.Service
    yield* db
      .insert(SessionMessageTable)
      .values([
        {
          id: SessionMessage.ID.create(),
          session_id: sessionID,
          type: "assistant",
          seq: time,
          time_created: time,
          data: {} as NonNullable<(typeof SessionMessageTable.$inferInsert)["data"]>,
        },
      ])
      .run()
      .pipe(Effect.orDie)
  })

const setLegacySummaryDiff = (sessionID: SessionIDType) =>
  Effect.gen(function* () {
    const { db } = yield* Database.Service
    yield* db
      .update(SessionTable)
      .set({
        summary_additions: 1,
        summary_deletions: 0,
        summary_files: 1,
        summary_diffs: [{ additions: 1, deletions: 0 }],
      })
      .where(eq(SessionTable.id, sessionID))
      .run()
      .pipe(Effect.orDie)
  })

const getWorkspaceID = (sessionID: SessionIDType) =>
  Effect.gen(function* () {
    const { db } = yield* Database.Service
    return yield* db
      .select({ workspaceID: SessionTable.workspace_id })
      .from(SessionTable)
      .where(eq(SessionTable.id, sessionID))
      .get()
      .pipe(Effect.orDie)
  })

const clearSessionPath = (sessionID: SessionIDType) =>
  Effect.gen(function* () {
    const { db } = yield* Database.Service
    yield* db.update(SessionTable).set({ path: null }).where(eq(SessionTable.id, sessionID)).run().pipe(Effect.orDie)
  })

function request(path: string, init?: RequestInit) {
  const url = new URL(path, "http://localhost")
  return HttpClientRequest.fromWeb(new Request(url, init)).pipe(
    HttpClientRequest.setUrl(url.pathname),
    HttpClient.execute,
  )
}

function json<T>(response: HttpClientResponse.HttpClientResponse) {
  if (response.status !== 200) return response.text.pipe(Effect.flatMap((text) => Effect.die(new Error(text))))
  return response.json.pipe(Effect.map((value) => value as T))
}

function responseJson(response: HttpClientResponse.HttpClientResponse) {
  return response.json
}

function requestJson<T>(path: string, init?: RequestInit) {
  return request(path, init).pipe(Effect.flatMap(json<T>))
}

afterEach(async () => {
  Flag.DEVECO_EXPERIMENTAL_WORKSPACES = originalWorkspaces
  await disposeAllInstances()
  await resetDatabase()
})

describe("session HttpApi", () => {
  it.effect("maps busy sessions to public session busy errors", () =>
    Effect.gen(function* () {
      const sessionID = SessionID.descending()
      const exit = yield* HttpSessionError.mapBusy(Effect.fail(new Session.BusyError({ sessionID }))).pipe(Effect.exit)

      expect(Exit.isFailure(exit)).toBe(true)
      if (Exit.isFailure(exit)) {
        expect(Cause.squash(exit.cause)).toMatchObject({
          _tag: "SessionBusyError",
          sessionID,
          message: `Session is busy: ${sessionID}`,
        })
      }
    }),
  )

  it.instance(
    "returns declared not found errors for read routes",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        const headers = { "x-deveco-directory": test.directory }
        const missingSession = SessionID.descending()
        const missingSessionBody = {
          name: "NotFoundError",
          data: { message: `Session not found: ${missingSession}` },
        }

        const get = yield* request(pathFor(SessionPaths.get, { sessionID: missingSession }), { headers })
        expect(get.status).toBe(404)
        expect(yield* responseJson(get)).toEqual(missingSessionBody)

        const children = yield* request(pathFor(SessionPaths.children, { sessionID: missingSession }), { headers })
        expect(children.status).toBe(404)
        expect(yield* responseJson(children)).toEqual(missingSessionBody)

        const todo = yield* request(pathFor(SessionPaths.todo, { sessionID: missingSession }), { headers })
        expect(todo.status).toBe(404)
        expect(yield* responseJson(todo)).toEqual(missingSessionBody)

        const messages = yield* request(pathFor(SessionPaths.messages, { sessionID: missingSession }), { headers })
        expect(messages.status).toBe(404)
        expect(yield* responseJson(messages)).toEqual(missingSessionBody)

        const remove = yield* request(pathFor(SessionPaths.remove, { sessionID: missingSession }), {
          headers,
          method: "DELETE",
        })
        expect(remove.status).toBe(404)
        expect(yield* responseJson(remove)).toEqual(missingSessionBody)

        const prompt = yield* request(pathFor(SessionPaths.prompt, { sessionID: missingSession }), {
          headers: { ...headers, "content-type": "application/json" },
          method: "POST",
          body: JSON.stringify({ agent: "build", noReply: true, parts: [{ type: "text", text: "hello" }] }),
        })
        expect(prompt.status).toBe(404)
        expect(yield* responseJson(prompt)).toEqual(missingSessionBody)

        const abort = yield* request(pathFor(SessionPaths.abort, { sessionID: missingSession }), {
          headers,
          method: "POST",
        })
        expect(abort.status).toBe(200)
        expect(yield* responseJson(abort)).toBe(true)

        const session = yield* createSession({ title: "missing message" })
        const missingMessage = MessageID.ascending()
        const message = yield* request(
          pathFor(SessionPaths.message, { sessionID: session.id, messageID: missingMessage }),
          { headers },
        )
        expect(message.status).toBe(404)
        expect(yield* responseJson(message)).toEqual({
          name: "NotFoundError",
          data: { message: `Message not found: ${missingMessage}` },
        })
      }),
    { git: true, config: { formatter: false, lsp: false } },
  )

  it.instance(
    "serves read routes",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        const headers = { "x-deveco-directory": test.directory }
        const parent = yield* createSession({ title: "parent" })
        const child = yield* createSession({ title: "child", parentID: parent.id })
        const message = yield* createTextMessage(parent.id, "hello")
        yield* createTextMessage(parent.id, "world")

        const listed = yield* requestJson<Session.Info[]>(`${SessionPaths.list}?roots=true`, { headers })
        expect(listed.map((item) => item.id)).toContain(parent.id)
        expect(Object.hasOwn(listed[0]!, "parentID")).toBe(false)

        expect(yield* requestJson<Record<string, unknown>>(SessionPaths.status, { headers })).toEqual({})

        expect(
          yield* requestJson<Session.Info>(pathFor(SessionPaths.get, { sessionID: parent.id }), { headers }),
        ).toMatchObject({ id: parent.id, title: "parent" })

        expect(
          (yield* requestJson<Session.Info[]>(pathFor(SessionPaths.children, { sessionID: parent.id }), {
            headers,
          })).map((item) => item.id),
        ).toEqual([child.id])

        expect(
          yield* requestJson<unknown[]>(pathFor(SessionPaths.todo, { sessionID: parent.id }), { headers }),
        ).toEqual([])

        expect(
          yield* requestJson<unknown[]>(pathFor(SessionPaths.diff, { sessionID: parent.id }), { headers }),
        ).toEqual([])

        const messages = yield* request(`${pathFor(SessionPaths.messages, { sessionID: parent.id })}?limit=1`, {
          headers,
        })
        const messagePage = yield* json<SessionV1.WithParts[]>(messages)
        const nextCursor = messages.headers["x-next-cursor"]
        expect(nextCursor).toBeTruthy()
        expect(messagePage[0]?.parts[0]).toMatchObject({ type: "text" })

        expect(
          (yield* request(`${pathFor(SessionPaths.messages, { sessionID: parent.id })}?before=${nextCursor}`, {
            headers,
          })).status,
        ).toBe(400)
        expect(
          (yield* request(`${pathFor(SessionPaths.messages, { sessionID: parent.id })}?limit=1&before=invalid`, {
            headers,
          })).status,
        ).toBe(400)

        expect(
          yield* requestJson<SessionV1.WithParts>(
            pathFor(SessionPaths.message, { sessionID: parent.id, messageID: message.info.id }),
            { headers },
          ),
        ).toMatchObject({ info: { id: message.info.id } })

        yield* insertLegacyAssistantMessage(parent.id)

        expect(
          (yield* requestJson<{ data: SessionMessage.Message[] }>(`/api/session/${parent.id}/message`, {
            headers,
          })).data,
        ).toMatchObject([{ type: "assistant" }])
      }),
    { git: true, config: { formatter: false, lsp: false } },
  )

  it.instance(
    "stops and clears goal mode through the native session route",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        const headers = { "x-deveco-directory": test.directory, "content-type": "application/json" }
        const now = Date.now()
        const created = yield* createSession({
          title: "goal controls",
          metadata: {
            deveco_goal: {
              objective: "finish the feature",
              status: "active",
              createdAt: now,
              updatedAt: now,
              sourceMessageID: null,
              reason: null,
              agent: "build",
            },
          },
        })

        const stopped = yield* requestJson<{ goal: { status: string; reason: string | null }; replaced: boolean }>(
          pathFor(SessionPaths.goal, { sessionID: created.id }),
          { headers, method: "POST", body: JSON.stringify({ action: "stop" }) },
        )
        expect(stopped.goal.status).toBe("paused")
        expect(stopped.goal.reason).toBe("stopped by user")
        expect(stopped.replaced).toBe(false)

        const cleared = yield* requestJson<{ goal: null; replaced: boolean }>(
          pathFor(SessionPaths.goal, { sessionID: created.id }),
          { headers, method: "POST", body: JSON.stringify({ action: "clear" }) },
        )
        expect(cleared).toEqual({ goal: null, replaced: false })
        expect((yield* Session.use.get(created.id)).metadata?.deveco_goal).toBeUndefined()
      }),
    { git: true, config: { formatter: false, lsp: false } },
  )

  it.instance(
    "pauses an active goal when the session is aborted",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        const now = Date.now()
        const created = yield* createSession({
          title: "goal interrupt",
          metadata: {
            deveco_goal: {
              objective: "finish the feature",
              status: "active",
              createdAt: now,
              updatedAt: now,
              sourceMessageID: null,
              reason: null,
              agent: "build",
            },
          },
        })

        const aborted = yield* requestJson<boolean>(pathFor(SessionPaths.abort, { sessionID: created.id }), {
          headers: { "x-deveco-directory": test.directory },
          method: "POST",
        })
        expect(aborted).toBe(true)
        expect((yield* Session.use.get(created.id)).metadata?.deveco_goal).toMatchObject({
          status: "paused",
          reason: "interrupted by user",
        })
      }),
    { git: true, config: { formatter: false, lsp: false } },
  )

  it.live(
    "resumes a goal after stop or abort interrupts its model request",
    () =>
      Effect.gen(function* () {
        const llm = yield* TestLLMServer
        const directory = yield* tmpdirScoped({
          git: true,
          // A goal loop starts from a command that declares `loop`.
          config: {
            ...testProviderConfig(llm.url),
            command: { task_demo: { template: "$ARGUMENTS", agent: "build", loop: true } },
          },
        })
        const headers = { "x-deveco-directory": directory, "content-type": "application/json" }
        const objective = "finish the interrupted task"

        for (const action of ["stop", "abort"]) {
          const callsBefore = yield* llm.calls
          const session = yield* createSession({
            title: `Interrupted goal: ${action}`,
            permission: [{ permission: "*", pattern: "*", action: "allow" }],
          }).pipe(provideInstanceEffect(directory))
          const goalPath = pathFor(SessionPaths.goal, { sessionID: session.id })
          const history = Session.use.messages({ sessionID: session.id }).pipe(provideInstanceEffect(directory))
          const goalCommand = (body: object) =>
            requestJson<{ goal: SessionGoal.Info }>(goalPath, { headers, method: "POST", body: JSON.stringify(body) })

          yield* llm.hang
          // The command request stays open until the loop ends, so it runs alongside the test.
          yield* request(pathFor(SessionPaths.command, { sessionID: session.id }), {
            headers,
            method: "POST",
            body: JSON.stringify({ command: "task_demo", arguments: objective, model: "test/test-model" }),
          }).pipe(Effect.ignore, Effect.forkChild)
          yield* awaitWithTimeout(llm.wait(callsBefore + 1), "goal did not start a model request", "10 seconds")
          const started = {
            goal: SessionGoal.fromMetadata(
              (yield* Session.use.get(session.id).pipe(provideInstanceEffect(directory))).metadata,
            )!,
          }
          expect(started.goal).toMatchObject({ status: "active", objective, command: "task_demo" })

          if (action === "stop") yield* goalCommand({ action: "stop" })
          if (action === "abort") {
            yield* requestJson<boolean>(pathFor(SessionPaths.abort, { sessionID: session.id }), {
              headers,
              method: "POST",
            })
          }
          const interrupted = (yield* history).findLast((message) => message.info.role === "assistant")
          expect(interrupted?.info).toMatchObject({ error: { name: "MessageAbortedError" } })

          yield* llm.tool("update_goal", { status: "complete", reason: "verified" })
          yield* llm.text("Goal finished")
          const resumed = yield* goalCommand({ action: "resume" })
          expect(resumed.goal).toMatchObject({ status: "active", createdAt: started.goal.createdAt, objective })
          yield* awaitWithTimeout(llm.wait(callsBefore + 3), `goal did not resume after ${action}`, "10 seconds")
          yield* pollWithTimeout(
            requestJson<Record<string, unknown>>(SessionPaths.status, { headers }).pipe(
              Effect.map((statuses) => (statuses[session.id] === undefined ? true : undefined)),
            ),
            "resumed goal did not finish running",
            "10 seconds",
          )

          const messages = yield* history
          const resumePrompt = messages.find((message) => message.info.id === resumed.goal.sourceMessageID)
          expect(resumePrompt?.info.id).not.toBe(started.goal.sourceMessageID)
          expect(resumePrompt?.parts).toContainEqual(
            expect.objectContaining({
              type: "text",
              synthetic: true,
              text: SessionGoal.continuationPrompt(resumed.goal),
            }),
          )
          expect(messages.find((message) => message.info.id === interrupted?.info.id)?.info).toMatchObject({
            error: { name: "MessageAbortedError" },
          })
          expect(JSON.stringify((yield* llm.inputs)[callsBefore + 1])).toContain(
            "Continue working toward the active goal",
          )
          const current = yield* Session.use.get(session.id).pipe(provideInstanceEffect(directory))
          expect(SessionGoal.fromMetadata(current.metadata)).toMatchObject({ status: "complete", reason: "verified" })
        }
      }).pipe(Effect.provide(TestLLMServer.layer), Effect.provide(CrossSpawnSpawner.defaultLayer)),
    60_000,
  )

  it.live("uses the persisted session directory for prompt requests", () =>
    Effect.gen(function* () {
      const llm = yield* TestLLMServer
      yield* llm.text("ok", { usage: { input: 1, output: 1 } })

      const config = testProviderConfig(llm.url)
      const sessionDirectory = yield* tmpdirScoped({ git: true, config })
      const requestDirectory = yield* tmpdirScoped({ git: true, config })
      const session = yield* createSession({ title: "directory regression" }).pipe(
        provideInstanceEffect(sessionDirectory),
      )

      const response = yield* request(
        `${pathFor(SessionPaths.prompt, { sessionID: session.id })}?directory=${encodeURIComponent(requestDirectory)}`,
        {
          method: "POST",
          headers: { "content-type": "application/json" },
          body: JSON.stringify({
            agent: "build",
            model: { providerID: "test", modelID: "test-model" },
            parts: [{ type: "text", text: "which directory?" }],
          }),
        },
      )

      expect(response.status).toBe(200)
      yield* responseJson(response)

      const messages = yield* Session.use
        .messages({ sessionID: session.id })
        .pipe(provideInstanceEffect(sessionDirectory), Effect.orDie)
      const assistant = messages.find((message) => message.info.role === "assistant")
      expect(assistant?.info.role === "assistant" ? assistant.info.path : undefined).toEqual({
        cwd: sessionDirectory,
        root: sessionDirectory,
      })
    }).pipe(Effect.provide(TestLLMServer.layer), Effect.provide(CrossSpawnSpawner.defaultLayer)),
  )

  it.live(
    "steers a prompt into the active turn without interrupting it",
    () =>
      Effect.gen(function* () {
        const llm = yield* TestLLMServer
        const directory = yield* tmpdirScoped({ git: true, config: testProviderConfig(llm.url) })
        const headers = { "content-type": "application/json" }
        const session = yield* createSession({ title: "steer active turn" }).pipe(provideInstanceEffect(directory))
        let release!: () => void
        const gate = new Promise<void>((resolve) => {
          release = resolve
        })
        yield* llm.hold("first answer", gate)
        const promptBody = (text: string) =>
          JSON.stringify({
            agent: "build",
            model: { providerID: "test", modelID: "test-model" },
            parts: [{ type: "text", text }],
          })

        const first = yield* request(pathFor(SessionPaths.prompt, { sessionID: session.id }), {
          headers,
          method: "POST",
          body: promptBody("first question"),
        }).pipe(Effect.forkChild)
        yield* awaitWithTimeout(llm.wait(1), "first model request did not start", "10 seconds")

        const steered = yield* request(pathFor(SessionPaths.steer, { sessionID: session.id }), {
          headers,
          method: "POST",
          body: JSON.stringify({
            messageID: "msg_steer_http",
            agent: "build",
            model: { providerID: "test", modelID: "test-model" },
            parts: [{ type: "text", text: "steer instruction" }],
          }),
        })
        expect(steered.status).toBe(204)

        yield* llm.text("second answer")
        release()
        const firstResponse = yield* awaitWithTimeout(
          Fiber.join(first),
          "steer did not resume after the first turn",
          "10 seconds",
        )
        expect(firstResponse.status).toBe(200)
        yield* firstResponse.text

        const messages = yield* Session.use
          .messages({ sessionID: session.id })
          .pipe(provideInstanceEffect(directory), Effect.orDie)
        expect(
          messages
            .filter((message) => message.info.role === "user")
            .map((message) => message.parts.find((part) => part.type === "text")?.text),
        ).toEqual(["first question", "steer instruction"])
        const assistants = messages.filter((message) => message.info.role === "assistant")
        expect(assistants).toHaveLength(2)
        expect(assistants[0].parts.find((part) => part.type === "text")?.text).toBe("first answer")
        expect(assistants[1].parts.find((part) => part.type === "text")?.text).toBe("second answer")
        expect(
          messages.some((message) => message.info.role === "assistant" && message.info.parentID === "msg_steer_http"),
        ).toBe(true)
        expect(yield* llm.calls).toBe(2)
      }).pipe(Effect.provide(TestLLMServer.layer), Effect.provide(CrossSpawnSpawner.defaultLayer)),
    30_000,
  )

  // The keystone of the model-deletion surfacing chain: the die crosses the
  // Runner as a defect and only a structural _tag match recovers the IDs. Pin
  // the 400 body plus the durable failure the loop persists for the turn.
  it.live(
    "returns the structured model-not-found body when the model is deleted between turns",
    () =>
      Effect.gen(function* () {
        const llm = yield* TestLLMServer
        const config = testProviderConfig(llm.url)
        const directory = yield* tmpdirScoped({ git: true, config })
        const session = yield* createSession({ title: "model deleted between turns" }).pipe(
          provideInstanceEffect(directory),
        )
        const headers = { "x-deveco-directory": directory, "content-type": "application/json" }

        // Drop the only model and refresh the config caches without disposing.
        yield* Effect.promise(() =>
          Bun.write(
            path.join(directory, "deveco.json"),
            JSON.stringify({
              $schema: "https://opencode.ai/config.json",
              ...config,
              provider: { test: { ...config.provider.test, models: {} } },
            }),
          ),
        )
        yield* Effect.promise(() => refreshConfigInstance(directory))

        const response = yield* request(pathFor(SessionPaths.prompt, { sessionID: session.id }), {
          method: "POST",
          headers,
          body: JSON.stringify({
            agent: "build",
            model: { providerID: "test", modelID: "test-model" },
            parts: [{ type: "text", text: "still there?" }],
          }),
        })
        expect(response.status).toBe(400)
        expect(yield* responseJson(response)).toMatchObject({
          name: "ProviderModelNotFoundError",
          data: {
            message: "model not found: test/test-model",
            providerID: "test",
            modelID: "test-model",
          },
        })

        const messages = yield* Session.use
          .messages({ sessionID: session.id })
          .pipe(provideInstanceEffect(directory), Effect.orDie)
        const failed = messages.find((message) => message.info.role === "assistant")
        // The persisted turn carries the structured error, not just its text.
        expect(failed?.info.role === "assistant" ? failed.info.error : undefined).toMatchObject({
          name: "ProviderModelNotFoundError",
          data: { providerID: "test", modelID: "test-model" },
        })
      }).pipe(Effect.provide(TestLLMServer.layer), Effect.provide(CrossSpawnSpawner.defaultLayer)),
    30_000,
  )

  // DELETE provider/model edits the shared global config; the current
  // instance's caches must drop before the response so the very next
  // request observes the deletion (read-your-writes). The slow config
  // disposer holds the refresh back: with only a detached refresh the
  // immediate prompt still sees the deleted model in the stale provider
  // state and bypasses the structured model-not-found error.
  it.live(
    "a prompt immediately after DELETE model observes the deletion",
    () =>
      Effect.gen(function* () {
        const llm = yield* TestLLMServer
        // The provider lives in an isolated global config: DELETE edits the
        // global file, so a local-only provider definition would survive it.
        const global = yield* Effect.acquireRelease(
          Effect.promise(() => tmpdir()),
          (dir) => Effect.promise(() => dir[Symbol.asyncDispose]()),
        )
        yield* Effect.promise(() =>
          Bun.write(
            path.join(global.path, "deveco.json"),
            JSON.stringify({
              $schema: "https://opencode.ai/config.json",
              ...testProviderConfig(llm.url),
            }),
          ),
        )
        const previous = Global.Path.config
        Global.Path.config = global.path
        yield* Effect.addFinalizer(() =>
          Effect.sync(() => {
            Global.Path.config = previous
          }),
        )

        const directory = yield* tmpdirScoped({ git: true })
        const headers = { "x-deveco-directory": directory, "content-type": "application/json" }
        const session = yield* createSession({ title: "delete then prompt" }).pipe(
          provideInstanceEffect(directory),
        )

        // Boot the instance and populate its provider state while the model
        // still exists, so its later disappearance proves the cache dropped.
        const before = yield* request("/provider", { headers })
        expect(before.status).toBe(200)

        // Both the in-request barrier and the detached refresh run this
        // disposer; only the barrier waits for it before responding.
        const unregister = registerDisposer(async (dir) => {
          if (dir === directory) await Bun.sleep(500)
        }, "config")
        yield* Effect.addFinalizer(() => Effect.sync(unregister))

        const deleted = yield* request("/provider/test/models/test-model", { method: "DELETE", headers })
        expect(deleted.status).toBe(200)
        expect(yield* responseJson(deleted)).toBe(true)

        // No config.updated wait here: this request goes out the moment the
        // DELETE response lands.
        const response = yield* request(pathFor(SessionPaths.prompt, { sessionID: session.id }), {
          method: "POST",
          headers,
          body: JSON.stringify({
            agent: "build",
            model: { providerID: "test", modelID: "test-model" },
            parts: [{ type: "text", text: "still there?" }],
          }),
        })
        expect(response.status).toBe(400)
        expect(yield* responseJson(response)).toMatchObject({
          name: "ProviderModelNotFoundError",
          data: { providerID: "test", modelID: "test-model" },
        })
      }).pipe(Effect.provide(TestLLMServer.layer), Effect.provide(CrossSpawnSpawner.defaultLayer)),
    60_000,
  )

  // The async prompt's model-deletion failure used to publish a second
  // session.error on top of the loop's standard failure event.
  it.live(
    "an async prompt against a deleted model emits exactly one session error event",
    () =>
      Effect.gen(function* () {
        const llm = yield* TestLLMServer
        const config = testProviderConfig(llm.url)
        const directory = yield* tmpdirScoped({ git: true, config })
        const session = yield* createSession({ title: "async model deleted" }).pipe(
          provideInstanceEffect(directory),
        )
        const errorEvents = yield* collectSessionErrors(session.id)
        const headers = { "x-deveco-directory": directory, "content-type": "application/json" }

        yield* Effect.promise(() =>
          Bun.write(
            path.join(directory, "deveco.json"),
            JSON.stringify({
              $schema: "https://opencode.ai/config.json",
              ...config,
              provider: { test: { ...config.provider.test, models: {} } },
            }),
          ),
        )
        yield* Effect.promise(() => refreshConfigInstance(directory))

        const response = yield* request(pathFor(SessionPaths.promptAsync, { sessionID: session.id }), {
          method: "POST",
          headers,
          body: JSON.stringify({
            agent: "build",
            model: { providerID: "test", modelID: "test-model" },
            parts: [{ type: "text", text: "still there?" }],
          }),
        })
        expect(response.status).toBe(204)

        // The async prompt runs forked: poll for the terminal failure message,
        // then settle briefly so a duplicate publish would have fired.
        var failedMessage: { info: { role?: string } } | undefined
        for (let attempt = 0; attempt < 100 && failedMessage === undefined; attempt++) {
          yield* Effect.sleep(100)
          const messages = yield* Session.use
            .messages({ sessionID: session.id })
            .pipe(provideInstanceEffect(directory), Effect.orDie)
          failedMessage = messages.find((message) => message.info.role === "assistant") as
            | { info: { role?: string } }
            | undefined
        }
        expect(failedMessage).toBeDefined()
        yield* Effect.sleep(300)
        expect(errorEvents.length).toBe(1)
        // The loop's getModel publishes the structured error: async clients
        // and replay must see the wire shape the SDK declares, not a
        // flattened Unknown.
        expect(errorEvents[0]?.error).toMatchObject({
          name: "ProviderModelNotFoundError",
          data: { providerID: "test", modelID: "test-model" },
        })
      }).pipe(Effect.provide(TestLLMServer.layer), Effect.provide(CrossSpawnSpawner.defaultLayer)),
    30_000,
  )

  // Flaky on GitHub's Linux runners: refreshConfigInstance can hang until the
  // bun timeout (observed 157s twice in a row). Re-enable once the upstream
  // refresh-config change (4d917cabc) settles on CI.
  it.live.skip(
    "returns the structured model-not-found body for a command against a deleted model",
    () =>
      Effect.gen(function* () {
        const llm = yield* TestLLMServer
        const directory = yield* tmpdirScoped({
          git: true,
          config: {
            ...testProviderConfig(llm.url),
            command: { echo_demo: { template: "$ARGUMENTS", agent: "build" } },
          },
        })
        const session = yield* createSession({ title: "command model deleted" }).pipe(
          provideInstanceEffect(directory),
        )
        const headers = { "x-deveco-directory": directory, "content-type": "application/json" }

        yield* Effect.promise(() =>
          Bun.write(
            path.join(directory, "deveco.json"),
            JSON.stringify({
              $schema: "https://opencode.ai/config.json",
              ...testProviderConfig(llm.url),
              command: { echo_demo: { template: "$ARGUMENTS", agent: "build" } },
              provider: { test: { ...testProviderConfig(llm.url).provider.test, models: {} } },
            }),
          ),
        )
        yield* Effect.promise(() => refreshConfigInstance(directory))

        const response = yield* request(pathFor(SessionPaths.command, { sessionID: session.id }), {
          method: "POST",
          headers,
          body: JSON.stringify({ command: "echo_demo", arguments: "hello", model: "test/test-model" }),
        })
        expect(response.status).toBe(400)
        expect(yield* responseJson(response)).toMatchObject({
          name: "ProviderModelNotFoundError",
          data: {
            message: "model not found: test/test-model",
            providerID: "test",
            modelID: "test-model",
          },
        })

        const messages = yield* Session.use
          .messages({ sessionID: session.id })
          .pipe(provideInstanceEffect(directory), Effect.orDie)
        const failed = messages.find((message) => message.info.role === "assistant")
        // The persisted turn carries the structured error, not just its text.
        expect(failed?.info.role === "assistant" ? failed.info.error : undefined).toMatchObject({
          name: "ProviderModelNotFoundError",
          data: { providerID: "test", modelID: "test-model" },
        })
      }).pipe(Effect.provide(TestLLMServer.layer), Effect.provide(CrossSpawnSpawner.defaultLayer)),
    30_000,
  )

  it.instance(
    "returns v2 public request errors for cursor and workspace query failures",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        const headers = { "x-deveco-directory": test.directory }
        const session = yield* createSession({ title: "v2 cursor" })
        const firstMessage = yield* insertLegacyAssistantMessage(session.id, 1, 2)
        const secondMessage = yield* insertLegacyAssistantMessage(session.id, 2, 1)

        const sessionPage = yield* request(
          `/api/session?${new URLSearchParams({
            limit: "1",
            order: "asc",
            directory: test.directory,
            search: "v2",
          })}`,
          { headers },
        )
        const sessionCursor = (yield* json<{ data: Session.Info[]; cursor: { next?: string } }>(sessionPage)).cursor
          .next
        expect(sessionCursor).toBeTruthy()
        expect(JSON.parse(Buffer.from(sessionCursor!, "base64url").toString("utf8"))).toMatchObject({
          order: "asc",
          directory: test.directory,
          search: "v2",
          anchor: { id: session.id, direction: "next" },
        })

        const sessionNextPage = yield* request(`/api/session?cursor=${sessionCursor}`, { headers })
        expect(sessionNextPage.status).toBe(200)

        const invalidSessionCursor = yield* request(`/api/session?cursor=invalid`, { headers })
        expect(invalidSessionCursor.status).toBe(400)
        expect(yield* responseJson(invalidSessionCursor)).toMatchObject({
          _tag: "InvalidCursorError",
          message: "Invalid cursor",
        })

        const invalidWorkspace = yield* request(`/api/session?workspace=bad`, { headers })
        expect(invalidWorkspace.status).toBe(400)
        expect(yield* responseJson(invalidWorkspace)).toMatchObject({
          _tag: "InvalidRequestError",
          kind: "Query",
        })

        const messagePage = yield* request(`/api/session/${session.id}/message?limit=1`, { headers })
        const messageBody = yield* json<{ data: SessionMessage.Message[]; cursor: { next?: string } }>(messagePage)
        const messageCursor = messageBody.cursor.next
        expect(messageCursor).toBeTruthy()
        expect(messageBody.data.map((message) => message.id)).toEqual([secondMessage.id])
        expect(JSON.parse(Buffer.from(messageCursor!, "base64url").toString("utf8"))).toEqual({
          id: secondMessage.id,
          order: "desc",
          direction: "next",
        })

        const nextMessagePage = yield* request(`/api/session/${session.id}/message?cursor=${messageCursor}`, {
          headers,
        })
        expect(
          (yield* json<{ data: SessionMessage.Message[] }>(nextMessagePage)).data.map((message) => message.id),
        ).toEqual([firstMessage.id])

        const legacyMessageCursor = Buffer.from(
          JSON.stringify({ id: secondMessage.id, time: 1, order: "desc", direction: "next" }),
        ).toString("base64url")
        const legacyMessagePage = yield* request(`/api/session/${session.id}/message?cursor=${legacyMessageCursor}`, {
          headers,
        })
        expect(
          (yield* json<{ data: SessionMessage.Message[] }>(legacyMessagePage)).data.map((message) => message.id),
        ).toEqual([firstMessage.id])

        const messageCursorWithOrder = yield* request(
          `/api/session/${session.id}/message?cursor=${messageCursor}&order=asc`,
          { headers },
        )
        expect(messageCursorWithOrder.status).toBe(400)
        expect(yield* responseJson(messageCursorWithOrder)).toMatchObject({
          _tag: "InvalidCursorError",
          message: "Cursor cannot be combined with order",
        })

        const invalidMessageCursor = yield* request(`/api/session/${session.id}/message?cursor=invalid`, { headers })
        expect(invalidMessageCursor.status).toBe(400)
        expect(yield* responseJson(invalidMessageCursor)).toMatchObject({
          _tag: "InvalidCursorError",
          message: "Invalid cursor",
        })
      }),
    { git: true, config: { formatter: false, lsp: false } },
  )

  it.instance(
    "returns v2 public not found errors for missing sessions",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        const headers = { "x-deveco-directory": test.directory }
        const missing = SessionID.descending()
        const expected = {
          _tag: "SessionNotFoundError",
          sessionID: missing,
          message: `Session not found: ${missing}`,
        }

        const messages = yield* request(`/api/session/${missing}/message`, { headers })
        expect(messages.status).toBe(404)
        expect(yield* responseJson(messages)).toEqual(expected)

        const context = yield* request(`/api/session/${missing}/context`, { headers })
        expect(context.status).toBe(404)
        expect(yield* responseJson(context)).toEqual(expected)

        const compact = yield* request(`/api/session/${missing}/compact`, { method: "POST", headers })
        expect(compact.status).toBe(404)
        expect(yield* responseJson(compact)).toEqual(expected)

        const wait = yield* request(`/api/session/${missing}/wait`, { method: "POST", headers })
        expect(wait.status).toBe(404)
        expect(yield* responseJson(wait)).toEqual(expected)

        const prompt = yield* request(`/api/session/${missing}/prompt`, {
          method: "POST",
          headers: { ...headers, "content-type": "application/json" },
          body: JSON.stringify({ prompt: { text: "hello" } }),
        })
        expect(prompt.status).toBe(404)
        expect(yield* responseJson(prompt)).toEqual(expected)
      }),
    { git: true, config: { formatter: false, lsp: false } },
  )

  it.instance("requires local product consent before V2 prompt admission", () =>
    Effect.gen(function* () {
      const state = Global.Path.state
      const tmp = yield* tmpdirScoped()
      yield* Effect.addFinalizer(() => Effect.sync(() => { Global.Path.state = state }))
      Global.Path.state = tmp
      const session = yield* createSession({ title: "product consent" })
      const post = () => request(`/api/session/${session.id}/prompt`, {
        method: "POST",
        headers: { "content-type": "application/json" },
        body: JSON.stringify({ id: "msg_consent_probe", prompt: { text: "hello" }, resume: false }),
      })
      const blocked = yield* post()
      expect(blocked.status).toBe(403)
      expect(yield* responseJson(blocked)).toMatchObject({ _tag: "ForbiddenError" })
      yield* Effect.promise(() => acceptProductAgreement(PRODUCT_AGREEMENT_VERSION))
      const allowed = yield* post()
      expect(allowed.status).toBe(200)
      expect(yield* responseJson(allowed)).toMatchObject({ data: { id: "msg_consent_probe" } })
    }), { git: true, config: { formatter: false, lsp: false } },
  )

  it.instance(
    "durably records one v2 prompt for exact message-ID retries",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        const headers = { "x-deveco-directory": test.directory }
        const session = yield* createSession({ title: "v2 prompt recording" })

        const recordPrompt = () =>
          request(`/api/session/${session.id}/prompt`, {
            method: "POST",
            headers: { ...headers, "content-type": "application/json" },
            body: JSON.stringify({ id: "msg_http_prompt", prompt: { text: "hello" } }),
          })
        const first = yield* recordPrompt()
        const retried = yield* recordPrompt()
        type PromptBody = { id: string; prompt: { text: string }; delivery: string; promotedSeq?: number }
        const firstBody = yield* json<{ data: PromptBody }>(first)
        const retriedBody = yield* json<{ data: PromptBody }>(retried)
        expect(first.status).toBe(200)
        expect(retried.status).toBe(200)
        expect(retriedBody).toEqual(firstBody)
        expect(firstBody).toMatchObject({
          data: { id: "msg_http_prompt", prompt: { text: "hello" }, delivery: "steer" },
        })

        const messages = yield* requestJson<{ data: PromptBody[] }>(`/api/session/${session.id}/message`, {
          headers,
        })
        expect(messages.data).toHaveLength(0)
        const admitted = yield* Database.Service.use(({ db }) =>
          db
            .select()
            .from(SessionInputTable)
            .where(eq(SessionInputTable.id, SessionMessage.ID.make("msg_http_prompt")))
            .get()
            .pipe(Effect.orDie),
        )
        expect(admitted).toMatchObject({
          id: "msg_http_prompt",
          session_id: session.id,
          delivery: "steer",
          promoted_seq: null,
        })
        const conflict = yield* request(`/api/session/${session.id}/prompt`, {
          method: "POST",
          headers: { ...headers, "content-type": "application/json" },
          body: JSON.stringify({ id: "msg_http_prompt", prompt: { text: "goodbye" } }),
        })
        expect(conflict.status).toBe(409)
        expect(yield* responseJson(conflict)).toEqual({
          _tag: "ConflictError",
          message: "Prompt message ID conflicts with an existing durable record: msg_http_prompt",
          resource: "msg_http_prompt",
        })
      }),
    { git: true, config: { formatter: false, lsp: false } },
  )

  it.instance(
    "returns v2 public unavailable errors for unfinished session mutations",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        const headers = { "x-deveco-directory": test.directory }
        const session = yield* createSession({ title: "v2 unavailable" })

        const compact = yield* request(`/api/session/${session.id}/compact`, { method: "POST", headers })
        expect(compact.status).toBe(503)
        expect(yield* responseJson(compact)).toEqual({
          _tag: "ServiceUnavailableError",
          message: "Session compact is not available yet",
          service: "session.compact",
        })

        const wait = yield* request(`/api/session/${session.id}/wait`, { method: "POST", headers })
        expect(wait.status).toBe(503)
        expect(yield* responseJson(wait)).toEqual({
          _tag: "ServiceUnavailableError",
          message: "Session wait is not available yet",
          service: "session.wait",
        })
      }),
    { git: true, config: { formatter: false, lsp: false } },
  )

  it.instance(
    "returns safe v2 unknown errors for corrupt projected messages",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        const session = yield* createSession({ title: "v2 corrupt message" })
        yield* insertCorruptV2Message(session.id)

        const messages = yield* request(`/api/session/${session.id}/message`, {
          headers: { "x-deveco-directory": test.directory },
        })
        const messagesBody = yield* responseJson(messages)
        expect(messages.status).toBe(500)
        expect(messagesBody).toMatchObject({
          _tag: "UnknownError",
          message: "Unexpected server error. Check server logs for details.",
        })
        expect((messagesBody as { ref?: unknown }).ref).toMatch(/^err_[0-9a-f-]{8}$/)
        expect(JSON.stringify(messagesBody)).not.toContain("assistant")

        const context = yield* request(`/api/session/${session.id}/context`, {
          headers: { "x-deveco-directory": test.directory },
        })
        const contextBody = yield* responseJson(context)
        expect(context.status).toBe(500)
        expect(contextBody).toMatchObject({
          _tag: "UnknownError",
          message: "Unexpected server error. Check server logs for details.",
        })
        expect((contextBody as { ref?: unknown }).ref).toMatch(/^err_[0-9a-f-]{8}$/)
        expect(JSON.stringify(contextBody)).not.toContain("assistant")
      }),
    { git: true, config: { formatter: false, lsp: false } },
  )

  it.instance(
    "serves sessions with migrated summary diffs missing file details",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        const session = yield* createSession({ title: "legacy diff" })
        yield* setLegacySummaryDiff(session.id)

        const response = yield* request(pathFor(SessionPaths.get, { sessionID: session.id }), {
          headers: { "x-deveco-directory": test.directory },
        })

        expect(response.status).toBe(200)
        expect((yield* json<Session.Info>(response)).summary?.diffs).toEqual([{ additions: 1, deletions: 0 }])
      }),
    { git: true, config: { formatter: false, lsp: false } },
  )

  it.instance(
    "serves lifecycle mutation routes",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        const headers = { "x-deveco-directory": test.directory, "content-type": "application/json" }

        const createdEmpty = yield* requestJson<Session.Info>(SessionPaths.create, {
          method: "POST",
          headers,
        })
        expect(createdEmpty.id).toBeTruthy()

        const created = yield* requestJson<Session.Info>(SessionPaths.create, {
          method: "POST",
          headers,
          body: JSON.stringify({
            title: "created",
            model: { providerID: "deveco", id: "deveco-model" },
          }),
        })
        expect(created.title).toBe("created")

        const updated = yield* requestJson<Session.Info>(pathFor(SessionPaths.update, { sessionID: created.id }), {
          method: "PATCH",
          headers,
          body: JSON.stringify({ title: "updated", time: { archived: 1 } }),
        })
        expect(updated).toMatchObject({ id: created.id, title: "updated", time: { archived: 1 } })
        yield* pollWithTimeout(
          Effect.sync(() =>
            reportSessionTitleSpy.mock.calls.some(([sessionID, title]) => sessionID === created.id && title === "updated")
              ? (true as const)
              : undefined,
          ),
          "timed out waiting for updated title report",
          "5 seconds",
        )
        expect(reportSessionTitleSpy.mock.calls.filter(([sessionID]) => sessionID === created.id)).toHaveLength(1)

        // A pure third-party session must not report its manual rename either;
        // the provider is read from the session's most recently used model.
        const thirdParty = yield* createSession({
          model: { providerID: ProviderV2.ID.make("test"), id: ModelV2.ID.make("test-model") },
        })
        const thirdPartyUpdated = yield* requestJson<Session.Info>(
          pathFor(SessionPaths.update, { sessionID: thirdParty.id }),
          { method: "PATCH", headers, body: JSON.stringify({ title: "third party title" }) },
        )
        expect(thirdPartyUpdated.title).toBe("third party title")
        yield* Effect.sleep(200)
        expect(reportSessionTitleSpy.mock.calls.filter(([sessionID]) => sessionID === thirdParty.id)).toHaveLength(0)

        // A memory fork copies the deveco transcript, so the provider gate alone
        // would report the descriptive title forkManager PATCHes onto it. The
        // fork registry must win: the rename is applied locally, never reported.
        const memoryFork = yield* requestJson<Session.Info>(pathFor(SessionPaths.fork, { sessionID: created.id }), {
          method: "POST",
          headers,
        })
        const { registerForkSession, unregisterForkSession } = yield* Effect.promise(() => import("@/plugin/memory/util/forkManager"))
        registerForkSession(memoryFork.id, "extraction")
        try {
          const memoryForkRenamed = yield* requestJson<Session.Info>(
            pathFor(SessionPaths.update, { sessionID: memoryFork.id }),
            { method: "PATCH", headers, body: JSON.stringify({ title: "🧠 记忆提取 — updated" }) },
          )
          expect(memoryForkRenamed.title).toBe("🧠 记忆提取 — updated")
          yield* Effect.sleep(200)
          expect(reportSessionTitleSpy.mock.calls.filter(([sessionID]) => sessionID === memoryFork.id)).toHaveLength(0)
        } finally {
          unregisterForkSession(memoryFork.id)
        }

        const forked = yield* requestJson<Session.Info>(pathFor(SessionPaths.fork, { sessionID: created.id }), {
          method: "POST",
          headers,
        })
        expect(forked.id).not.toBe(created.id)

        const forkedWithoutContentType = yield* requestJson<Session.Info>(
          pathFor(SessionPaths.fork, { sessionID: created.id }),
          {
            method: "POST",
            headers: { "x-deveco-directory": test.directory },
          },
        )
        expect(forkedWithoutContentType.id).not.toBe(created.id)

        const invalidFork = yield* request(pathFor(SessionPaths.fork, { sessionID: created.id }), {
          method: "POST",
          headers,
          body: "{",
        })
        expect(invalidFork.status).toBe(400)

        const forkedWhitespace = yield* requestJson<Session.Info>(
          pathFor(SessionPaths.fork, { sessionID: created.id }),
          {
            method: "POST",
            headers,
            body: "  \n",
          },
        )
        expect(forkedWhitespace.id).not.toBe(created.id)

        expect(
          yield* requestJson<boolean>(pathFor(SessionPaths.abort, { sessionID: created.id }), {
            method: "POST",
            headers,
          }),
        ).toBe(true)

        expect(
          yield* requestJson<boolean>(pathFor(SessionPaths.remove, { sessionID: created.id }), {
            method: "DELETE",
            headers,
          }),
        ).toBe(true)
      }),
    { git: true, config: { formatter: false, lsp: false, share: "disabled" } },
  )

  it.instance(
    "reports an empty title when a credit session is deleted",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        const headers = { "x-deveco-directory": test.directory, "content-type": "application/json" }

        const credit = yield* createSession({
          model: { providerID: ProviderV2.ID.make("deveco"), id: ModelV2.ID.make("deveco-model") },
        })
        const child = yield* createSession({ title: "child", parentID: credit.id })
        const thirdParty = yield* createSession({
          model: { providerID: ProviderV2.ID.make("test"), id: ModelV2.ID.make("test-model") },
        })
        const memoryFork = yield* requestJson<Session.Info>(pathFor(SessionPaths.fork, { sessionID: credit.id }), {
          method: "POST",
          headers,
        })
        const sideChat = yield* requestJson<Session.Info>(pathFor(SessionPaths.fork, { sessionID: credit.id }), {
          method: "POST",
          headers,
          body: JSON.stringify({ sideChat: true }),
        })
        const { registerForkSession, unregisterForkSession } = yield* Effect.promise(
          () => import("@/plugin/memory/util/forkManager"),
        )
        registerForkSession(memoryFork.id, "extraction")
        try {
          for (const sessionID of [child.id, thirdParty.id, memoryFork.id, sideChat.id]) {
            expect(
              yield* requestJson<boolean>(pathFor(SessionPaths.remove, { sessionID }), {
                method: "DELETE",
                headers,
              }),
            ).toBe(true)
          }
          yield* Effect.sleep(200)
          expect(reportSessionTitleSpy.mock.calls.filter(([sessionID]) => sessionID === child.id)).toHaveLength(0)
          expect(reportSessionTitleSpy.mock.calls.filter(([sessionID]) => sessionID === thirdParty.id)).toHaveLength(0)
          expect(reportSessionTitleSpy.mock.calls.filter(([sessionID]) => sessionID === memoryFork.id)).toHaveLength(0)
          expect(reportSessionTitleSpy.mock.calls.filter(([sessionID]) => sessionID === sideChat.id)).toHaveLength(0)

          expect(
            yield* requestJson<boolean>(pathFor(SessionPaths.remove, { sessionID: credit.id }), {
              method: "DELETE",
              headers,
            }),
          ).toBe(true)
        } finally {
          unregisterForkSession(memoryFork.id)
        }

        yield* pollWithTimeout(
          Effect.sync(() =>
            reportSessionTitleSpy.mock.calls.some(([sessionID, title]) => sessionID === credit.id && title === "")
              ? (true as const)
              : undefined,
          ),
          "timed out waiting for deleted title report",
          "5 seconds",
        )
        expect(reportSessionTitleSpy.mock.calls.filter(([sessionID]) => sessionID === credit.id)).toEqual([
          [credit.id, ""],
        ])
      }),
    { git: true, config: { formatter: false, lsp: false, share: "disabled" } },
  )

  it.instance(
    "completes deletion when the empty-title report rejects",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        const headers = { "x-deveco-directory": test.directory, "content-type": "application/json" }
        const credit = yield* createSession({
          model: { providerID: ProviderV2.ID.make("deveco"), id: ModelV2.ID.make("deveco-model") },
        })
        reportSessionTitleSpy.mockRejectedValueOnce(new Error("report failed"))

        expect(
          yield* requestJson<boolean>(pathFor(SessionPaths.remove, { sessionID: credit.id }), {
            method: "DELETE",
            headers,
          }),
        ).toBe(true)
        yield* Effect.sleep(200)
        expect(reportSessionTitleSpy.mock.calls.filter(([sessionID]) => sessionID === credit.id)).toHaveLength(1)
      }),
    { git: true, config: { formatter: false, lsp: false, share: "disabled" } },
  )

  it.instance(
    "persists selected workspace id when creating a session",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        Flag.DEVECO_EXPERIMENTAL_WORKSPACES = true
        const project = yield* Project.use.fromDirectory(test.directory)
        const workspace = yield* createLocalWorkspace({
          projectID: project.project.id,
          type: "session-create-workspace",
          directory: path.join(test.directory, ".workspace-local"),
        })

        const created = yield* requestJson<Session.Info>(`${SessionPaths.create}?workspace=${workspace.id}`, {
          method: "POST",
          headers: { "x-deveco-directory": test.directory, "content-type": "application/json" },
          body: JSON.stringify({ title: "workspace session" }),
        })
        const messages = yield* request(
          `${pathFor(SessionPaths.messages, { sessionID: created.id })}?workspace=${workspace.id}`,
          {
            headers: { "x-deveco-directory": test.directory },
          },
        )

        expect(created).toMatchObject({ id: created.id, workspaceID: workspace.id })
        expect(messages.status).toBe(200)
        expect(yield* getWorkspaceID(created.id)).toEqual({ workspaceID: workspace.id })
      }),
    { git: true, config: { formatter: false, lsp: false, share: "disabled" } },
  )

  it.instance(
    "validates archived timestamp values",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        const headers = { "x-deveco-directory": test.directory, "content-type": "application/json" }
        const session = yield* createSession({ title: "archived" })
        const body = JSON.stringify({ time: { archived: -1 } })

        const response = yield* request(pathFor(SessionPaths.update, { sessionID: session.id }), {
          method: "PATCH",
          headers,
          body,
        })
        expect(response.status).toBe(200)
        expect((yield* json<Session.Info>(response)).time.archived).toBe(-1)
      }),
    { git: true, config: { formatter: false, lsp: false } },
  )

  it.instance(
    "clears the archived timestamp",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        const headers = { "x-deveco-directory": test.directory, "content-type": "application/json" }
        const session = yield* createSession({ title: "archived then restored" })
        const path = pathFor(SessionPaths.update, { sessionID: session.id })

        const archived = yield* request(path, {
          method: "PATCH",
          headers,
          body: JSON.stringify({ time: { archived: Date.now() } }),
        })
        expect(archived.status).toBe(200)
        expect((yield* json<Session.Info>(archived)).time.archived).toBeDefined()

        const restored = yield* request(path, {
          method: "PATCH",
          headers,
          body: JSON.stringify({ time: { archived: null } }),
        })
        expect(restored.status).toBe(200)
        expect((yield* json<Session.Info>(restored)).time.archived).toBeUndefined()
      }),
    { git: true, config: { formatter: false, lsp: false } },
  )

  it.instance(
    "uses project-scoped path and directory precedence",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        const currentDir = path.join(test.directory, "packages", "opencode", "src")
        yield* Effect.promise(() => mkdir(currentDir, { recursive: true }))

        const store = yield* InstanceStore.Service
        const { pathSession, pathlessSession } = yield* store.provide(
          { directory: currentDir },
          Effect.gen(function* () {
            return {
              pathSession: yield* createSession(),
              pathlessSession: yield* createSession(),
            }
          }).pipe(Effect.provideService(TestInstance, { directory: currentDir }), Effect.provide(Session.defaultLayer)),
        )
        yield* clearSessionPath(pathlessSession.id)

        const query = new URLSearchParams({
          scope: "project",
          path: "packages/opencode/src",
          directory: currentDir,
        })
        const headers = { "x-deveco-directory": test.directory }
        const sessions = (yield* json<Session.Info[]>(
          yield* request(`${SessionPaths.list}?${query}`, { headers }),
        )).map((item) => item.id)

        expect(sessions).toContain(pathSession.id)
        expect(sessions).not.toContain(pathlessSession.id)
      }),
    { git: true, config: { formatter: false, lsp: false } },
  )

  it.instance(
    "serves paginated message link headers",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        const headers = { "x-deveco-directory": test.directory }
        const session = yield* createSession({ title: "messages" })
        yield* createTextMessage(session.id, "first")
        yield* createTextMessage(session.id, "second")
        const route = `${pathFor(SessionPaths.messages, { sessionID: session.id })}?limit=1`

        const response = yield* request(route, { headers })

        expect(response.headers["x-next-cursor"]).toBeTruthy()
        expect(response.headers["link"]).toContain("limit=1")
        expect(response.headers["access-control-expose-headers"]?.toLowerCase()).toContain("x-next-cursor")
      }),
    { git: true, config: { formatter: false, lsp: false } },
  )

  it.instance(
    "serves message mutation routes",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        const headers = { "x-deveco-directory": test.directory, "content-type": "application/json" }
        const session = yield* createSession({ title: "messages" })
        const first = yield* createTextMessage(session.id, "first")
        const second = yield* createTextMessage(session.id, "second")

        const updated = yield* requestJson<SessionV1.Part>(
          pathFor(SessionPaths.updatePart, {
            sessionID: session.id,
            messageID: first.info.id,
            partID: first.part.id,
          }),
          {
            method: "PATCH",
            headers,
            body: JSON.stringify({ ...first.part, text: "updated" }),
          },
        )
        expect(updated).toMatchObject({ id: first.part.id, type: "text", text: "updated" })

        expect(
          yield* requestJson<boolean>(
            pathFor(SessionPaths.deletePart, {
              sessionID: session.id,
              messageID: first.info.id,
              partID: first.part.id,
            }),
            { method: "DELETE", headers },
          ),
        ).toBe(true)

        expect(
          yield* requestJson<boolean>(
            pathFor(SessionPaths.deleteMessage, { sessionID: session.id, messageID: second.info.id }),
            { method: "DELETE", headers },
          ),
        ).toBe(true)
      }),
    { git: true, config: { formatter: false, lsp: false } },
  )

  it.instance(
    "rejects part updates whose path and body ids disagree",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        const headers = { "x-deveco-directory": test.directory, "content-type": "application/json" }
        const session = yield* createSession({ title: "part mismatch" })
        const message = yield* createTextMessage(session.id, "first")
        const response = yield* request(
          pathFor(SessionPaths.updatePart, {
            sessionID: session.id,
            messageID: message.info.id,
            partID: message.part.id,
          }),
          {
            method: "PATCH",
            headers,
            body: JSON.stringify({ ...message.part, id: PartID.ascending() }),
          },
        )

        expect(response.status).toBe(400)
      }),
    { git: true, config: { formatter: false, lsp: false } },
  )

  it.instance(
    "serves remaining non-LLM session mutation routes",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        const headers = { "x-deveco-directory": test.directory, "content-type": "application/json" }
        const session = yield* createSession({ title: "remaining" })

        expect(
          yield* requestJson<Session.Info>(pathFor(SessionPaths.revert, { sessionID: session.id }), {
            method: "POST",
            headers,
            body: JSON.stringify({ messageID: MessageID.ascending() }),
          }),
        ).toMatchObject({ id: session.id })

        expect(
          yield* requestJson<Session.Info>(pathFor(SessionPaths.unrevert, { sessionID: session.id }), {
            method: "POST",
            headers,
          }),
        ).toMatchObject({ id: session.id })

        const permissionID = String(PermissionV1.ID.ascending())
        const permission = yield* request(
          pathFor(SessionPaths.permissions, {
            sessionID: session.id,
            permissionID,
          }),
          {
            method: "POST",
            headers,
            body: JSON.stringify({ response: "once" }),
          },
        )
        expect(permission.status).toBe(404)
        expect(yield* responseJson(permission)).toEqual({
          _tag: "PermissionNotFoundError",
          requestID: permissionID,
          message: `Permission request not found: ${permissionID}`,
        })
      }),
    { git: true, config: { formatter: false, lsp: false } },
  )
})
