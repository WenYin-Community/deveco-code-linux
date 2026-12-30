import { PermissionV1 } from "@opencode-ai/core/v1/permission"
import { NodeHttpServer, NodeServices } from "@effect/platform-node"
import { Flag } from "@opencode-ai/core/flag/flag"
import { $ } from "bun"
import { describe, expect } from "bun:test"
import { Config, Context, Effect, FileSystem, Layer, Path } from "effect"
import { HttpClient, HttpClientRequest, HttpRouter, HttpServer } from "effect/unstable/http"
import * as Socket from "effect/unstable/socket/Socket"
import { WorkspaceV2 } from "@opencode-ai/core/workspace"
import { ControlPaths } from "../../src/server/routes/instance/httpapi/groups/control"
import { InstancePaths } from "../../src/server/routes/instance/httpapi/groups/instance"
import { SessionPaths } from "../../src/server/routes/instance/httpapi/groups/session"
import { ProjectV2 } from "@opencode-ai/core/project"
import { QuestionID } from "../../src/question/schema"
import { HttpApiApp } from "../../src/server/routes/instance/httpapi/server"
import { HEADER as FenceHeader } from "../../src/server/shared/fence"
import { resetDatabase } from "../fixture/db"
import { tmpdirScoped } from "../fixture/fixture"
import { testEffect } from "../lib/effect"

// Flip the experimental workspaces flag so EventV2.run actually writes to
// EventSequenceTable (the source of truth the fence middleware reads). Reset
// the database around the test so per-instance state does not leak between
// runs. resetDatabase() already calls disposeAllInstances(), so we don't
// repeat it.
const testStateLayer = Layer.effectDiscard(
  Effect.gen(function* () {
    const originalWorkspaces = Flag.DEVECO_EXPERIMENTAL_WORKSPACES
    Flag.DEVECO_EXPERIMENTAL_WORKSPACES = true
    yield* Effect.promise(() => resetDatabase())
    yield* Effect.addFinalizer(() =>
      Effect.promise(async () => {
        Flag.DEVECO_EXPERIMENTAL_WORKSPACES = originalWorkspaces
        await resetDatabase()
      }),
    )
  }),
)

// Mount the production HttpApi route tree on a real Node HTTP server bound to
// 127.0.0.1:0 and a fetch-based HttpClient that prepends the server URL. This
// keeps the test wired directly through the same route layer production uses.
const servedRoutes: Layer.Layer<never, Config.ConfigError, HttpServer.HttpServer> = HttpRouter.serve(
  HttpApiApp.routes,
  { disableListenLog: true, disableLogger: true },
)

const httpApiServerLayer = servedRoutes.pipe(
  Layer.provide(Socket.layerWebSocketConstructorGlobal),
  Layer.provideMerge(NodeHttpServer.layerTest),
  Layer.provideMerge(NodeServices.layer),
)

const it = testEffect(Layer.mergeAll(testStateLayer, httpApiServerLayer))
const handlerContext = Context.empty() as Context.Context<unknown>

const directoryHeader = (dir: string) => HttpClientRequest.setHeader("x-deveco-directory", dir)

describe("instance HttpApi", () => {
  it.live("serves the OpenAPI document", () =>
    Effect.gen(function* () {
      const response = yield* HttpClient.get("/doc")

      expect(response.status).toBe(200)
      expect(response.headers["content-type"]).toContain("application/json")
      expect(yield* response.json).toMatchObject({
        openapi: expect.any(String),
        info: expect.any(Object),
        paths: expect.objectContaining({
          "/global/health": expect.any(Object),
          "/session": expect.any(Object),
        }),
      })
    }),
  )

  it.live("emits a sync fence header for fixed-workspace mutations", () =>
    Effect.gen(function* () {
      const originalWorkspaceID = Flag.DEVECO_WORKSPACE_ID
      Flag.DEVECO_WORKSPACE_ID = WorkspaceV2.ID.ascending()
      yield* Effect.addFinalizer(() =>
        Effect.sync(() => {
          Flag.DEVECO_WORKSPACE_ID = originalWorkspaceID
        }),
      )

      const dir = yield* tmpdirScoped({ git: true })
      const response = yield* HttpClientRequest.post(SessionPaths.create).pipe(
        directoryHeader(dir),
        HttpClientRequest.bodyJson({ title: "fenced" }),
        Effect.flatMap(HttpClient.execute),
      )

      expect(response.status).toBe(200)
      expect(JSON.parse(response.headers[FenceHeader] ?? "{}")).not.toEqual({})
    }),
  )

  it.live("does not emit sync fence headers for fixed-workspace reads or no-op mutations", () =>
    Effect.gen(function* () {
      const originalWorkspaceID = Flag.DEVECO_WORKSPACE_ID
      Flag.DEVECO_WORKSPACE_ID = WorkspaceV2.ID.ascending()
      yield* Effect.addFinalizer(() =>
        Effect.sync(() => {
          Flag.DEVECO_WORKSPACE_ID = originalWorkspaceID
        }),
      )

      const dir = yield* tmpdirScoped({ git: true })
      const read = yield* HttpClientRequest.get(InstancePaths.path).pipe(directoryHeader(dir), HttpClient.execute)
      const log = yield* HttpClientRequest.post(ControlPaths.log).pipe(
        directoryHeader(dir),
        HttpClientRequest.bodyJson({ service: "fence-test", level: "info", message: "noop" }),
        Effect.flatMap(HttpClient.execute),
      )

      expect(read.status).toBe(200)
      expect(read.headers[FenceHeader]).toBeUndefined()
      expect(log.status).toBe(200)
      expect(log.headers[FenceHeader]).toBeUndefined()
    }),
  )

  it.live("rejects malformed permission and question request ids", () =>
    Effect.gen(function* () {
      const dir = yield* tmpdirScoped({ git: true })
      const request = (path: string, init?: RequestInit) =>
        Effect.promise(() =>
          HttpApiApp.webHandler().handler(
            new Request(`http://localhost${path}`, {
              ...init,
              headers: { "x-deveco-directory": dir, "content-type": "application/json", ...init?.headers },
            }),
            handlerContext,
          ),
        )
      const [permission, questionReply, questionReject] = yield* Effect.all(
        [
          request("/permission/invalid-permission-id/reply", {
            method: "POST",
            body: JSON.stringify({ reply: "once" }),
          }),
          request("/question/invalid-question-id/reply", {
            method: "POST",
            body: JSON.stringify({ answers: [["Yes"]] }),
          }),
          request("/question/invalid-question-id/reject", { method: "POST" }),
        ],
        { concurrency: "unbounded" },
      )

      expect(permission.status).toBe(400)
      expect(questionReply.status).toBe(400)
      expect(questionReject.status).toBe(400)
    }),
  )

  it.live("returns typed not found bodies for missing permission and question requests", () =>
    Effect.gen(function* () {
      const dir = yield* tmpdirScoped({ git: true })
      const request = (path: string, init?: RequestInit) =>
        Effect.promise(() =>
          HttpApiApp.webHandler().handler(
            new Request(`http://localhost${path}`, {
              ...init,
              headers: { "x-deveco-directory": dir, "content-type": "application/json", ...init?.headers },
            }),
            handlerContext,
          ),
        )
      const permissionID = PermissionV1.ID.ascending()
      const questionReplyID = QuestionID.ascending()
      const questionRejectID = QuestionID.ascending()
      const [permission, questionReply, questionReject] = yield* Effect.all(
        [
          request(`/permission/${permissionID}/reply`, {
            method: "POST",
            body: JSON.stringify({ reply: "once" }),
          }),
          request(`/question/${questionReplyID}/reply`, {
            method: "POST",
            body: JSON.stringify({ answers: [["Yes"]] }),
          }),
          request(`/question/${questionRejectID}/reject`, { method: "POST" }),
        ],
        { concurrency: "unbounded" },
      )

      expect(permission.status).toBe(404)
      expect(yield* Effect.promise(() => permission.json())).toEqual({
        _tag: "PermissionNotFoundError",
        requestID: permissionID,
        message: `Permission request not found: ${permissionID}`,
      })
      expect(questionReply.status).toBe(404)
      expect(yield* Effect.promise(() => questionReply.json())).toEqual({
        _tag: "QuestionNotFoundError",
        requestID: questionReplyID,
        message: `Question request not found: ${questionReplyID}`,
      })
      expect(questionReject.status).toBe(404)
      expect(yield* Effect.promise(() => questionReject.json())).toEqual({
        _tag: "QuestionNotFoundError",
        requestID: questionRejectID,
        message: `Question request not found: ${questionRejectID}`,
      })
    }),
  )

  it.live("returns typed not found bodies for missing projects", () =>
    Effect.gen(function* () {
      const dir = yield* tmpdirScoped({ git: true })
      const projectID = ProjectV2.ID.make("project_missing")
      const response = yield* Effect.promise(() =>
        HttpApiApp.webHandler().handler(
          new Request(`http://localhost/project/${projectID}`, {
            method: "PATCH",
            headers: { "x-deveco-directory": dir, "content-type": "application/json" },
            body: JSON.stringify({ name: "Missing" }),
          }),
          handlerContext,
        ),
      )

      expect(response.status).toBe(404)
      expect(yield* Effect.promise(() => response.json())).toEqual({
        _tag: "ProjectNotFoundError",
        projectID,
        message: `Project not found: ${projectID}`,
      })
    }),
  )

  it.live("serves path and VCS read endpoints", () =>
    Effect.gen(function* () {
      const dir = yield* tmpdirScoped({ git: true })
      const fs = yield* FileSystem.FileSystem
      const path = yield* Path.Path
      yield* fs.writeFileString(path.join(dir, "changed.txt"), "hello")

      const [paths, vcs, diff] = yield* Effect.all(
        [
          HttpClientRequest.get(InstancePaths.path).pipe(directoryHeader(dir), HttpClient.execute),
          HttpClientRequest.get(InstancePaths.vcs).pipe(directoryHeader(dir), HttpClient.execute),
          HttpClientRequest.get(InstancePaths.vcsDiff).pipe(
            HttpClientRequest.setUrlParam("mode", "git"),
            directoryHeader(dir),
            HttpClient.execute,
          ),
        ],
        { concurrency: "unbounded" },
      )

      expect(paths.status).toBe(200)
      expect(yield* paths.json).toMatchObject({ directory: dir, worktree: dir })

      expect(vcs.status).toBe(200)
      expect(yield* vcs.json).toMatchObject({ isGit: true, detached: false, branch: expect.any(String) })

      expect(diff.status).toBe(200)
      expect(yield* diff.json).toContainEqual(
        expect.objectContaining({ file: "changed.txt", additions: 1, status: "added" }),
      )
    }),
  )

  it.live("reports detached HEAD consistently after a cached branch read", () =>
    Effect.gen(function* () {
      const dir = yield* tmpdirScoped({ git: true })
      const read = () =>
        HttpClientRequest.get(InstancePaths.vcs).pipe(
          directoryHeader(dir),
          HttpClient.execute,
          Effect.flatMap((response) => response.json),
        ) as Effect.Effect<{ isGit: boolean; detached: boolean; branch?: string | null; headOid?: string }>
      const before = yield* read()
      const branch = before.branch!
      expect(before).toMatchObject({ isGit: true, detached: false, branch })

      yield* Effect.promise(() => $`git checkout --detach`.cwd(dir).quiet())
      const after = yield* read()
      const headOid = after.headOid!
      expect(after).toMatchObject({ isGit: true, detached: true, branch: null, headOid: expect.any(String) })
      const branches = yield* HttpClientRequest.get(InstancePaths.vcsBranches).pipe(
        directoryHeader(dir),
        HttpClient.execute,
        Effect.flatMap((response) => response.json),
      )
      expect(branches).toMatchObject({ headOid })
      expect(branches).not.toHaveProperty("currentRef")

      yield* Effect.promise(() => $`git checkout ${branch}`.cwd(dir).quiet())
      expect(yield* read()).toMatchObject({ isGit: true, detached: false, branch })
    }),
  )

  it.live(
    "committed range includes the repository root commit",
    () =>
      Effect.gen(function* () {
        const dir = yield* tmpdirScoped()
        const fs = yield* FileSystem.FileSystem
        const path = yield* Path.Path
        const run = (command: string[]) => Effect.promise(() => $`git ${command}`.cwd(dir).quiet())

        // No fixture commit: HEAD~1 must not exist, so this exercises the
        // empty-tree fallback used by the first commit.
        yield* run(["init"])
        yield* run(["config", "user.email", "test@opencode.test"])
        yield* run(["config", "user.name", "Test"])
        yield* fs.writeFileString(path.join(dir, "root.txt"), "root\n")
        yield* run(["add", "root.txt"])
        yield* run(["commit", "-m", "root"])
        const head = (yield* run(["rev-parse", "HEAD"])).stdout.toString().trim()

        const response = yield* HttpClientRequest.get(InstancePaths.vcsDiff).pipe(
          HttpClientRequest.setUrlParam("mode", "committed"),
          HttpClientRequest.setUrlParam("commitOid", head),
          directoryHeader(dir),
          HttpClient.execute,
        )
        expect(response.status).toBe(200)

        const rows = (yield* response.json) as { file: string; status: string; additions: number }[]
        expect(rows.map((item) => item.file)).toEqual(["root.txt"])
        expect(rows[0]).toMatchObject({ status: "added", additions: 1 })
      }),
    20_000,
  )

  it.live(
    "separates staged, unstaged and committed ranges",
    () =>
      Effect.gen(function* () {
        const dir = yield* tmpdirScoped({ git: true })
        const fs = yield* FileSystem.FileSystem
        const path = yield* Path.Path
        const run = (command: string[]) => Effect.promise(() => $`git ${command}`.cwd(dir).quiet())

        // staged.txt: index only; committed.txt: its own commit, then modified in
        // the worktree; unstaged.txt: untracked.
        yield* fs.writeFileString(path.join(dir, "staged.txt"), "staged\n")
        yield* run(["add", "staged.txt"])
        yield* fs.writeFileString(path.join(dir, "committed.txt"), "first\n")
        yield* run(["add", "committed.txt"])
        // Commit that one path only: a bare `git commit` would also take the
        // staged.txt entry, leaving nothing in the index to compare.
        yield* run(["commit", "-m", "add committed", "--", "committed.txt"])
        const head = (yield* run(["rev-parse", "HEAD"])).stdout.toString().trim()
        yield* fs.writeFileString(path.join(dir, "committed.txt"), "second\n")
        yield* fs.writeFileString(path.join(dir, "unstaged.txt"), "dirty\n")

        const read = (mode: string) => {
          const request = HttpClientRequest.get(InstancePaths.vcsDiff).pipe(HttpClientRequest.setUrlParam("mode", mode))
          const selected =
            mode === "committed" ? request.pipe(HttpClientRequest.setUrlParam("commitOid", head)) : request
          return selected
            .pipe(directoryHeader(dir), HttpClient.execute)
            .pipe(Effect.flatMap((response) => response.json))
        }

        const [staged, unstaged, committed] = yield* Effect.all([read("staged"), read("unstaged"), read("committed")], {
          concurrency: "unbounded",
        })

        const files = (rows: unknown) => (rows as { file: string }[]).map((item) => item.file).sort()

        expect(files(staged)).toEqual(["staged.txt"])
        // committed.txt is modified in the worktree, so it is unstaged too;
        // untracked files belong to the unstaged side.
        expect(files(unstaged)).toEqual(["committed.txt", "unstaged.txt"])
        expect(files(committed)).toEqual(["committed.txt"])
      }),
    20_000,
  )

  it.live(
    "serves a patch-free vcs diff summary and one full-context detail",
    () =>
      Effect.gen(function* () {
        const dir = yield* tmpdirScoped({ git: true })
        const fs = yield* FileSystem.FileSystem
        const path = yield* Path.Path
        const run = (command: string[]) => Effect.promise(() => $`git ${command}`.cwd(dir).quiet())
        const lines = Array.from({ length: 20 }, (_, index) => `row ${index + 1}`).join("\n") + "\n"
        yield* fs.writeFileString(path.join(dir, "a.txt"), lines)
        yield* run(["add", "a.txt"])
        yield* run(["commit", "-m", "add a"])
        yield* fs.writeFileString(path.join(dir, "a.txt"), lines.replace("row 1", "ROW 1"))

        const summary = yield* HttpClientRequest.get(InstancePaths.vcsDiffSummary)
          .pipe(HttpClientRequest.setUrlParam("mode", "git"), directoryHeader(dir), HttpClient.execute)
          .pipe(Effect.flatMap((response) => response.json))

        expect(summary).toMatchObject({
          base: { state: "ok" },
          files: [expect.objectContaining({ file: "a.txt", additions: 1, deletions: 1 })],
        })
        expect((summary as { files: { patch?: string }[] }).files[0]?.patch).toBeUndefined()

        const detail = yield* HttpClientRequest.get(InstancePaths.vcsDiff)
          .pipe(
            HttpClientRequest.setUrlParam("mode", "git"),
            HttpClientRequest.setUrlParam("file", "a.txt"),
            directoryHeader(dir),
            HttpClient.execute,
          )
          .pipe(Effect.flatMap((response) => response.json))

        expect(detail).toHaveLength(1)
        expect((detail as { patch: string }[])[0]?.patch).toContain("+ROW 1")
        expect((detail as { patch: string }[])[0]?.patch).toContain(" row 20")
      }),
    20_000,
  )

  it.live(
    "rejects diff and summary paths outside the repository",
    () =>
      Effect.gen(function* () {
        const dir = yield* tmpdirScoped({ git: true })
        const run = (command: string[]) => Effect.promise(() => $`git ${command}`.cwd(dir).quiet())
        const escape = yield* HttpClientRequest.get(InstancePaths.vcsDiff).pipe(
          HttpClientRequest.setUrlParam("mode", "git"),
          HttpClientRequest.setUrlParam("file", "../outside.txt"),
          directoryHeader(dir),
          HttpClient.execute,
        )
        const missingSelection = yield* HttpClientRequest.get(InstancePaths.vcsDiff).pipe(
          HttpClientRequest.setUrlParam("mode", "branch"),
          directoryHeader(dir),
          HttpClient.execute,
        )
        expect(escape.status).toBe(400)
        expect(missingSelection.status).toBe(400)
      }),
    20_000,
  )

  it.live(
    "serves commit and branch pickers and rejects incomplete explicit selections",
    () =>
      Effect.gen(function* () {
        const dir = yield* tmpdirScoped({ git: true })
        const fs = yield* FileSystem.FileSystem
        const path = yield* Path.Path
        const run = (command: string[]) => Effect.promise(() => $`git ${command}`.cwd(dir).quiet())
        yield* fs.writeFileString(path.join(dir, "a.txt"), "one\n")
        yield* run(["add", "a.txt"])
        yield* run(["commit", "-m", "first"])
        const first = (yield* run(["rev-parse", "HEAD"])).stdout.toString().trim()
        yield* fs.writeFileString(path.join(dir, "b.txt"), "two\n")
        yield* run(["add", "b.txt"])
        yield* run(["commit", "-m", "second"])
        const second = (yield* run(["rev-parse", "HEAD"])).stdout.toString().trim()
        yield* run(["branch", "develop", first])
        yield* run(["branch", "feature", second])
        yield* run(["switch", "feature"])

        const info = yield* HttpClientRequest.get(InstancePaths.vcs)
          .pipe(directoryHeader(dir), HttpClient.execute)
          .pipe(Effect.flatMap((response) => response.json))
        expect(info).toMatchObject({ isGit: true, branch: "feature", headOid: second })
        expect(info).not.toHaveProperty("vcsPicker")

        const commits = yield* HttpClientRequest.get(InstancePaths.vcsCommits)
          .pipe(HttpClientRequest.setUrlParam("limit", "1"), directoryHeader(dir), HttpClient.execute)
          .pipe(Effect.flatMap((response) => response.json))
        expect(commits).toMatchObject({
          headOid: second,
          commits: [expect.objectContaining({ oid: second, subject: "second", isHead: true })],
        })
        const nextCursor = (commits as { nextCursor?: string }).nextCursor
        expect(nextCursor).toBeTruthy()
        const older = yield* HttpClientRequest.get(InstancePaths.vcsCommits)
          .pipe(
            HttpClientRequest.setUrlParam("limit", "1"),
            HttpClientRequest.setUrlParam("cursor", nextCursor!),
            directoryHeader(dir),
            HttpClient.execute,
          )
          .pipe(Effect.flatMap((response) => response.json))
        expect(older).toMatchObject({
          headOid: second,
          commits: [expect.objectContaining({ oid: first, subject: "first" })],
        })

        const branches = yield* HttpClientRequest.get(InstancePaths.vcsBranches)
          .pipe(directoryHeader(dir), HttpClient.execute)
          .pipe(Effect.flatMap((response) => response.json))
        expect(branches).toMatchObject({
          currentRef: "refs/heads/feature",
          headOid: second,
          truncated: false,
        })
        expect((branches as { branches: { ref: string }[] }).branches.map((item) => item.ref)).toContain(
          "refs/heads/develop",
        )

        const committed = yield* HttpClientRequest.get(InstancePaths.vcsDiffSummary)
          .pipe(
            HttpClientRequest.setUrlParam("mode", "committed"),
            HttpClientRequest.setUrlParam("commitOid", first),
            directoryHeader(dir),
            HttpClient.execute,
          )
          .pipe(Effect.flatMap((response) => response.json))
        expect(committed).toMatchObject({
          resolution: { kind: "committed", commitOid: first },
          files: [expect.objectContaining({ file: "a.txt" })],
        })

        const branchRange = yield* HttpClientRequest.get(InstancePaths.vcsDiffSummary)
          .pipe(
            HttpClientRequest.setUrlParam("mode", "branch"),
            HttpClientRequest.setUrlParam("sourceOid", second),
            HttpClientRequest.setUrlParam("targetOid", first),
            directoryHeader(dir),
            HttpClient.execute,
          )
          .pipe(Effect.flatMap((response) => response.json))
        expect(branchRange).toMatchObject({
          resolution: { kind: "branch", sourceOid: second, targetOid: first },
          files: [expect.objectContaining({ file: "b.txt" })],
        })

        const shortOid = yield* HttpClientRequest.get(InstancePaths.vcsDiffSummary).pipe(
          HttpClientRequest.setUrlParam("mode", "committed"),
          HttpClientRequest.setUrlParam("commitOid", "deadbeef"),
          directoryHeader(dir),
          HttpClient.execute,
        )
        const halfBranch = yield* HttpClientRequest.get(InstancePaths.vcsDiffSummary).pipe(
          HttpClientRequest.setUrlParam("mode", "branch"),
          HttpClientRequest.setUrlParam("sourceOid", second),
          directoryHeader(dir),
          HttpClient.execute,
        )
        const missingCommit = yield* HttpClientRequest.get(InstancePaths.vcsDiffSummary).pipe(
          HttpClientRequest.setUrlParam("mode", "committed"),
          directoryHeader(dir),
          HttpClient.execute,
        )
        const mixedSelection = yield* HttpClientRequest.get(InstancePaths.vcsDiffSummary).pipe(
          HttpClientRequest.setUrlParam("mode", "committed"),
          HttpClientRequest.setUrlParam("commitOid", first),
          HttpClientRequest.setUrlParam("sourceOid", first),
          HttpClientRequest.setUrlParam("targetOid", second),
          directoryHeader(dir),
          HttpClient.execute,
        )
        expect(shortOid.status).toBe(400)
        expect(halfBranch.status).toBe(400)
        expect(missingCommit.status).toBe(400)
        expect(mixedSelection.status).toBe(400)
      }),
    30_000,
  )
})
