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

function recordingGit(calls: GitCall[]): Git.Interface {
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
        return []
      }),
    diff: (_cwd, _ref, query) =>
      Effect.sync(() => {
        calls.push({ name: "diff", path: query?.path })
        return [item]
      }),
    stats: (_cwd, _ref, query) =>
      Effect.sync(() => {
        calls.push({ name: "stats", path: query?.path })
        return [stat]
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
    statUntracked: (_cwd, file) =>
      Effect.sync(() => {
        calls.push({ name: "statUntracked", file })
        return stat
      }),
    applyPatch: () =>
      value({ exitCode: 0, text: () => "", stdout: Buffer.alloc(0), stderr: Buffer.alloc(0), truncated: false }),
  }
}

function withRecordingGit<A, E, R>(directory: string, calls: GitCall[], effect: Effect.Effect<A, E, R | Vcs.Service>) {
  const gitLayer = Layer.succeed(Git.Service, Git.Service.of(recordingGit(calls)))
  const vcsLayer = Vcs.layer.pipe(Layer.provide(gitLayer), Layer.provide(EventV2Bridge.defaultLayer))
  return effect.pipe(Effect.provide(vcsLayer), provideInstance(directory), Effect.provide(testInstanceStoreLayer))
}

const git = Effect.fn("VcsTest.git")(function* (cwd: string, args: string[]) {
  const result = yield* Git.Service.use((git) => git.run(args, { cwd }))
  if (result.exitCode !== 0) throw new Error(`git ${args.join(" ")} failed: ${result.stderr.toString("utf8")}`)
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
    "diff('branch') returns changes against default branch",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        yield* git(test.directory, ["branch", "-M", "main"])
        yield* git(test.directory, ["checkout", "-b", "feature/test"])
        yield* write(path.join(test.directory, "branch.txt"), "hello\n")
        yield* git(test.directory, ["add", "."])
        yield* git(test.directory, ["commit", "--no-gpg-sign", "-m", "branch file"])

        const vcs = yield* init()
        const diff = yield* vcs.diff("branch")

        expect(diff).toEqual(
          expect.arrayContaining([
            expect.objectContaining({
              file: "branch.txt",
              status: "added",
            }),
          ]),
        )
      }),
    { git: true },
    20_000,
  )

  it.instance(
    "branch range resolves a local develop base and compares commits only",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        yield* git(test.directory, ["branch", "-M", "develop"])
        yield* write(path.join(test.directory, "base.txt"), "base\n")
        yield* git(test.directory, ["add", "."])
        yield* git(test.directory, ["commit", "--no-gpg-sign", "-m", "base"])
        yield* git(test.directory, ["checkout", "-b", "feature/test"])
        yield* write(path.join(test.directory, "feature.txt"), "feature\n")
        yield* git(test.directory, ["add", "."])
        yield* git(test.directory, ["commit", "--no-gpg-sign", "-m", "feature"])
        yield* write(path.join(test.directory, "base.txt"), "base changed\n")
        yield* write(path.join(test.directory, "untracked.txt"), "new\n")

        const vcs = yield* init()
        const summary = yield* vcs.diffSummary("branch")

        expect(summary.base.state).toBe("ok")
        expect(summary.base.name).toBe("develop")
        expect(summary.base.mergeBase).toBeDefined()
        expect(summary.files).toEqual(
          expect.arrayContaining([expect.objectContaining({ file: "feature.txt", status: "added" })]),
        )
        expect(summary.files.map((item) => item.file)).toEqual(["feature.txt"])
      }),
    { git: true },
    20_000,
  )

  it.instance(
    "branch range excludes worktree changes while on the base branch",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        yield* git(test.directory, ["branch", "-M", "develop"])
        yield* write(path.join(test.directory, "file.txt"), "original\n")
        yield* git(test.directory, ["add", "."])
        yield* git(test.directory, ["commit", "--no-gpg-sign", "-m", "add file"])
        yield* write(path.join(test.directory, "file.txt"), "changed\n")

        const vcs = yield* init()
        const summary = yield* vcs.diffSummary("branch")

        expect(summary.base.state).toBe("ok")
        expect(summary.files).toEqual([])
      }),
    { git: true },
    20_000,
  )

  it.instance(
    "branch range and detail compare committed state without later worktree edits",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        yield* git(test.directory, ["branch", "-M", "develop"])
        yield* write(path.join(test.directory, "file.txt"), "original\n")
        yield* git(test.directory, ["add", "."])
        yield* git(test.directory, ["commit", "--no-gpg-sign", "-m", "base"])
        yield* git(test.directory, ["checkout", "-b", "feature"])
        yield* write(path.join(test.directory, "file.txt"), "committed\n")
        yield* git(test.directory, ["add", "."])
        yield* git(test.directory, ["commit", "--no-gpg-sign", "-m", "feature"])
        yield* write(path.join(test.directory, "file.txt"), "worktree\n")
        yield* write(path.join(test.directory, "untracked.txt"), "untracked\n")

        const vcs = yield* init()
        const summary = yield* vcs.diffSummary("branch")
        const detail = yield* vcs.diffFile("branch", "file.txt")

        expect(summary.base.state).toBe("ok")
        expect(summary.files.map((item) => item.file)).toEqual(["file.txt"])
        expect(detail).toHaveLength(1)
        expect(detail[0]?.patch).toContain("-original")
        expect(detail[0]?.patch).toContain("+committed")
        expect(detail[0]?.patch).not.toContain("+worktree")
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
    "branch range reports unknownBase then recovers after a ref event creates a candidate",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        yield* git(test.directory, ["branch", "-M", "feature/only"])

        const vcs = yield* init()
        const summary = yield* vcs.diffSummary("branch")

        expect(summary.base.state).toBe("unknownBase")
        expect(summary.files).toEqual([])

        yield* git(test.directory, ["branch", "develop"])
        const events = yield* EventV2Bridge.Service
        yield* events.publish(Watcher.Event.Updated, {
          file: path.join(test.directory, ".git", "refs", "heads", "develop"),
          event: "add",
        })
        yield* Effect.sleep("100 millis")

        const recovered = yield* vcs.diffSummary("branch")
        expect(recovered.base.state).toBe("ok")
        expect(recovered.base.name).toBe("develop")
        expect(recovered.base.mergeBase).toBeDefined()
      }),
    { git: true },
    20_000,
  )

  it.instance(
    "branch range reports baseMissing after the resolved base disappears",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        yield* git(test.directory, ["branch", "-M", "develop"])

        const vcs = yield* init()
        expect((yield* vcs.diffSummary("branch")).base.state).toBe("ok")

        yield* git(test.directory, ["branch", "-m", "develop", "feature/only"])
        const summary = yield* vcs.diffSummary("branch")

        expect(summary.base.state).toBe("baseMissing")
        expect(summary.base.name).toBe("develop")
        expect(summary.files).toEqual([])
      }),
    { git: true },
  )

  it.instance(
    "branch range reports noMergeBase for unrelated histories",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        yield* git(test.directory, ["branch", "-M", "develop"])
        yield* git(test.directory, ["checkout", "--orphan", "feature/orphan"])
        yield* git(test.directory, ["commit", "--allow-empty", "--no-gpg-sign", "-m", "orphan root"])

        const vcs = yield* init()
        const summary = yield* vcs.diffSummary("branch")

        expect(summary.base.state).toBe("noMergeBase")
        expect(summary.base.name).toBe("develop")
        expect(summary.files).toEqual([])
      }),
    { git: true },
    20_000,
  )

  it.instance(
    "zero-commit repository lists staged files and reports noHead for history ranges",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        yield* git(test.directory, ["checkout", "--orphan", "feature/first"])
        yield* write(path.join(test.directory, "first.txt"), "hello\n")
        yield* git(test.directory, ["add", "."])

        const vcs = yield* init()
        const staged = yield* vcs.diffSummary("staged")
        const uncommitted = yield* vcs.diffSummary("git")
        const uncommittedDeferred = yield* vcs.diffSummary("git", undefined, "deferred")
        const uncommittedCounts = yield* vcs.diffSummary("git", undefined, "only")
        const committed = yield* vcs.diffSummary("committed")
        const committedDeferred = yield* vcs.diffSummary("committed", undefined, "deferred")
        const committedCounts = yield* vcs.diffSummary("committed", undefined, "only")
        const branch = yield* vcs.diffSummary("branch")
        const branchCounts = yield* vcs.diffSummary("branch", undefined, "only")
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
        expect(committed.base.state).toBe("noHead")
        expect(committed.files).toEqual([])
        expect(committedDeferred.base.state).toBe("noHead")
        expect(committedDeferred.files).toEqual([])
        expect(committedDeferred.counts).toBe("deferred")
        expect(committedCounts.base.state).toBe("noHead")
        expect(committedCounts.files).toEqual([])
        expect(committedCounts.counts).toBe("complete")
        expect(branch.base.state).toBe("noHead")
        expect(branch.files).toEqual([])
        expect(branchCounts.base.state).toBe("noHead")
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

        const [diff, summary, detail, untracked, escaped] = yield* Effect.gen(function* () {
          const vcs = yield* init()
          return yield* Effect.all(
            [
              vcs.diff("unstaged"),
              vcs.diffSummary("git"),
              vcs.diffFile("git", "sub/f.txt"),
              vcs.diffFile("git", "sub/new.txt"),
              vcs.diffFile("git", "../x"),
            ],
            { concurrency: 1 },
          )
        }).pipe(provideInstance(dir))

        expect(diff.find((item) => item.file === "sub/f.txt")?.patch).toContain("+new")
        expect(summary.files).toEqual(
          expect.arrayContaining([expect.objectContaining({ file: "sub/f.txt", status: "modified" })]),
        )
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
    "branch base priority is remote HEAD over init.defaultBranch and local candidates",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        yield* git(test.directory, ["branch", "-M", "develop"])
        for (const branch of ["main", "release", "trunk"]) {
          yield* git(test.directory, ["branch", branch])
        }
        yield* git(test.directory, ["config", "init.defaultBranch", "develop"])
        yield* git(test.directory, ["remote", "add", "origin", "."])
        yield* git(test.directory, ["update-ref", "refs/remotes/origin/trunk", "HEAD"])
        yield* git(test.directory, ["update-ref", "refs/remotes/origin/develop", "HEAD"])
        yield* git(test.directory, ["symbolic-ref", "refs/remotes/origin/HEAD", "refs/remotes/origin/trunk"])
        yield* git(test.directory, ["checkout", "-b", "feature/priority"])
        yield* write(path.join(test.directory, "priority.txt"), "priority\n")
        yield* git(test.directory, ["add", "."])
        yield* git(test.directory, ["commit", "--no-gpg-sign", "-m", "priority"])

        const vcs = yield* init()
        const selected = yield* vcs.diffSummary("branch")
        expect(selected.base).toMatchObject({ state: "ok", name: "trunk", ref: "refs/remotes/origin/trunk" })
        expect(selected.files).toEqual(
          expect.arrayContaining([expect.objectContaining({ file: "priority.txt", status: "added" })]),
        )

        yield* git(test.directory, ["symbolic-ref", "--delete", "refs/remotes/origin/HEAD"])
        const events = yield* EventV2Bridge.Service
        yield* events.publish(Watcher.Event.Updated, {
          file: path.join(test.directory, ".git", "packed-refs"),
          event: "change",
        })
        yield* Effect.sleep("100 millis")

        const fallback = yield* vcs.diffSummary("branch")
        expect(fallback.base.name).toBe("develop")
        expect(fallback.base.ref).toBe("refs/remotes/origin/develop")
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
        yield* write(path.join(test.directory, "file.txt"), "three\n")
        yield* write(path.join(test.directory, "staged.txt"), "staged\n")
        yield* git(test.directory, ["add", "staged.txt"])
        yield* write(path.join(test.directory, "untracked.txt"), "untracked\n")

        const vcs = yield* init()
        const [staged, committed, unstaged, uncommitted] = yield* Effect.all(
          [
            vcs.diffSummary("staged"),
            vcs.diffSummary("committed"),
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

        const metadata = yield* vcs.diffSummary("unstaged", undefined, "deferred")
        expect(metadata.counts).toBe("deferred")
        expect(metadata.files).toEqual(
          expect.arrayContaining([
            expect.objectContaining({ file: "file.txt", additions: -1, deletions: -1 }),
            expect.objectContaining({ file: "untracked.txt", additions: -1, deletions: -1 }),
          ]),
        )

        const counts = yield* vcs.diffSummary("unstaged", undefined, "only")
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
          [vcs.diffSummary("git", undefined, "deferred"), vcs.diffSummary("unstaged", undefined, "deferred")],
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
    "large untracked worktrees stay in metadata and count reads without per-file count entries",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        yield* write(path.join(test.directory, "tracked.txt"), "base\n")
        yield* git(test.directory, ["add", "."])
        yield* git(test.directory, ["commit", "--no-gpg-sign", "-m", "base"])
        yield* Effect.forEach(
          Array.from({ length: 250 }, (_, index) => index),
          (index) => write(path.join(test.directory, "many", `file-${index}.txt`), `${index}\n`),
        )

        const vcs = yield* init()
        const metadata = yield* vcs.diffSummary("unstaged", undefined, "deferred")
        expect(metadata.files).toHaveLength(250)
        expect(metadata.files.every((item) => item.additions === -1 && item.deletions === -1)).toBe(true)

        const counts = yield* vcs.diffSummary("unstaged", undefined, "only")
        expect(counts.files.some((item) => item.file.startsWith("many/"))).toBe(false)
        const detail = yield* vcs.diffFile("unstaged", "many/file-17.txt")
        expect(detail[0]?.additions).toBe(1)
      }),
    { git: true },
    30_000,
  )

  it.instance(
    "branch range uses the selected base and lists available local and remote refs",
    () =>
      Effect.gen(function* () {
        const test = yield* TestInstance
        yield* git(test.directory, ["branch", "-M", "develop"])
        yield* write(path.join(test.directory, "base.txt"), "base\n")
        yield* git(test.directory, ["add", "."])
        yield* git(test.directory, ["commit", "--no-gpg-sign", "-m", "base"])
        yield* git(test.directory, ["checkout", "-b", "release"])
        yield* write(path.join(test.directory, "release.txt"), "release\n")
        yield* git(test.directory, ["add", "."])
        yield* git(test.directory, ["commit", "--no-gpg-sign", "-m", "release"])
        yield* git(test.directory, ["checkout", "-b", "feature", "develop"])
        yield* write(path.join(test.directory, "feature.txt"), "feature\n")
        yield* git(test.directory, ["add", "."])
        yield* git(test.directory, ["commit", "--no-gpg-sign", "-m", "feature"])
        yield* git(test.directory, ["update-ref", "refs/remotes/origin/develop", "develop"])

        const vcs = yield* init()
        const release = yield* vcs.diffSummary("branch", "refs/heads/release")
        expect(release.base).toMatchObject({ state: "ok", name: "release", ref: "refs/heads/release" })
        expect(release.files.map((item) => item.file)).not.toContain("release.txt")

        const develop = yield* vcs.diffFile("branch", "feature.txt", "refs/remotes/origin/develop")
        expect(develop).toHaveLength(1)
        expect(develop[0]?.patch).toContain("+feature")

        const missing = yield* vcs.diffSummary("branch", "refs/heads/missing")
        expect(missing).toMatchObject({ base: { state: "baseMissing", ref: "refs/heads/missing" }, files: [] })

        const options = yield* vcs.baseOptions()
        expect(options.find((item) => item.ref === "refs/remotes/origin/develop")).toEqual({
          name: "origin/develop",
          ref: "refs/remotes/origin/develop",
          kind: "remote",
          isDefault: false,
        })
        expect(options.find((item) => item.ref === "refs/heads/release")).toEqual({
          name: "release",
          ref: "refs/heads/release",
          kind: "local",
          isDefault: false,
        })
        expect(options.find((item) => item.ref === "refs/heads/feature")).toBeUndefined()
        expect(options.find((item) => item.ref === "refs/heads/develop")?.isDefault).toBe(true)
      }),
    { git: true },
    60_000,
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

  fakeGitIt.live("split summary reads never mix metadata, counts, or untracked per-file stats", () =>
    Effect.gen(function* () {
      const directory = yield* tmpdirScoped({ git: true })
      const calls: GitCall[] = []
      yield* withRecordingGit(
        directory,
        calls,
        Effect.gen(function* () {
          const vcs = yield* Vcs.Service
          const metadata = yield* vcs.diffSummary("git", undefined, "deferred")
          expect(metadata.counts).toBe("deferred")
          expect(metadata.files[0]?.additions).toBe(-1)
          expect(calls.some((call) => call.name === "stats" || call.name === "statUntracked")).toBe(false)
          expect(calls.some((call) => call.name === "patch" || call.name === "patchAll")).toBe(false)

          calls.length = 0
          const counts = yield* vcs.diffSummary("git", undefined, "only")
          expect(counts.counts).toBe("complete")
          expect(calls).toEqual([{ name: "stats", path: undefined }])
          expect(calls.some((call) => call.name === "diff" || call.name === "patch")).toBe(false)

          calls.length = 0
          const unstaged = yield* vcs.diffSummary("unstaged", undefined, "deferred")
          expect(unstaged.counts).toBe("deferred")
          expect(calls.map((call) => call.name).sort()).toEqual(["diff", "status"])
          expect(calls.some((call) => call.name === "statUntracked" || call.name === "patchAll")).toBe(false)

          calls.length = 0
          const unstagedCounts = yield* vcs.diffSummary("unstaged", undefined, "only")
          expect(unstagedCounts.counts).toBe("complete")
          expect(calls).toEqual([{ name: "stats", path: undefined }])
        }),
      )
    }),
  )
})
