import { afterEach, describe, expect } from "bun:test"
import { FSUtil } from "@opencode-ai/core/fs-util"
import { parsePatch } from "diff"
import { Deferred, Effect, Layer } from "effect"
import { CrossSpawnSpawner } from "@opencode-ai/core/cross-spawn-spawner"
import fs from "fs/promises"
import path from "path"
import {
  disposeAllInstances,
  provideInstance,
  testInstanceStoreLayer,
  TestInstance,
  tmpdirScoped,
} from "../fixture/fixture"
import { EventV2Bridge } from "../../src/event-v2-bridge"
import { Watcher } from "@opencode-ai/core/filesystem/watcher"
import { Git } from "../../src/git"
import { remainingPatchBudget, Vcs } from "@/project/vcs"
import { testEffect } from "../lib/effect"

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------

const weird = process.platform === "win32" ? "space file.txt" : "tab\tfile.txt"

const layer = Layer.mergeAll(
  Vcs.layer.pipe(Layer.provideMerge(Git.defaultLayer), Layer.provideMerge(EventV2Bridge.defaultLayer)),
  CrossSpawnSpawner.defaultLayer,
  FSUtil.defaultLayer,
)
const it = testEffect(layer)
const worktreeIt = testEffect(Layer.mergeAll(layer, testInstanceStoreLayer))
const fakeGitIt = testEffect(Layer.mergeAll(CrossSpawnSpawner.defaultLayer, FSUtil.defaultLayer))

type GitCall = { readonly name: string; readonly file?: string; readonly path?: string }

const value = <A>(value: A) => Effect.succeed(value)

function recordingGit(
  calls: GitCall[],
  options?: { readonly stats?: Git.Stat[]; readonly items?: Git.Item[]; readonly status?: Git.Item[] },
): Git.Interface {
  const item: Git.Item = { file: "a.txt", code: "M", status: "modified" }
  const stat: Git.Stat = { file: "a.txt", additions: 1, deletions: 1 }
  return {
    run: () =>
      value({ exitCode: 0, text: () => "", stdout: Buffer.alloc(0), stderr: Buffer.alloc(0), truncated: false }),
    branch: () => value("main"),
    prefix: () => value(""),
    defaultBranch: () => value({ name: "main", ref: "main" }),
    hasHead: () => value(true),
    mergeBase: () => value("base"),
    show: () => value(""),
    status: (_cwd, file) =>
      Effect.sync(() => {
        calls.push({ name: "status", file, path: file })
        return options?.status ?? []
      }),
    diff: (_cwd, _ref, query) =>
      Effect.sync(() => {
        calls.push({ name: "diff", path: query?.path })
        return options?.items ?? [item]
      }),
    stats: (_cwd, _ref, query) =>
      Effect.sync(() => {
        calls.push({ name: "stats", path: query?.path })
        return options?.stats ?? [stat]
      }),
    patch: (_cwd, _ref, file) =>
      Effect.sync(() => {
        calls.push({ name: "patch", file })
        return { text: "diff --git a/a.txt b/a.txt\n@@ -1 +1 @@\n-old\n+new\n", truncated: false }
      }),
    patchAll: () =>
      Effect.sync(() => {
        calls.push({ name: "patchAll" })
        return { text: "", truncated: false }
      }),
    patchUntracked: (_cwd, file) =>
      Effect.sync(() => {
        calls.push({ name: "patchUntracked", file })
        return { text: "", truncated: false }
      }),
    applyPatch: () =>
      value({ exitCode: 0, text: () => "", stdout: Buffer.alloc(0), stderr: Buffer.alloc(0), truncated: false }),
  }
}

function withRecordingGit<A, E, R>(
  directory: string,
  calls: GitCall[],
  effect: Effect.Effect<A, E, R | Vcs.Service>,
  options?: { readonly stats?: Git.Stat[]; readonly items?: Git.Item[]; readonly status?: Git.Item[] },
) {
  const gitLayer = Layer.succeed(Git.Service, Git.Service.of(recordingGit(calls, options)))
  const vcsLayer = Vcs.layer.pipe(Layer.provide(gitLayer), Layer.provide(EventV2Bridge.defaultLayer))
  return effect.pipe(Effect.provide(vcsLayer), provideInstance(directory), Effect.provide(testInstanceStoreLayer))
}

const git = Effect.fn("VcsTest.git")(function* (cwd: string, args: string[]) {
  const result = yield* Git.Service.use((git) => git.run(args, { cwd }))
  if (result.exitCode !== 0) throw new Error(`git ${args.join(" ")} failed: ${result.stderr.toString("utf8")}`)
})

const commit = Effect.fn("VcsTest.commit")(function* (cwd: string, second: number, subject: string) {
  const date = `@${second} +0000`
  const result = yield* Git.Service.use((git) =>
    git.run(["commit", "--no-gpg-sign", "-m", subject], {
      cwd,
      env: { GIT_AUTHOR_DATE: date, GIT_COMMITTER_DATE: date },
    }),
  )
  if (result.exitCode !== 0) throw new Error(`git commit failed: ${result.stderr.toString("utf8")}`)
})

const revParse = Effect.fn("VcsTest.revParse")(function* (cwd: string, ref: string) {
  const result = yield* Git.Service.use((git) => git.run(["rev-parse", ref], { cwd }))
  if (result.exitCode !== 0) throw new Error(`git rev-parse ${ref} failed: ${result.stderr.toString("utf8")}`)
  return result.text().trim()
})

const write = Effect.fn("VcsTest.write")(function* (file: string, content: string) {
  yield* FSUtil.Service.use((fs) => fs.writeWithDirs(file, content))
})

const remove = Effect.fn("VcsTest.remove")(function* (file: string) {
  yield* FSUtil.Service.use((fs) => fs.remove(file))
})

const symlink = (target: string, file: string) => Effect.promise(() => fs.symlink(target, file))

const init = Effect.fn("VcsTest.init")(function* () {
  const vcs = yield* Vcs.Service
  yield* vcs.init()
  return vcs
})

const nextBranchUpdate = Effect.fn("VcsTest.nextBranchUpdate")(function* () {
  const events = yield* EventV2Bridge.Service
  const updated = yield* Deferred.make<string | undefined>()

  const off = yield* events.listen((event) => {
    if (event.type === Vcs.Event.BranchUpdated.type)
      Deferred.doneUnsafe(updated, Effect.succeed((event.data as typeof Vcs.Event.BranchUpdated.data.Type).branch))
    return Effect.void
  })
  yield* Effect.addFinalizer(() => off)

  return updated
})

const nextVcsUpdate = Effect.fn("VcsTest.nextVcsUpdate")(function* () {
  const events = yield* EventV2Bridge.Service
  const updated = yield* Deferred.make<void>()

  const off = yield* events.listen((event) => {
    if (event.type === Vcs.Event.Updated.type) Deferred.doneUnsafe(updated, Effect.void)
    return Effect.void
  })
  yield* Effect.addFinalizer(() => off)

  return updated
})

const nextIndexUpdate = Effect.fn("VcsTest.nextIndexUpdate")(function* () {
  const events = yield* EventV2Bridge.Service
  const updated = yield* Deferred.make<void>()

  const off = yield* events.listen((event) => {
    if (event.type === Vcs.Event.IndexUpdated.type) Deferred.doneUnsafe(updated, Effect.void)
    return Effect.void
  })
  yield* Effect.addFinalizer(() => off)

  return updated
})

const publishHeadChangeUntil = Effect.fn("VcsTest.publishHeadChangeUntil")(function* (
  pending: Deferred.Deferred<string | undefined>,
  head: string,
) {
  const events = yield* EventV2Bridge.Service
  for (let i = 0; i < 50; i++) {
    yield* events.publish(Watcher.Event.Updated, { file: head, event: "change" })
    if (yield* Deferred.isDone(pending)) return
    yield* Effect.sleep("10 millis")
  }
})

// ---------------------------------------------------------------------------
// Tests
// ---------------------------------------------------------------------------

describe("Vcs", () => {
  afterEach(async () => {
    await disposeAllInstances()
  })

  it.effect("caps each remaining patch request to the total byte budget", () =>
    Effect.sync(() => {
      expect(remainingPatchBudget(0)).toBe(10_000_000)
      expect(remainingPatchBudget(4_000_000)).toBe(6_000_000)
      expect(remainingPatchBudget(9_500_000)).toBe(500_000)
      expect(remainingPatchBudget(10_000_000)).toBe(0)
      expect(remainingPatchBudget(12_000_000)).toBe(0)
    }),
  )

  it.instance(
    "branch() returns current branch name",
    () =>
      Effect.gen(function* () {
        const vcs = yield* init()
        const branch = yield* vcs.branch()

        expect(branch).toBeDefined()
        expect(typeof branch).toBe("string")
      }),
    { git: true },
  )

  it.instance("branch() returns undefined for non-git directories", () =>
    Effect.gen(function* () {
      const vcs = yield* init()
      const branch = yield* vcs.branch()

      expect(branch).toBeUndefined()
    }),
  )

  it.instance(
    "branch() reflects detached and restored HEAD without watcher events",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        const vcs = yield* init()
        const branch = yield* vcs.branch()
        expect(branch).toBeDefined()

        yield* git(test.directory, ["checkout", "--detach"])
        expect(yield* vcs.branch()).toBeUndefined()

        yield* git(test.directory, ["checkout", branch!])
        expect(yield* vcs.branch()).toBe(branch)
      }),
    { git: true },
  )

  it.instance(
    "publishes BranchUpdated and updates branch() when .git/HEAD changes",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        const branch = `test-${Math.random().toString(36).slice(2)}`
        yield* git(test.directory, ["branch", branch])

        const vcs = yield* init()
        yield* vcs.branch()
        const pending = yield* nextBranchUpdate()

        const head = path.join(test.directory, ".git", "HEAD")
        yield* write(head, `ref: refs/heads/${branch}\n`)
        yield* publishHeadChangeUntil(pending, head)

        const updated = yield* Deferred.await(pending).pipe(Effect.timeout("2 seconds"))
        expect(updated).toBe(branch)
        const current = yield* vcs.branch()
        expect(current).toBe(branch)
      }),
    { git: true },
  )

  it.instance(
    "ordinary source paths and git objects do not publish VCS updates",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        const vcs = yield* init()
        yield* vcs.branch()
        const updated = yield* nextVcsUpdate()
        const branch = yield* nextBranchUpdate()
        const events = yield* EventV2Bridge.Service
        for (const file of [
          path.join(test.directory, "src", "refs", "heads", "main.ts"),
          path.join(test.directory, "src", "HEAD"),
          path.join(test.directory, "src", "packed-refs"),
          path.join(test.directory, ".git", "objects", "ab", "cdef"),
        ]) {
          yield* events.publish(Watcher.Event.Updated, { file, event: "change" })
        }
        yield* Effect.sleep("200 millis")

        expect(yield* Deferred.isDone(updated)).toBe(false)
        expect(yield* Deferred.isDone(branch)).toBe(false)
      }),
    { git: true },
  )

  it.instance(
    "git ref metadata publishes VCS updates including worktree and module git dirs",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        const vcs = yield* init()
        yield* vcs.branch()
        const events = yield* EventV2Bridge.Service
        for (const file of [
          path.join(test.directory, ".git", "HEAD"),
          path.join(test.directory, ".git", "packed-refs"),
          path.join(test.directory, ".git", "refs", "heads", "topic"),
          path.join(test.directory, ".git", "worktrees", "wt", "HEAD"),
          path.join(test.directory, ".git", "modules", "sub", "refs", "heads", "main"),
        ]) {
          const updated = yield* nextVcsUpdate()
          for (let index = 0; index < 50 && !(yield* Deferred.isDone(updated)); index++) {
            yield* events.publish(Watcher.Event.Updated, { file, event: "change" })
            yield* Effect.sleep("10 millis")
          }
          yield* Deferred.await(updated).pipe(Effect.timeout("2 seconds"))
        }
      }),
    { git: true },
    20_000,
  )
})

describe("Vcs diff", () => {
  afterEach(async () => {
    await disposeAllInstances()
  })

  it.instance(
    "defaultBranch() falls back to main",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        yield* git(test.directory, ["branch", "-M", "main"])

        const vcs = yield* init()
        const branch = yield* vcs.defaultBranch()

        expect(branch).toBe("main")
      }),
    { git: true },
  )

  it.instance(
    "defaultBranch() uses init.defaultBranch when available",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        yield* git(test.directory, ["branch", "-M", "trunk"])
        yield* git(test.directory, ["config", "init.defaultBranch", "trunk"])

        const vcs = yield* init()
        const branch = yield* vcs.defaultBranch()

        expect(branch).toBe("trunk")
      }),
    { git: true },
  )

  worktreeIt.live("detects current branch from the active worktree", () =>
    Effect.gen(function* () {
      const tmp = yield* tmpdirScoped({ git: true })
      const wt = yield* tmpdirScoped()
      yield* git(tmp, ["branch", "-M", "main"])
      const dir = path.join(wt, "feature")
      yield* git(tmp, ["worktree", "add", "-b", "feature/test", dir, "HEAD"])

      const [branch, base] = yield* Effect.gen(function* () {
        const vcs = yield* init()
        return yield* Effect.all([vcs.branch(), vcs.defaultBranch()], { concurrency: 2 })
      }).pipe(provideInstance(dir))

      expect(branch).toBeDefined()
      expect(branch).toBe("feature/test")
      expect(base).toBe("main")
    }),
  )

  it.instance(
    "diff('git') returns uncommitted changes",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        yield* write(path.join(test.directory, "file.txt"), "original\n")
        yield* git(test.directory, ["add", "."])
        yield* git(test.directory, ["commit", "--no-gpg-sign", "-m", "add file"])
        yield* write(path.join(test.directory, "file.txt"), "changed\n")

        const vcs = yield* init()
        const diff = yield* vcs.diff("git")

        expect(diff).toEqual(
          expect.arrayContaining([
            expect.objectContaining({
              file: "file.txt",
              status: "modified",
            }),
          ]),
        )
        expect(diff.find((item) => item.file === "file.txt")?.patch).toContain("diff --git")
      }),
    { git: true },
    20_000,
  )

  it.instance(
    "publishes Updated for a same-branch ref change",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        const vcs = yield* init()
        yield* vcs.branch()
        const pending = yield* nextVcsUpdate()
        const events = yield* EventV2Bridge.Service

        yield* events.publish(Watcher.Event.Updated, {
          file: path.join(test.directory, ".git", "refs", "heads", "develop"),
          event: "change",
        })
        yield* Deferred.await(pending).pipe(Effect.timeout("2 seconds"))
      }),
    { git: true },
    20_000,
  )

  it.instance(
    "publishes IndexUpdated for .git/index without a branch or full refresh",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        const vcs = yield* init()
        yield* vcs.branch()
        const index = yield* nextIndexUpdate()
        const updated = yield* nextVcsUpdate()
        const branch = yield* nextBranchUpdate()
        const events = yield* EventV2Bridge.Service

        yield* events.publish(Watcher.Event.Updated, {
          file: path.join(test.directory, ".git", "index"),
          event: "change",
        })
        yield* Deferred.await(index).pipe(Effect.timeout("2 seconds"))
        yield* Effect.sleep("100 millis")

        expect(yield* Deferred.isDone(updated)).toBe(false)
        expect(yield* Deferred.isDone(branch)).toBe(false)
      }),
    { git: true },
    20_000,
  )

  it.instance(
    "diff('git') handles special filenames",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        yield* write(path.join(test.directory, weird), "hello\n")

        const vcs = yield* init()
        const diff = yield* vcs.diff("git")

        expect(diff).toEqual(
          expect.arrayContaining([
            expect.objectContaining({
              file: weird,
              status: "added",
            }),
          ]),
        )
      }),
    { git: true },
  )

  it.instance(
    "diff('git') keeps batched patches aligned for type changes",
    () =>
      Effect.gen(function* () {
        if (process.platform === "win32") return

        const test = yield* TestInstance
        yield* write(path.join(test.directory, "a.txt"), "old\n")
        yield* write(path.join(test.directory, "b.txt"), "old\n")
        yield* git(test.directory, ["add", "."])
        yield* git(test.directory, ["commit", "--no-gpg-sign", "-m", "add files"])
        yield* remove(path.join(test.directory, "a.txt"))
        yield* symlink("target", path.join(test.directory, "a.txt"))
        yield* write(path.join(test.directory, "b.txt"), "new\n")

        const vcs = yield* init()
        const diff = yield* vcs.diff("git")
        const a = diff.find((item) => item.file === "a.txt")
        const b = diff.find((item) => item.file === "b.txt")

        expect(a?.patch).toContain("deleted file mode")
        expect(a?.patch).toContain("new file mode")
        expect(b?.patch).toContain("+new")
      }),
    { git: true },
  )

  it.instance(
    "diff('git') keeps carriage returns inside patch hunks",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        yield* write(path.join(test.directory, "file.txt"), "keep\nsame\rdiff --git inside\ndelete\n")
        yield* git(test.directory, ["add", "."])
        yield* git(test.directory, ["commit", "--no-gpg-sign", "-m", "add file"])
        yield* write(path.join(test.directory, "file.txt"), "keep\nadd\nsame\rdiff --git inside\n")

        const vcs = yield* init()
        const diff = yield* vcs.diff("git")
        const file = diff.find((item) => item.file === "file.txt")

        expect(file?.patch).toContain(" same\rdiff --git inside")
        expect(file?.patch).toContain("-delete")
        expect(() => parsePatch(file?.patch ?? "")).not.toThrow()
      }),
    { git: true },
    20_000,
  )

  it.instance(
    "summary omits patches and a single-file detail keeps full context",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        const lines = Array.from({ length: 30 }, (_, index) => `line ${index + 1}`).join("\n") + "\n"
        yield* write(path.join(test.directory, "a.txt"), lines)
        yield* write(path.join(test.directory, "b.txt"), "b\n")
        yield* git(test.directory, ["add", "."])
        yield* git(test.directory, ["commit", "--no-gpg-sign", "-m", "files"])
        yield* write(path.join(test.directory, "a.txt"), lines.replace("line 1", "LINE 1"))
        yield* write(path.join(test.directory, "b.txt"), "B\n")

        const vcs = yield* init()
        const summary = yield* vcs.diffSummary("git")
        const a = summary.files.find((item) => item.file === "a.txt")

        expect(a?.patch).toBeUndefined()
        expect(a?.additions).toBe(1)
        expect(a?.deletions).toBe(1)

        const detail = yield* vcs.diffFile("git", "a.txt")
        expect(detail).toHaveLength(1)
        expect(detail[0]?.patch).toContain("+LINE 1")
        expect(detail[0]?.patch).toContain(" line 30")
        expect(detail[0]?.patch).not.toContain("b.txt")
      }),
    { git: true },
    20_000,
  )

  it.instance(
    "summary marks binary files without fake line counts",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        yield* Effect.promise(() => fs.writeFile(path.join(test.directory, "image.bin"), Buffer.from([0, 1, 2, 3])))

        const vcs = yield* init()
        const summary = yield* vcs.diffSummary("git")
        const binary = summary.files.find((item) => item.file === "image.bin")

        expect(binary?.binary).toBe(true)
        expect(binary?.additions).toBe(0)
        expect(binary?.deletions).toBe(0)
        expect(binary?.patch).toBeUndefined()
      }),
    { git: true },
    20_000,
  )

  it.instance(
    "history modes require explicit immutable selections and report unrelated histories",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        yield* git(test.directory, ["branch", "-M", "source"])
        yield* write(path.join(test.directory, "source.txt"), "source\n")
        yield* git(test.directory, ["add", "."])
        yield* git(test.directory, ["commit", "--no-gpg-sign", "-m", "source root"])
        const source = yield* revParse(test.directory, "HEAD")
        yield* git(test.directory, ["checkout", "--orphan", "feature/orphan"])
        yield* git(test.directory, ["commit", "--allow-empty", "--no-gpg-sign", "-m", "orphan root"])
        const target = yield* revParse(test.directory, "HEAD")

        const vcs = yield* init()
        const committed = yield* vcs.diffSummary("committed")
        const branch = yield* vcs.diffSummary("branch")
        const unrelated = yield* vcs.diffSummary("branch", undefined, { sourceOid: source, targetOid: target })

        expect(committed).toMatchObject({ base: { state: "invalidCommit" }, files: [] })
        expect(branch).toMatchObject({ base: { state: "invalidCommit" }, files: [] })
        expect(unrelated).toMatchObject({ base: { state: "noMergeBase", ref: target }, files: [] })
      }),
    { git: true },
    20_000,
  )

  it.instance(
    "zero-commit repository lists worktree changes while rejecting empty history selections",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        yield* git(test.directory, ["checkout", "--orphan", "feature/first"])
        yield* write(path.join(test.directory, "first.txt"), "hello\n")
        yield* git(test.directory, ["add", "."])

        const vcs = yield* init()
        const staged = yield* vcs.diffSummary("staged")
        const uncommitted = yield* vcs.diffSummary("git")
        const uncommittedDeferred = yield* vcs.diffSummary("git", "deferred")
        const uncommittedCounts = yield* vcs.diffSummary("git", "only")
        const committed = yield* vcs.diffSummary("committed")
        const committedDeferred = yield* vcs.diffSummary("committed", "deferred")
        const committedCounts = yield* vcs.diffSummary("committed", "only")
        const branch = yield* vcs.diffSummary("branch")
        const branchCounts = yield* vcs.diffSummary("branch", "only")
        const detail = yield* vcs.diffFile("git", "first.txt")

        expect(staged.base.state).toBe("ok")
        expect(staged.files).toEqual(
          expect.arrayContaining([expect.objectContaining({ file: "first.txt", status: "added" })]),
        )
        const firstFile = expect.objectContaining({
          file: "first.txt",
          additions: 1,
          deletions: 0,
          status: "added",
        })
        expect(uncommitted.files).toContainEqual(firstFile)
        expect(uncommittedDeferred.files).toContainEqual(firstFile)
        expect(uncommittedDeferred.counts).toBe("complete")
        expect(uncommittedCounts.files).toContainEqual(
          expect.objectContaining({ file: "first.txt", additions: 1, deletions: 0 }),
        )
        expect(uncommittedCounts.counts).toBe("complete")
        expect(committed.base.state).toBe("invalidCommit")
        expect(committed.files).toEqual([])
        expect(committedDeferred.base.state).toBe("invalidCommit")
        expect(committedDeferred.files).toEqual([])
        expect(committedDeferred.counts).toBe("complete")
        expect(committedCounts.base.state).toBe("invalidCommit")
        expect(committedCounts.files).toEqual([])
        expect(committedCounts.counts).toBe("complete")
        expect(branch.base.state).toBe("invalidCommit")
        expect(branch.files).toEqual([])
        expect(branchCounts.base.state).toBe("invalidCommit")
        expect(branchCounts.files).toEqual([])
        expect(branchCounts.counts).toBe("complete")
        expect(detail).toHaveLength(1)
        expect(detail[0]?.patch).toContain("+hello")
      }),
    { git: true },
    20_000,
  )

  it.instance(
    "zero-commit git diff keeps cwd-relative paths for a subdirectory project",
    () =>
      Effect.gen(function* () {
        const tmp = yield* tmpdirScoped({ git: true })
        const dir = path.join(tmp, "sub")
        yield* write(path.join(dir, "first.txt"), "hello\n")
        yield* git(tmp, ["add", "."])

        const diff = yield* Effect.gen(function* () {
          const vcs = yield* init()
          return yield* vcs.diff("git")
        }).pipe(provideInstance(dir))
        const file = diff.find((item) => item.file === "sub/first.txt")

        expect(file?.patch).toContain("+hello")
      }),
    { git: true },
    20_000,
  )

  it.instance(
    "diff and single-file detail treat glob characters literally",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        yield* write(path.join(test.directory, "a[1].txt"), "old\n")
        yield* write(path.join(test.directory, "a1.txt"), "old\n")
        yield* git(test.directory, ["add", "."])
        yield* git(test.directory, ["commit", "--no-gpg-sign", "-m", "glob files"])
        yield* write(path.join(test.directory, "a[1].txt"), "bracket-new\n")
        yield* write(path.join(test.directory, "a1.txt"), "plain-new\n")

        const vcs = yield* init()
        const diff = yield* vcs.diff("unstaged")
        const detail = yield* vcs.diffFile("git", "a[1].txt")
        const bracket = diff.find((item) => item.file === "a[1].txt")
        const plain = diff.find((item) => item.file === "a1.txt")

        expect(bracket?.patch).toContain("+bracket-new")
        expect(bracket?.patch).not.toContain("a1.txt")
        expect(plain?.patch).toContain("+plain-new")
        expect(detail).toHaveLength(1)
        expect(detail[0]?.file).toBe("a[1].txt")
        expect(detail[0]?.patch).toContain("+bracket-new")
      }),
    { git: true },
    20_000,
  )

  it.instance(
    "diff, summary and detail keep repository-root paths for a subdirectory project",
    () =>
      Effect.gen(function* () {
        const tmp = yield* tmpdirScoped({ git: true })
        const dir = path.join(tmp, "sub")
        yield* write(path.join(dir, "f.txt"), "old\n")
        yield* git(tmp, ["add", "."])
        yield* git(tmp, ["commit", "--no-gpg-sign", "-m", "sub file"])
        yield* write(path.join(dir, "f.txt"), "new\n")
        yield* write(path.join(dir, "new.txt"), "untracked\n")

        const [diff, summary, deferred, deferredUnstaged, detail, untracked, escaped] =
          yield* Effect.gen(function* () {
            const vcs = yield* init()
            return yield* Effect.all(
              [
                vcs.diff("unstaged"),
                vcs.diffSummary("git"),
                vcs.diffSummary("git", "deferred"),
                vcs.diffSummary("unstaged", "deferred"),
                vcs.diffFile("git", "sub/f.txt"),
                vcs.diffFile("git", "sub/new.txt"),
                vcs.diffFile("git", "../x"),
              ],
              { concurrency: 1 },
            )
          }).pipe(provideInstance(dir))
        const deferredFile = (result: typeof deferred) => result.files.find((item) => item.file === "sub/new.txt")
        const deferredTracked = (result: typeof deferred) => result.files.find((item) => item.file === "sub/f.txt")

        expect(diff.find((item) => item.file === "sub/f.txt")?.patch).toContain("+new")
        expect(summary.files).toEqual(
          expect.arrayContaining([expect.objectContaining({ file: "sub/f.txt", status: "modified" })]),
        )
        expect(deferredTracked(deferred)).toMatchObject({ additions: -1, deletions: -1 })
        expect(deferredTracked(deferredUnstaged)).toMatchObject({ additions: -1, deletions: -1 })
        expect(deferredFile(deferred)).toMatchObject({ additions: 1, deletions: 0, status: "added" })
        expect(deferredFile(deferredUnstaged)).toMatchObject({ additions: 1, deletions: 0, status: "added" })
        expect(detail).toHaveLength(1)
        expect(detail[0]?.file).toBe("sub/f.txt")
        expect(detail[0]?.patch).toContain("+new")
        expect(untracked).toHaveLength(1)
        expect(untracked[0]?.file).toBe("sub/new.txt")
        expect(untracked[0]?.patch).toContain("+untracked")
        expect(escaped).toEqual([])
      }),
    { git: true },
    20_000,
  )

  it.instance(
    "staged committed unstaged and git ranges keep their distinct commit/index/worktree semantics",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        yield* write(path.join(test.directory, "file.txt"), "one\n")
        yield* git(test.directory, ["add", "."])
        yield* git(test.directory, ["commit", "--no-gpg-sign", "-m", "first"])
        yield* write(path.join(test.directory, "file.txt"), "two\n")
        yield* write(path.join(test.directory, "second.txt"), "second\n")
        yield* git(test.directory, ["add", "."])
        yield* git(test.directory, ["commit", "--no-gpg-sign", "-m", "second"])
        const head = yield* revParse(test.directory, "HEAD")
        yield* write(path.join(test.directory, "file.txt"), "three\n")
        yield* write(path.join(test.directory, "staged.txt"), "staged\n")
        yield* git(test.directory, ["add", "staged.txt"])
        yield* write(path.join(test.directory, "untracked.txt"), "untracked\n")

        const vcs = yield* init()
        const [staged, committed, unstaged, uncommitted] = yield* Effect.all(
          [
            vcs.diffSummary("staged"),
            vcs.diffSummary("committed", undefined, { commitOid: head }),
            vcs.diffSummary("unstaged"),
            vcs.diffSummary("git"),
          ],
          { concurrency: 1 },
        )
        const files = (summary: typeof staged) => summary.files.map((item) => item.file).sort()

        expect(files(staged)).toEqual(["staged.txt"])
        expect(files(committed)).toEqual(["file.txt", "second.txt"])
        expect(files(unstaged)).toEqual(["file.txt", "untracked.txt"])
        expect(files(uncommitted)).toEqual(["file.txt", "staged.txt", "untracked.txt"])

        const metadata = yield* vcs.diffSummary("unstaged", "deferred")
        expect(metadata.counts).toBe("deferred")
        expect(metadata.files).toEqual(
          expect.arrayContaining([
            expect.objectContaining({ file: "file.txt", additions: -1, deletions: -1 }),
            expect.objectContaining({ file: "untracked.txt", additions: 1, deletions: 0 }),
          ]),
        )

        const counts = yield* vcs.diffSummary("unstaged", "only")
        expect(counts.counts).toBe("complete")
        expect(counts.files).toEqual(
          expect.arrayContaining([expect.objectContaining({ file: "file.txt", additions: 1, deletions: 1 })]),
        )
        expect(counts.files.map((item) => item.file)).not.toContain("untracked.txt")

        const complete = yield* vcs.diffSummary("unstaged")
        expect(complete.counts).toBeUndefined()
        expect(complete.files.find((item) => item.file === "untracked.txt")?.additions).toBe(1)
      }),
    { git: true },
    20_000,
  )

  it.instance(
    "staged worktree reversions keep uncommitted and unstaged ranges distinct",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        yield* write(path.join(test.directory, "file.txt"), "one\n")
        yield* git(test.directory, ["add", "."])
        yield* git(test.directory, ["commit", "--no-gpg-sign", "-m", "base"])
        yield* write(path.join(test.directory, "file.txt"), "two\n")
        yield* git(test.directory, ["add", "file.txt"])
        yield* write(path.join(test.directory, "file.txt"), "one\n")

        const vcs = yield* init()
        const [uncommitted, unstaged] = yield* Effect.all(
          [vcs.diffSummary("git", "deferred"), vcs.diffSummary("unstaged", "deferred")],
          { concurrency: 1 },
        )

        expect(uncommitted.files.map((item) => item.file)).not.toContain("file.txt")
        expect(unstaged.files).toEqual(
          expect.arrayContaining([expect.objectContaining({ file: "file.txt", status: "modified" })]),
        )
      }),
    { git: true },
    20_000,
  )

  it.instance(
    "large untracked worktrees keep every path and defer expensive line scans",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        yield* write(path.join(test.directory, "tracked.txt"), "base\n")
        yield* git(test.directory, ["add", "."])
        yield* git(test.directory, ["commit", "--no-gpg-sign", "-m", "base"])
        yield* Effect.forEach(
          Array.from({ length: 301 }, (_, index) => index),
          (index) => write(path.join(test.directory, "many", `file-${index}.txt`), `${index}\n`),
        )

        const vcs = yield* init()
        const metadata = yield* vcs.diffSummary("unstaged", "deferred")
        expect(metadata.files).toHaveLength(301)
        expect(metadata.counts).toBe("complete")
        expect(metadata.files.every((item) => item.additions === -1 && item.deletions === -1)).toBe(true)

        const counts = yield* vcs.diffSummary("unstaged", "only")
        expect(counts.files).toEqual([])
        const detail = yield* vcs.diffFile("unstaged", "many/file-17.txt")
        expect(detail[0]?.additions).toBe(1)
      }),
    { git: true },
    30_000,
  )

  it.instance(
    "empty and mode-only changes return terminal no-text-diff results",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        yield* write(path.join(test.directory, "empty.txt"), "")
        yield* write(path.join(test.directory, "mode.txt"), "same\n")
        yield* git(test.directory, ["add", "."])

        const vcs = yield* init()
        const summary = yield* vcs.diffSummary("git")
        const detail = yield* vcs.diffFile("git", "empty.txt")

        expect(summary.files).toEqual(
          expect.arrayContaining([
            expect.objectContaining({ file: "empty.txt", status: "added", additions: 0, deletions: 0 }),
          ]),
        )
        expect(detail).toHaveLength(1)
        expect(detail[0]).toMatchObject({ file: "empty.txt", status: "added", noTextDiff: true })
        yield* git(test.directory, ["commit", "--no-gpg-sign", "-m", "mode file"])
        yield* git(test.directory, ["update-index", "--chmod=+x", "mode.txt"])

        const modeSummary = yield* vcs.diffSummary("staged")
        const modeDetail = yield* vcs.diffFile("staged", "mode.txt")

        expect(modeSummary.files).toEqual(
          expect.arrayContaining([
            expect.objectContaining({ file: "mode.txt", status: "modified", additions: 0, deletions: 0 }),
          ]),
        )
        expect(modeDetail).toHaveLength(1)
        expect(modeDetail[0]).toMatchObject({ file: "mode.txt", status: "modified", noTextDiff: true })
      }),
    { git: true },
    20_000,
  )

  it.instance(
    "special filenames round-trip through summary and detail",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        const names = ["space file.txt", "中文 [bracket].txt", "hash#name.txt"]
        for (const name of names) yield* write(path.join(test.directory, name), "old\n")
        yield* git(test.directory, ["add", "."])
        yield* git(test.directory, ["commit", "--no-gpg-sign", "-m", "special names"])
        for (const name of names) yield* write(path.join(test.directory, name), `new ${name}\n`)

        const vcs = yield* init()
        const summary = yield* vcs.diffSummary("git")
        expect(summary.files.map((item) => item.file).sort()).toEqual([...names].sort())
        for (const name of names) {
          const detail = yield* vcs.diffFile("git", name)
          expect(detail).toHaveLength(1)
          expect(detail[0]?.file).toBe(name)
          expect(detail[0]?.patch).toContain(`+new ${name}`)
        }
      }),
    { git: true },
    20_000,
  )

  fakeGitIt.live("summary never reads patches and detail scopes every command to the selected file", () =>
    Effect.gen(function* () {
      const directory = yield* tmpdirScoped({ git: true })
      const calls: GitCall[] = []
      yield* withRecordingGit(
        directory,
        calls,
        Effect.gen(function* () {
          const vcs = yield* Vcs.Service
          const summary = yield* vcs.diffSummary("git")
          expect(summary.files).toEqual(
            expect.arrayContaining([expect.objectContaining({ file: "a.txt", additions: 1, deletions: 1 })]),
          )
          expect(calls.some((call) => call.name === "patch" || call.name === "patchAll")).toBe(false)

          const summaryCalls = calls.length
          const detail = yield* vcs.diffFile("git", "a.txt")
          expect(detail).toHaveLength(1)

          const detailCalls = calls.slice(summaryCalls)
          expect(detailCalls.filter((call) => call.name === "patch")).toEqual([{ name: "patch", file: "a.txt" }])
          expect(
            detailCalls.filter((call) => call.name === "diff" || call.name === "stats" || call.name === "status"),
          ).toEqual(
            expect.arrayContaining([
              { name: "diff", path: "a.txt" },
              { name: "stats", path: "a.txt" },
              expect.objectContaining({ name: "status", file: "a.txt" }),
            ]),
          )
          expect(
            detailCalls.every((call) => call.path === "a.txt" || call.file === "a.txt" || call.name === "patch"),
          ).toBe(true)
        }),
      )
    }),
  )

  fakeGitIt.live("split summary reads never mix metadata, counts, or untracked files", () =>
    Effect.gen(function* () {
      const directory = yield* tmpdirScoped({ git: true })
      const calls: GitCall[] = []
      yield* withRecordingGit(
        directory,
        calls,
        Effect.gen(function* () {
          const vcs = yield* Vcs.Service
          const metadata = yield* vcs.diffSummary("git", "deferred")
          expect(metadata.counts).toBe("deferred")
          expect(metadata.files[0]?.additions).toBe(-1)
          expect(calls.some((call) => call.name === "stats")).toBe(false)
          expect(calls.some((call) => call.name === "patch" || call.name === "patchAll")).toBe(false)

          calls.length = 0
          const counts = yield* vcs.diffSummary("git", "only")
          expect(counts.counts).toBe("complete")
          expect(calls).toEqual([{ name: "stats", path: undefined }])
          expect(calls.some((call) => call.name === "diff" || call.name === "patch")).toBe(false)

          calls.length = 0
          const unstaged = yield* vcs.diffSummary("unstaged", "deferred")
          expect(unstaged.counts).toBe("deferred")
          expect(calls.map((call) => call.name).sort()).toEqual(["diff", "status"])
          expect(calls.some((call) => call.name === "patch" || call.name === "patchUntracked")).toBe(false)

          calls.length = 0
          const unstagedCounts = yield* vcs.diffSummary("unstaged", "only")
          expect(unstagedCounts.counts).toBe("complete")
          expect(calls).toEqual([{ name: "stats", path: undefined }])
        }),
      )
    }),
  )

  fakeGitIt.live("deferred untracked-only summaries skip the batch scan and the empty counts phase", () =>
    Effect.gen(function* () {
      const directory = yield* tmpdirScoped({ git: true })
      const calls: GitCall[] = []
      const untracked = Array.from({ length: 301 }, (_, index) => ({
        file: `many/file-${String(index).padStart(3, "0")}.txt`,
        code: "??",
        status: "added" as const,
      }))
      yield* withRecordingGit(
        directory,
        calls,
        Effect.gen(function* () {
          const vcs = yield* Vcs.Service
          const summary = yield* vcs.diffSummary("unstaged", "deferred")
          expect(summary.files).toHaveLength(301)
          expect(summary.counts).toBe("complete")
          expect(summary.files.every((file) => file.additions === -1 && file.deletions === -1)).toBe(true)
          expect(calls.map((call) => call.name).sort()).toEqual(["diff", "status"])
        }),
        { items: [], status: untracked },
      )
    }),
  )

  fakeGitIt.live("summary reads return every mixed-case result in the same order with one stats read", () =>
    Effect.gen(function* () {
      const directory = yield* tmpdirScoped({ git: true })
      const calls: GitCall[] = []
      const stats = Array.from({ length: 501 }, (_, index) => ({
        file: `${index % 2 === 0 ? "A" : "a"}-${String(index).padStart(3, "0")}.txt`,
        additions: 1,
        deletions: 0,
      })).toSorted((a, b) => (a.file < b.file ? -1 : a.file > b.file ? 1 : 0))
      const items: Git.Item[] = stats.map((stat) => ({
        file: stat.file,
        code: "M",
        status: "modified",
      }))
      const expected = stats
        .toSorted((a, b) => a.file.localeCompare(b.file))
        .map((stat) => stat.file)
      expect(stats.map((stat) => stat.file)).not.toEqual(expected)
      yield* withRecordingGit(
        directory,
        calls,
        Effect.gen(function* () {
          const vcs = yield* Vcs.Service
          const deferred = yield* vcs.diffSummary("git", "deferred")
          expect(deferred.files.map((file) => file.file)).toEqual(expected)
          expect(deferred.files).toHaveLength(501)
          expect(deferred.counts).toBe("deferred")

          calls.length = 0
          const moving = yield* vcs.diffSummary("git", "only")
          expect(moving.files).toHaveLength(501)
          expect(moving.files.map((file) => file.file)).toEqual(expected)
          expect(moving.files.map((file) => file.file)).toEqual(deferred.files.map((file) => file.file))
          expect(moving.counts).toBe("complete")
          expect(calls).toEqual([{ name: "stats", path: undefined }])

          calls.length = 0
          const explicit = yield* vcs.diffSummary("branch", "only", {
            sourceOid: "a".repeat(40),
            targetOid: "b".repeat(40),
          })
          expect(explicit.files).toHaveLength(501)
          expect(explicit.files.map((file) => file.file)).toEqual(expected)
          expect(explicit.counts).toBe("complete")
          expect(calls).toEqual([{ name: "stats", path: undefined }])
        }),
        { stats, items },
      )
    }),
  )

  it.instance(
    "commit picker pages stay anchored to one head and explicit commits report their resolution",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        const root = yield* revParse(test.directory, "HEAD")
        yield* write(path.join(test.directory, "a.txt"), "one\n")
        yield* git(test.directory, ["add", "."])
        yield* commit(test.directory, 1, "first")
        const first = yield* revParse(test.directory, "HEAD")
        yield* write(path.join(test.directory, "a.txt"), "two\n")
        yield* git(test.directory, ["add", "."])
        yield* commit(test.directory, 2, "second")
        const second = yield* revParse(test.directory, "HEAD")
        yield* write(path.join(test.directory, "b.txt"), "b\n")
        yield* git(test.directory, ["add", "."])
        yield* commit(test.directory, 3, "third")
        const third = yield* revParse(test.directory, "HEAD")
        const vcs = yield* init()

        const page1 = yield* vcs.commits(2)
        expect(page1.commits.map((item) => item.authoredAt)).toEqual([3, 2])
        expect(page1.headOid).toBe(third)
        expect(page1.commits.map((item) => item.oid)).toEqual([third, second])
        expect(page1.commits[0]).toMatchObject({ subject: "third", parentCount: 1, isHead: true })
        expect(page1.nextCursor).toBeTruthy()

        // A new commit while paging must neither shift nor duplicate the old page.
        yield* write(path.join(test.directory, "c.txt"), "c\n")
        yield* git(test.directory, ["add", "."])
        yield* commit(test.directory, 4, "fourth")
        const fourth = yield* revParse(test.directory, "HEAD")
        const page2 = yield* vcs.commits(2, page1.nextCursor)
        expect(page2.commits.map((item) => item.oid)).toEqual([first, root])
        expect(page2.nextCursor).toBeUndefined()
        const fresh = yield* vcs.commits(2)
        expect(fresh.headOid).toBe(fourth)
        expect(fresh.commits.map((item) => item.oid)).toEqual([fourth, third])

        const rootSummary = yield* vcs.diffSummary("committed", "deferred", { commitOid: root })
        expect(rootSummary.base.state).toBe("ok")
        expect(rootSummary.resolution).toMatchObject({ kind: "committed", commitOid: root, parentCount: 0 })
        expect(rootSummary.files).toEqual([])
        expect(rootSummary.counts).toBe("complete")

        const firstSummary = yield* vcs.diffSummary("committed", "deferred", { commitOid: first })
        expect(firstSummary.resolution).toMatchObject({
          kind: "committed",
          commitOid: first,
          parentOid: root,
          parentCount: 1,
          subject: "first",
        })
        expect(firstSummary.files.map((item) => item.file)).toEqual(["a.txt"])

        const counts = yield* vcs.diffSummary("committed", "only", { commitOid: second })
        expect(counts.counts).toBe("complete")
        expect(counts.resolution).toMatchObject({ kind: "committed", commitOid: second, parentOid: first })
        expect(counts.files.map((item) => item.file)).toEqual(["a.txt"])

        const detail = yield* vcs.diffFile("committed", "a.txt", { commitOid: second })
        expect(detail[0]?.patch).toContain("+two")

        const unknown = yield* vcs.diffSummary("committed", undefined, { commitOid: "f".repeat(40) })
        expect(unknown.base.state).toBe("invalidCommit")
        const blob = yield* revParse(test.directory, "HEAD:a.txt")
        const notCommit = yield* vcs.diffSummary("committed", undefined, { commitOid: blob })
        expect(notCommit.base.state).toBe("invalidCommit")
      }),
    { git: true },
    30_000,
  )

  it.instance(
    "commit summaries read subjects from the commit object",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        yield* git(test.directory, ["commit", "--allow-empty", "--no-gpg-sign", "-m", "single line"])
        const single = yield* revParse(test.directory, "HEAD")
        yield* git(test.directory, [
          "commit",
          "--allow-empty",
          "--no-gpg-sign",
          "-m",
          "multi line subject",
          "-m",
          "body line",
        ])
        const multiline = yield* revParse(test.directory, "HEAD")
        yield* git(test.directory, ["commit", "--allow-empty", "--allow-empty-message", "--no-gpg-sign", "-m", ""])
        const empty = yield* revParse(test.directory, "HEAD")

        const vcs = yield* init()
        const singleSummary = yield* vcs.diffSummary("committed", undefined, { commitOid: single })
        const multilineSummary = yield* vcs.diffSummary("committed", undefined, { commitOid: multiline })
        const emptySummary = yield* vcs.diffSummary("committed", undefined, { commitOid: empty })
        expect(singleSummary.resolution).toMatchObject({ subject: "single line" })
        expect(multilineSummary.resolution).toMatchObject({ subject: "multi line subject" })
        expect(emptySummary.resolution).toMatchObject({ subject: empty.slice(0, 7) })
      }),
    { git: true },
    30_000,
  )

  it.instance(
    "merge commits compare against the first parent and report the parent count",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        yield* git(test.directory, ["checkout", "-B", "main"])
        yield* git(test.directory, ["checkout", "-b", "feature"])
        yield* write(path.join(test.directory, "feature.txt"), "feature\n")
        yield* git(test.directory, ["add", "."])
        yield* git(test.directory, ["commit", "--no-gpg-sign", "-m", "feature work"])
        yield* git(test.directory, ["checkout", "main"])
        yield* write(path.join(test.directory, "main.txt"), "main\n")
        yield* git(test.directory, ["add", "."])
        yield* git(test.directory, ["commit", "--no-gpg-sign", "-m", "main work"])
        const firstParent = yield* revParse(test.directory, "HEAD")
        yield* git(test.directory, ["merge", "--no-ff", "-m", "merge feature", "feature"])
        const merge = yield* revParse(test.directory, "HEAD")
        const vcs = yield* init()

        const summary = yield* vcs.diffSummary("committed", "deferred", { commitOid: merge })
        expect(summary.base.state).toBe("ok")
        expect(summary.resolution).toMatchObject({
          kind: "committed",
          commitOid: merge,
          parentOid: firstParent,
          parentCount: 2,
          subject: "merge feature",
        })
        expect(summary.files.map((item) => item.file)).toEqual(["feature.txt"])

        const detail = yield* vcs.diffFile("committed", "feature.txt", { commitOid: merge })
        expect(detail[0]?.patch).toContain("+feature")
      }),
    { git: true },
    30_000,
  )

  it.instance(
    "shallow clones report a missing parent instead of diffing the whole tree",
    () =>
      Effect.gen(function* () {
        const origin = yield* tmpdirScoped({ git: true })
        yield* write(path.join(origin, "a.txt"), "one\n")
        yield* git(origin, ["add", "."])
        yield* git(origin, ["commit", "--no-gpg-sign", "-m", "first"])
        yield* write(path.join(origin, "a.txt"), "two\n")
        yield* git(origin, ["add", "."])
        yield* git(origin, ["commit", "--no-gpg-sign", "-m", "second"])
        const shallow = yield* tmpdirScoped()
        const url = `file:///${origin.replace(/\\/g, "/")}`
        const cloned = yield* Git.Service.use((git) =>
          git.run(["clone", "--depth", "1", url, shallow], { cwd: shallow }),
        )
        expect(cloned.exitCode).toBe(0)

        yield* Effect.gen(function* () {
          const vcs = yield* init()
          const head = yield* revParse(shallow, "HEAD")
          const pinned = yield* vcs.diffSummary("committed", "deferred", { commitOid: head })
          expect(pinned.base.state).toBe("missingParent")
          expect(pinned.files).toEqual([])
          expect(pinned.counts).toBe("complete")

          const counts = yield* vcs.diffSummary("committed", "only", { commitOid: head })
          expect(counts.base.state).toBe("missingParent")
          expect(counts.counts).toBe("complete")

          const detail = yield* vcs.diff("committed", { commitOid: head })
          expect(detail).toEqual([])
          const fileDetail = yield* vcs.diffFile("committed", "a.txt", { commitOid: head })
          expect(fileDetail).toEqual([])

          const missingSelection = yield* vcs.diffSummary("committed")
          expect(missingSelection.base.state).toBe("invalidCommit")
          expect(missingSelection.files).toEqual([])
        }).pipe(provideInstance(shallow))
      }),
    { git: true },
    30_000,
  )

  it.instance(
    "sha256 root commits use the matching empty tree",
    () =>
      Effect.gen(function* () {
        const directory = yield* tmpdirScoped()
        yield* git(directory, ["init", "--object-format=sha256"])
        yield* git(directory, ["config", "user.email", "test@opencode.test"])
        yield* git(directory, ["config", "user.name", "Test"])
        yield* write(path.join(directory, "a.txt"), "sha256\n")
        yield* git(directory, ["add", "a.txt"])
        yield* git(directory, ["commit", "--no-gpg-sign", "-m", "sha256 root"])

        yield* Effect.gen(function* () {
          const vcs = yield* init()
          const head = yield* revParse(directory, "HEAD")
          expect(head).toHaveLength(64)
          const summary = yield* vcs.diffSummary("committed", "only", { commitOid: head })
          expect(summary).toMatchObject({
            base: { state: "ok" },
            counts: "complete",
            resolution: { kind: "committed", commitOid: head, parentCount: 0 },
          })
          expect(summary.files).toMatchObject([{ file: "a.txt", additions: 1, deletions: 0 }])
          const detail = yield* vcs.diffFile("committed", "a.txt", { commitOid: head })
          expect(detail[0]?.patch).toContain("+sha256")
          const page = yield* vcs.commits(10)
          expect(page.commits.map((item) => item.oid)).toEqual([head])
        }).pipe(provideInstance(directory))
      }),
    { git: true },
    30_000,
  )

  it.instance(
    "branch picker shares ref discovery and branch ranges compare commits from their merge-base",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        yield* git(test.directory, ["branch", "-M", "develop"])
        yield* write(path.join(test.directory, "develop.txt"), "develop\n")
        yield* git(test.directory, ["add", "."])
        yield* git(test.directory, ["commit", "--no-gpg-sign", "-m", "develop work"])
        const develop = yield* revParse(test.directory, "HEAD")
        yield* git(test.directory, ["checkout", "-b", "feature"])
        yield* write(path.join(test.directory, "feature.txt"), "feature\n")
        yield* git(test.directory, ["add", "."])
        yield* git(test.directory, ["commit", "--no-gpg-sign", "-m", "feature work"])
        const feature = yield* revParse(test.directory, "HEAD")
        yield* git(test.directory, ["update-ref", "refs/remotes/origin/develop", "develop"])
        yield* git(test.directory, ["symbolic-ref", "refs/remotes/origin/HEAD", "refs/remotes/origin/develop"])
        yield* git(test.directory, ["tag", "v1"])
        const vcs = yield* init()

        const list = yield* vcs.branches()
        const refs = list.branches.map((item) => item.ref)
        expect(list.currentRef).toBe("refs/heads/feature")
        expect(list.headOid).toBe(feature)
        expect(list.truncated).toBe(false)
        expect(refs).toContain("refs/heads/develop")
        expect(refs).toContain("refs/heads/feature")
        expect(refs).toContain("refs/remotes/origin/develop")
        expect(refs).not.toContain("refs/remotes/origin/HEAD")
        expect(refs).not.toContain("refs/tags/v1")
        expect(list.branches.find((item) => item.ref === "refs/heads/feature")?.isCurrent).toBe(true)
        expect(list.branches.find((item) => item.ref === "refs/heads/develop")?.oid).toBe(develop)

        const summary = yield* vcs.diffSummary("branch", "deferred", {
          sourceOid: feature,
          targetOid: develop,
        })
        expect(summary.base.state).toBe("ok")
        expect(summary.resolution).toEqual({
          kind: "branch",
          sourceOid: feature,
          targetOid: develop,
          mergeBaseOid: develop,
        })
        expect(summary.files.map((item) => item.file)).toEqual(["feature.txt"])
        const diff = yield* vcs.diff("branch", { sourceOid: feature, targetOid: develop })
        expect(diff.map((item) => item.file)).toEqual(["feature.txt"])

        // Worktree and index content must not leak into the committed branch range.
        yield* write(path.join(test.directory, "feature.txt"), "dirty worktree\n")
        yield* write(path.join(test.directory, "staged.txt"), "staged\n")
        yield* git(test.directory, ["add", "staged.txt"])
        const again = yield* vcs.diffSummary("branch", "only", {
          sourceOid: feature,
          targetOid: develop,
        })
        expect(again.counts).toBe("complete")
        expect(again.resolution).toEqual(summary.resolution)
        expect(again.files.map((item) => item.file)).toEqual(["feature.txt"])
        const detail = yield* vcs.diffFile("branch", "feature.txt", {
          sourceOid: feature,
          targetOid: develop,
        })
        expect(detail[0]?.patch).toContain("+feature")
        expect(detail[0]?.patch).not.toContain("dirty worktree")

        const same = yield* vcs.diffSummary("branch", "deferred", {
          sourceOid: feature,
          targetOid: feature,
        })
        expect(same.base.state).toBe("ok")
        expect(same.files).toEqual([])
        expect(same.resolution).toEqual({
          kind: "branch",
          sourceOid: feature,
          targetOid: feature,
          mergeBaseOid: feature,
        })

        const missing = yield* vcs.diffSummary("branch", undefined, {
          sourceOid: feature,
          targetOid: "e".repeat(40),
        })
        expect(missing.base.state).toBe("baseMissing")
        expect(missing.files).toEqual([])
      }),
    { git: true },
    30_000,
  )

  it.instance(
    "in-process untracked stats report text line counts and binary flag without per-file git processes",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        yield* write(path.join(test.directory, "tracked.txt"), "base\n")
        yield* git(test.directory, ["add", "."])
        yield* git(test.directory, ["commit", "--no-gpg-sign", "-m", "base"])

        yield* write(path.join(test.directory, "tracked.txt"), "base\nupdated\n")
        yield* write(path.join(test.directory, "untracked.txt"), "line1\nline2\nline3")
        yield* Effect.promise(() =>
          Bun.write(path.join(test.directory, "asset.bin"), new Uint8Array([0, 1, 2, 3, 4])),
        )

        const vcs = yield* init()
        for (const mode of ["git", "unstaged"] as const) {
          const summary = yield* vcs.diffSummary(mode)
          const byFile = new Map(summary.files.map((item) => [item.file, item]))
          expect(byFile.get("tracked.txt")).toMatchObject({ additions: 1, deletions: 0 })
          expect(byFile.get("untracked.txt")).toMatchObject({ additions: 3, deletions: 0 })
          expect(byFile.get("asset.bin")).toMatchObject({ additions: 0, deletions: 0, binary: true })

          const deferred = yield* vcs.diffSummary(mode, "deferred")
          const deferredByFile = new Map(deferred.files.map((item) => [item.file, item]))
          expect(deferredByFile.get("tracked.txt")).toMatchObject({ additions: -1, deletions: -1 })
          expect(deferredByFile.get("untracked.txt")).toMatchObject({ additions: 3, deletions: 0 })
          expect(deferredByFile.get("asset.bin")).toMatchObject({ additions: 0, deletions: 0, binary: true })
        }

        const status = yield* vcs.status()
        const statusByFile = new Map(status.map((item) => [item.file, item]))
        expect(statusByFile.get("untracked.txt")).toMatchObject({ additions: 3, deletions: 0, status: "added" })
      }),
    { git: true },
    30_000,
  )
})
