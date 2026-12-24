import { LayerNode } from "@opencode-ai/core/effect/layer-node"
import { Effect, Layer, Context, Schema, Stream, Scope } from "effect"
import { formatPatch, structuredPatch } from "diff"
import { InstanceState } from "@/effect/instance-state"
import { Watcher } from "@opencode-ai/core/filesystem/watcher"
import { Git } from "@/git"
import { EventV2Bridge } from "@/event-v2-bridge"
import { EventV2 } from "@opencode-ai/core/event"

const PATCH_CONTEXT_LINES = 2_147_483_647
const MAX_PATCH_BYTES = 10_000_000
const MAX_TOTAL_PATCH_BYTES = 10_000_000
export const remainingPatchBudget = (total: number) =>
  Math.max(0, Math.min(MAX_PATCH_BYTES, MAX_TOTAL_PATCH_BYTES - total))
// The empty tree lets the first commit use the same "two commits" diff path as
// every later commit. Git's well-known SHA-1 object id is stable and accepted by
// `git diff` even when it is not present in the object database.
const EMPTY_TREE = "4b825dc642cb6eb9a060e54bf8d69288fbee4904"
type DiffOptions = {
  readonly context?: number
  readonly base?: string
  /** List files and counts only; no patch is generated. */
  readonly summary?: boolean
  /** List files without reading line counts, which the caller can request separately. */
  readonly metadata?: boolean
}

const emptyPatch = (file: string) => formatPatch(structuredPatch(file, file, "", "", "", "", { context: 0 }))

const nums = (list: Git.Stat[]) =>
  new Map(
    list.map(
      (item) =>
        [item.file, { additions: item.additions, deletions: item.deletions, binary: item.binary } as const] as const,
    ),
  )

const merge = (...lists: Git.Item[][]) => {
  const out = new Map<string, Git.Item>()
  lists.flat().forEach((item) => {
    if (!out.has(item.file)) out.set(item.file, item)
  })
  return [...out.values()]
}

const emptyBatch = () => ({ patches: new Map<string, string>(), capped: false })

/** Git prints repo-root-relative paths; `--no-index` needs cwd-relative ones. */
const cwdRelative = (prefix: string, file: string) =>
  prefix && file.startsWith(prefix) ? file.slice(prefix.length) : file

const parseQuotedPath = (value: string) => {
  let out = ""
  for (let idx = 1; idx < value.length; idx++) {
    const char = value[idx]
    if (char === '"') return { value: out, end: idx + 1 }
    if (char !== "\\") {
      out += char
      continue
    }

    const next = value[++idx]
    if (next === "t") out += "\t"
    else if (next === "n") out += "\n"
    else if (next === "r") out += "\r"
    else if (next === '"' || next === "\\") out += next
    else out += next ?? ""
  }
}

const parsePathToken = (value: string) => {
  if (!value.startsWith('"')) return value.split("\t")[0]
  return parseQuotedPath(value)?.value ?? value
}

const fileFromDiffPath = (value: string | undefined) => {
  if (!value || value === "/dev/null") return
  const file = parsePathToken(value)
  if (file.startsWith("a/") || file.startsWith("b/")) return file.slice(2)
  return file
}

const fileFromGitHeader = (header: string) => {
  if (header.startsWith('"')) {
    const first = parseQuotedPath(header)
    const second = first ? header.slice(first.end).trimStart() : undefined
    if (!second) return
    if (!second.startsWith('"')) return fileFromDiffPath(second)
    return fileFromDiffPath(parseQuotedPath(second)?.value)
  }

  const separator = header.indexOf(" b/")
  if (separator === -1) return
  return fileFromDiffPath(header.slice(separator + 1))
}

const fileFromPatchChunk = (chunk: string) => {
  const next = /^\+\+\+ (.+)$/m.exec(chunk)?.[1]
  const before = /^--- (.+)$/m.exec(chunk)?.[1]
  const file = fileFromDiffPath(next) ?? fileFromDiffPath(before)
  if (file) return file

  const header = /^diff --git (.+)$/m.exec(chunk)?.[1]
  return fileFromGitHeader(header ?? "")
}

const splitGitPatch = (patch: Git.Patch) => {
  const starts = [...patch.text.matchAll(/(?:^|\n)diff --git /g)].map((match) =>
    match[0].startsWith("\n") ? match.index + 1 : match.index,
  )
  const chunks = starts.map((start, index) => patch.text.slice(start, starts[index + 1] ?? patch.text.length))
  if (!patch.truncated) return chunks
  return chunks.slice(0, -1)
}

const batchPatches = Effect.fnUntraced(function* (
  git: Git.Interface,
  cwd: string,
  ref: string,
  list: Git.Item[],
  options?: DiffOptions,
) {
  if (list.length === 0) return { patches: new Map<string, string>(), capped: false }

  const result = yield* git.patchAll(cwd, ref, {
    context: options?.context ?? PATCH_CONTEXT_LINES,
    maxOutputBytes: MAX_TOTAL_PATCH_BYTES,
  })

  return {
    patches: splitGitPatch(result).reduce((acc, patch, index) => {
      const file = fileFromPatchChunk(patch) ?? list[index]?.file
      if (!file) return acc
      acc.set(file, (acc.get(file) ?? "") + patch)
      return acc
    }, new Map<string, string>()),
    capped: result.truncated,
  }
})

const nativePatch = Effect.fnUntraced(function* (
  git: Git.Interface,
  cwd: string,
  ref: string | undefined,
  item: Git.Item,
  prefix: string,
  options?: DiffOptions,
) {
  const result =
    item.code === "??" || !ref
      ? yield* git.patchUntracked(cwd, cwdRelative(prefix, item.file), {
          context: options?.context ?? PATCH_CONTEXT_LINES,
          maxOutputBytes: MAX_PATCH_BYTES,
        })
      : yield* git.patch(cwd, ref, item.file, {
          context: options?.context ?? PATCH_CONTEXT_LINES,
          maxOutputBytes: MAX_PATCH_BYTES,
          literal: true,
        })
  if (!result.truncated && result.text) return result.text

  return emptyPatch(item.file)
})

const totalPatch = (file: string, patch: string, total: number) => {
  if (total + Buffer.byteLength(patch) <= MAX_TOTAL_PATCH_BYTES) return { patch, capped: false }
  return { patch: emptyPatch(file), capped: true }
}

const patchForItem = Effect.fnUntraced(function* (
  git: Git.Interface,
  cwd: string,
  ref: string | undefined,
  item: Git.Item,
  prefix: string,
  batch: { patches: Map<string, string>; capped: boolean },
  capped: boolean,
  options?: DiffOptions,
) {
  if (capped) return emptyPatch(item.file)

  const batched = batch.patches.get(item.file)
  if (batched !== undefined) return batched
  if (item.code !== "??" && batch.capped) return emptyPatch(item.file)
  return yield* nativePatch(git, cwd, ref, item, prefix, options)
})

const filePrefix = Effect.fnUntraced(function* (
  git: Git.Interface,
  cwd: string,
  ref: string | undefined,
  list: Git.Item[],
  metadata: boolean,
) {
  if (metadata) return ""
  if (!list.some((item) => item.code === "??" || (!ref && item.status === "added"))) return ""
  return yield* git.prefix(cwd)
})

const fileStat = Effect.fnUntraced(function* (
  git: Git.Interface,
  cwd: string,
  prefix: string,
  item: Git.Item,
  map: Map<string, { additions: number; deletions: number; binary?: boolean }>,
  metadata: boolean,
) {
  if (metadata) return undefined
  const stat = map.get(item.file)
  if (stat) return stat
  if (item.status !== "added") return undefined
  return yield* git.statUntracked(cwd, cwdRelative(prefix, item.file))
})

const summaryFile = (
  item: Git.Item,
  stat: { additions: number; deletions: number; binary?: boolean } | undefined,
  metadata: boolean,
) => ({
  file: item.file,
  additions: stat?.additions ?? (metadata ? -1 : 0),
  deletions: stat?.deletions ?? (metadata ? -1 : 0),
  status: item.status,
  ...(stat?.binary === true ? { binary: true } : {}),
})

const files = Effect.fnUntraced(function* (
  git: Git.Interface,
  cwd: string,
  ref: string | undefined,
  list: Git.Item[],
  map: Map<string, { additions: number; deletions: number; binary?: boolean }>,
  batch: { patches: Map<string, string>; capped: boolean },
  options?: DiffOptions,
) {
  const next: FileDiff[] = []
  let total = 0
  let capped = false
  // With no HEAD every added file is rendered from its full contents. Those
  // paths need to be cwd-relative before `--no-index` reaches the filesystem.
  const metadata = options?.metadata === true
  const prefix = yield* filePrefix(git, cwd, ref, list, metadata)

  for (const item of list.toSorted((a, b) => a.file.localeCompare(b.file))) {
    const stat = yield* fileStat(git, cwd, prefix, item, map, metadata)
    const binary = stat?.binary === true
    if (options?.summary || options?.metadata) {
      next.push(summaryFile(item, stat, metadata))
      continue
    }
    if (binary) {
      next.push({
        file: item.file,
        additions: 0,
        deletions: 0,
        status: item.status,
        binary: true,
      })
      continue
    }
    const patch = yield* patchForItem(git, cwd, ref, item, prefix, batch, capped, options)
    const result: { patch: string; capped: boolean } = capped
      ? { patch, capped: true }
      : totalPatch(item.file, patch, total)
    capped = capped || result.capped
    if (!capped) {
      total += Buffer.byteLength(result.patch)
      capped = total >= MAX_TOTAL_PATCH_BYTES
    }
    next.push({
      file: item.file,
      ...(result.capped ? { truncated: true } : { patch: result.patch }),
      additions: stat?.additions ?? 0,
      deletions: stat?.deletions ?? 0,
      status: item.status,
    })
  }

  return next
})

const rangeStat = (stat: { additions: number; deletions: number; binary?: boolean } | undefined) => ({
  additions: stat?.additions ?? 0,
  deletions: stat?.deletions ?? 0,
  binary: stat?.binary === true,
})

const rangeFile = Effect.fnUntraced(function* (
  git: Git.Interface,
  cwd: string,
  ref: string | undefined,
  query: Git.DiffQuery,
  item: Git.Item,
  stat: { additions: number; deletions: number; binary?: boolean } | undefined,
  prefix: string,
  context: number,
  summary: boolean,
  metadata: boolean,
  total: number,
) {
  const counts = metadata ? { additions: -1, deletions: -1, binary: false } : rangeStat(stat)
  if (summary || metadata || counts.binary) {
    return {
      diff: {
        file: item.file,
        additions: counts.additions,
        deletions: counts.deletions,
        status: item.status,
        ...(counts.binary ? { binary: true } : {}),
      } satisfies FileDiff,
      bytes: 0,
    }
  }
  const remaining = remainingPatchBudget(total)
  if (remaining <= 0) {
    return {
      diff: {
        file: item.file,
        truncated: true,
        additions: counts.additions,
        deletions: counts.deletions,
        status: item.status,
      } satisfies FileDiff,
      bytes: 0,
    }
  }
  const result =
    item.code === "??"
      ? yield* git.patchUntracked(cwd, cwdRelative(prefix, item.file), { context, maxOutputBytes: remaining })
      : yield* git.patch(cwd, ref, item.file, { context, maxOutputBytes: remaining, ...query, literal: true })
  const patch = !result.truncated && result.text ? result.text : emptyPatch(item.file)
  return {
    diff: {
      file: item.file,
      ...(result.truncated ? { truncated: true } : { patch }),
      additions: counts.additions,
      deletions: counts.deletions,
      status: item.status,
    } satisfies FileDiff,
    bytes: Buffer.byteLength(patch),
  }
})

const diffAgainstRef = Effect.fnUntraced(function* (
  git: Git.Interface,
  cwd: string,
  ref: string,
  options?: DiffOptions,
) {
  const [list, stats, extra] = yield* Effect.all(
    [git.diff(cwd, ref), options?.metadata ? Effect.succeed([]) : git.stats(cwd, ref), git.status(cwd)],
    { concurrency: 3 },
  )
  return yield* files(
    git,
    cwd,
    ref,
    merge(
      list,
      extra.filter((item) => item.code === "??"),
    ),
    nums(stats),
    // Summary and metadata never read a patch, so do not spawn the repo-wide batched diff.
    options?.summary || options?.metadata ? emptyBatch() : yield* batchPatches(git, cwd, ref, list, options),
    options,
  )
})

const track = Effect.fnUntraced(function* (
  git: Git.Interface,
  cwd: string,
  ref: string | undefined,
  options?: DiffOptions,
) {
  if (!ref) return yield* files(git, cwd, ref, yield* git.status(cwd), new Map(), emptyBatch(), options)
  return yield* diffAgainstRef(git, cwd, ref, options)
})

/**
 * Ranges that read git trees instead of the snapshot:
 * - `unstaged`: worktree vs index (`git diff`), untracked files included;
 * - `staged`: index vs HEAD (`git diff --cached`);
 * - `committed`: the newest commit only (`git diff HEAD~1 HEAD`), so "已提交"
 *   has a fixed, checkable meaning rather than an unbounded history range.
 * - `branch`: committed changes from the resolved merge-base to HEAD, without
 *   the index or worktree.
 *
 * Kept separate from [track]/[diffAgainstRef] so the worktree-inclusive ranges
 * keep their existing output. Patches are per file with full context (the
 * changes view rebuilds both sides from them) and bounded by the same byte caps
 * as the snapshot.
 */
const rangeTarget = Effect.fnUntraced(function* (
  git: Git.Interface,
  cwd: string,
  mode: "unstaged" | "staged" | "committed" | "branch",
  branchBase?: string,
) {
  if (mode === "branch") {
    if (!branchBase) return
    return { ref: branchBase, query: { to: "HEAD" } satisfies Git.DiffQuery }
  }
  if (mode === "committed") {
    if (!(yield* git.hasHead(cwd))) return
    const parent = yield* git.run(["rev-parse", "--verify", "--quiet", "HEAD~1"], { cwd })
    return { ref: parent.exitCode === 0 ? "HEAD~1" : EMPTY_TREE, query: { to: "HEAD" } satisfies Git.DiffQuery }
  }
  if (mode === "staged") {
    return {
      ref: (yield* git.hasHead(cwd)) ? "HEAD" : undefined,
      query: { cached: true } satisfies Git.DiffQuery,
    }
  }
  return { ref: undefined, query: {} satisfies Git.DiffQuery }
})

const rangeDiff = Effect.fnUntraced(function* (
  git: Git.Interface,
  cwd: string,
  mode: "unstaged" | "staged" | "committed" | "branch",
  options?: DiffOptions,
  branchBase?: string,
) {
  const target = yield* rangeTarget(git, cwd, mode, branchBase)
  if (!target) return []
  const { ref, query } = target

  // Only the unstaged side has untracked files to merge in, so the status read is
  // skipped for the other modes (it is the most expensive of the calls).
  const status = mode === "unstaged" ? yield* git.status(cwd) : []
  const [list, stats] = yield* Effect.all(
    [git.diff(cwd, ref, query), options?.metadata ? Effect.succeed([]) : git.stats(cwd, ref, query)],
    { concurrency: 2 },
  )

  const map = nums(stats)
  const context = options?.context ?? PATCH_CONTEXT_LINES
  const summary = options?.summary === true
  const metadata = options?.metadata === true
  const rows = merge(
    list,
    status.filter((item) => item.code === "??"),
  )
  const prefix = !metadata && rows.some((item) => item.code === "??") ? yield* git.prefix(cwd) : ""
  const out: FileDiff[] = []
  let total = 0
  for (const item of rows.toSorted((a, b) => a.file.localeCompare(b.file))) {
    const stat = metadata
      ? undefined
      : (map.get(item.file) ??
        (item.status === "added" ? yield* git.statUntracked(cwd, cwdRelative(prefix, item.file)) : undefined))
    const result = yield* rangeFile(git, cwd, ref, query, item, stat, prefix, context, summary, metadata, total)
    total += result.bytes
    out.push(result.diff)
  }
  return out
})

const summaryCounts = Effect.fnUntraced(function* (git: Git.Interface, cwd: string, mode: Mode, branchBase?: string) {
  if (mode === "git") {
    if (!(yield* git.hasHead(cwd))) return []
    return yield* git.stats(cwd, "HEAD")
  }
  if (mode === "branch") {
    if (!branchBase) return []
    return yield* git.stats(cwd, branchBase, { to: "HEAD" })
  }
  const target = yield* rangeTarget(git, cwd, mode)
  if (!target) return []
  return yield* git.stats(cwd, target.ref, target.query)
})

const countFiles = (list: Git.Stat[]): FileDiff[] =>
  list.map(
    (item) =>
      ({
        file: item.file,
        additions: item.additions,
        deletions: item.deletions,
        ...(item.binary ? { binary: true } : {}),
      }) satisfies FileDiff,
  )

const BASE_CANDIDATES = ["develop", "main"]

export const isSafeBaseRef = (ref: string) =>
  (ref.startsWith("refs/heads/") || ref.startsWith("refs/remotes/")) &&
  ref.length > (ref.startsWith("refs/heads/") ? 11 : 13) &&
  !ref.includes("..") &&
  !ref.includes("@{") &&
  !/[\\~^:?*\[\]\u0000-\u001f\u007f]/.test(ref)

const baseName = (ref: string) =>
  ref.startsWith("refs/remotes/") ? ref.slice("refs/remotes/".length) : ref.slice("refs/heads/".length)

/**
 * Branch-range base, resolved independently from [Git.defaultBranch] so
 * worktree reset keeps its existing, narrower default-branch semantics.
 *
 * A remote-tracking ref is preferred whenever it exists: it is the only base
 * that keeps local commits ahead of the default branch visible in the diff.
 */
const resolveBase = Effect.fnUntraced(function* (git: Git.Interface, cwd: string) {
  const remotes = (yield* git.run(["remote"], { cwd }))
    .text()
    .split(/\r?\n/)
    .map((item) => item.trim())
    .filter(Boolean)
  const primary = remotes.includes("origin")
    ? "origin"
    : remotes.length === 1
      ? remotes[0]
      : remotes.includes("upstream")
        ? "upstream"
        : remotes[0]
  // One ref listing answers both "does this ref exist" and "where does the
  // remote HEAD point", instead of one process per candidate.
  const listed = (yield* git.run(["for-each-ref", "--format=%(refname)%09%(symref)", "refs/remotes", "refs/heads"], {
    cwd,
  }))
    .text()
    .split(/\r?\n/)
    .map((line) => line.split("\t"))
    .filter((parts) => !!parts[0])
  const present = new Set(listed.map((parts) => parts[0]))
  const exists = (ref: string) => present.has(ref)

  if (primary) {
    const ref = listed.find((parts) => parts[0] === `refs/remotes/${primary}/HEAD`)?.[1] ?? ""
    if (ref && exists(ref)) {
      const prefix = `refs/remotes/${primary}/`
      const name = ref.startsWith(prefix) ? ref.slice(prefix.length) : ref
      if (name) return { name, ref } satisfies Git.Base
    }
  }

  const configured = (yield* git.run(["config", "init.defaultBranch"], { cwd })).text().trim()
  // `git var` reports the configured default or Git's own default branch, so
  // legacy default names stay supported without hardcoding them here.
  const implicit = configured ? configured : (yield* git.run(["var", "GIT_DEFAULT_BRANCH"], { cwd })).text().trim()
  const candidates = [...new Set([configured, ...BASE_CANDIDATES, implicit].filter(Boolean))]
  for (const name of candidates) {
    if (primary) {
      const remote = `refs/remotes/${primary}/${name}`
      if (exists(remote)) return { name, ref: remote } satisfies Git.Base
    }
    const local = `refs/heads/${name}`
    if (exists(local)) return { name, ref: local } satisfies Git.Base
  }
})

/**
 * Ref updates can change both the current branch and the resolved base.
 *
 * The path must live inside a `.git` metadata directory: a normal source file
 * under `src/refs/` or named `HEAD` is not repository metadata. Nested
 * worktree/submodule git dirs (`.git/worktrees/<name>/…`,
 * `.git/modules/<name>/…`) are unwrapped before checking the metadata file.
 */
const isVcsMetadata = (file: string) => {
  const path = file.replace(/\\/g, "/")
  const lower = path.toLowerCase()
  if (lower.startsWith(".git/")) return isGitMetadataRelative(path.slice(".git/".length))
  const marker = lower.indexOf("/.git/")
  if (marker < 0) return false
  return isGitMetadataRelative(path.slice(marker + "/.git/".length))
}

const isGitMetadataRelative = (relative: string) => {
  let path = relative
  let nested = /^(?:worktrees|modules)\/[^/]+\/(.+)$/.exec(path)
  while (nested) {
    path = nested[1]
    nested = /^(?:worktrees|modules)\/[^/]+\/(.+)$/.exec(path)
  }
  return path === "HEAD" || path === "packed-refs" || path.startsWith("refs/")
}

/** Index updates only move the worktree/index-derived ranges, never refs. */
const isIndexMetadata = (file: string) => {
  const path = file.replace(/\\/g, "/")
  return /(?:^|\/)\.git\/(?:worktrees\/[^/]+\/|modules\/[^/]+\/)?index$/.test(path)
}

const baseInfo = Effect.fnUntraced(function* (git: Git.Interface, cwd: string, state: State) {
  yield* ensureBase(git, cwd, state)
  if (!(yield* git.hasHead(cwd))) return { state: "noHead" } satisfies BaseInfo
  if (state.base && state.baseState === "ok") {
    // The ref watcher is best-effort (it can be disabled, or the git dir can be
    // outside the project). Verifying the cached ref keeps a deleted base from
    // being reported as "no common ancestor".
    const alive = yield* git.run(["rev-parse", "--verify", "--quiet", state.base.ref], { cwd })
    if (alive.exitCode !== 0) {
      state.baseResolved = false
      yield* ensureBase(git, cwd, state)
    }
  }
  if (!state.base) {
    return { state: state.baseState === "baseMissing" ? "baseMissing" : "unknownBase" } satisfies BaseInfo
  }
  if (state.baseState === "baseMissing") {
    return { state: "baseMissing", name: state.base.name, ref: state.base.ref } satisfies BaseInfo
  }
  const mergeBase = yield* git.mergeBase(cwd, state.base.ref)
  if (!mergeBase) {
    return { state: "noMergeBase", name: state.base.name, ref: state.base.ref } satisfies BaseInfo
  }
  return {
    state: "ok",
    name: state.base.name,
    ref: state.base.ref,
    mergeBase,
  } satisfies BaseInfo
})

const requestBaseInfo = Effect.fnUntraced(function* (git: Git.Interface, cwd: string, state: State, ref?: string) {
  if (!ref) return yield* baseInfo(git, cwd, state)
  if (!(yield* git.hasHead(cwd))) return { state: "noHead" } satisfies BaseInfo
  const name = baseName(ref)
  const alive = yield* git.run(["rev-parse", "--verify", "--quiet", `${ref}^{commit}`], { cwd })
  if (alive.exitCode !== 0) return { state: "baseMissing", name, ref } satisfies BaseInfo
  const mergeBase = yield* git.mergeBase(cwd, ref)
  if (!mergeBase) return { state: "noMergeBase", name, ref } satisfies BaseInfo
  return { state: "ok", name, ref, mergeBase } satisfies BaseInfo
})

const baseOptions = Effect.fnUntraced(function* (git: Git.Interface, cwd: string, state: State) {
  const current = yield* git.branch(cwd)
  const listed = yield* git.run(["for-each-ref", "--format=%(refname)", "refs/remotes", "refs/heads"], { cwd })
  const refs = listed
    .text()
    .split(/\r?\n/)
    .map((item) => item.trim())
    .filter((item) => isSafeBaseRef(item) && !item.endsWith("/HEAD") && (!current || item !== `refs/heads/${current}`))
  const resolved = yield* baseInfo(git, cwd, state)
  return refs
    .toSorted((left, right) => left.localeCompare(right))
    .map((ref) => ({
      name: baseName(ref),
      ref,
      kind: ref.startsWith("refs/remotes/") ? ("remote" as const) : ("local" as const),
      isDefault: resolved.state === "ok" && resolved.ref === ref,
    }))
})

/**
 * Branch-base discovery costs a couple of Git processes. Most sessions never
 * open the branch range, so resolve it on first use and again after a ref event.
 */
const ensureBase = Effect.fnUntraced(function* (git: Git.Interface, cwd: string, state: State) {
  if (state.baseResolved) return
  const resolved = yield* resolveBase(git, cwd)
  if (resolved) {
    state.base = resolved
    state.baseState = "ok"
    state.baseResolved = true
  } else if (state.base) {
    state.baseState = "baseMissing"
    state.baseResolved = false
  } else {
    state.baseState = "unknownBase"
    state.baseResolved = false
  }
})

/**
 * `git diff` paths are repository-root relative. Reject anything that could
 * escape the repository before it reaches a Git command.
 */
export const isSafeDiffPath = (file: string) => {
  if (!file || file.includes("\0")) return false
  const normalized = file.replace(/\\/g, "/")
  if (normalized.startsWith("/") || /^[a-zA-Z]:/.test(normalized)) return false
  return !normalized.split("/").some((part) => part === "..")
}

const canonicalPatch = (
  item: Git.Item,
  stat: { additions: number; deletions: number; binary?: boolean } | undefined,
  patch: Git.Patch,
): FileDiff => {
  if (stat?.binary) {
    return { file: item.file, additions: 0, deletions: 0, status: item.status, binary: true } satisfies FileDiff
  }
  const noTextDiff = !patch.truncated && !/^@@/m.test(patch.text)
  return {
    file: item.file,
    ...(patch.truncated ? { truncated: true } : { patch: patch.text }),
    ...(noTextDiff ? { noTextDiff: true } : {}),
    additions: stat?.additions ?? 0,
    deletions: stat?.deletions ?? 0,
    status: item.status,
  } satisfies FileDiff
}

const detailPatch = Effect.fnUntraced(function* (
  git: Git.Interface,
  cwd: string,
  ref: string | undefined,
  query: Git.DiffQuery,
  file: string,
  includeUntracked: boolean,
  statusOnly: boolean,
) {
  // Scope every metadata command to the selected file. A detail request must
  // never pay for a repository-wide name-status/numstat/status scan.
  const scoped = { ...query, path: file } satisfies Git.DiffQuery
  const [list, stats, status] = yield* Effect.all(
    [
      git.diff(cwd, ref, scoped),
      git.stats(cwd, ref, scoped),
      includeUntracked ? git.status(cwd, file) : Effect.succeed([]),
    ],
    { concurrency: 3 },
  )
  const item = statusOnly
    ? status.find((entry) => entry.file === file)
    : (list.find((entry) => entry.file === file) ?? status.find((entry) => entry.file === file && entry.code === "??"))
  if (!item) return []

  // A repository without HEAD has no baseline tree: the `git` range lists every
  // staged file from status, so its detail must render the whole file like
  // nativePatch does for the same range. Other no-HEAD ranges (staged) still
  // diff their own cached tree and must keep the normal patch path.
  const fullFilePatch = item.code === "??" || (statusOnly && !ref)
  const prefix = fullFilePatch ? yield* git.prefix(cwd) : ""
  const relative = prefix && file.startsWith(prefix) ? file.slice(prefix.length) : file
  const patch = fullFilePatch
    ? yield* git.patchUntracked(cwd, relative, {
        context: PATCH_CONTEXT_LINES,
        maxOutputBytes: MAX_PATCH_BYTES,
      })
    : yield* git.patch(cwd, ref, file, {
        context: PATCH_CONTEXT_LINES,
        maxOutputBytes: MAX_PATCH_BYTES,
        ...query,
        literal: true,
      })
  const stat = nums(stats).get(file) ?? (item.status === "added" ? yield* git.statUntracked(cwd, relative) : undefined)
  return [canonicalPatch(item, stat, patch)]
})

export const Mode = Schema.Literals(["git", "branch", "unstaged", "staged", "committed"])
export type Mode = Schema.Schema.Type<typeof Mode>

export const Event = {
  Updated: EventV2.define({
    type: "vcs.updated",
    schema: {},
  }),
  BranchUpdated: EventV2.define({
    type: "vcs.branch.updated",
    schema: {
      branch: Schema.optional(Schema.String),
    },
  }),
  IndexUpdated: EventV2.define({
    type: "vcs.index.updated",
    schema: {},
  }),
}

export const Info = Schema.Struct({
  isGit: Schema.optional(Schema.Boolean),
  detached: Schema.optional(Schema.Boolean),
  branch: Schema.optional(Schema.String),
  default_branch: Schema.optional(Schema.String),
}).annotate({ identifier: "VcsInfo" })
export type Info = Schema.Schema.Type<typeof Info>

export const FileDiff = Schema.Struct({
  file: Schema.String,
  // Mirrors Snapshot.FileDiff (see #26574). The current producer always
  // populates patch, but loosening matches the sibling schema so a
  // future code path that omits it can't crash /instance/vcs/diff.
  patch: Schema.optional(Schema.String),
  additions: Schema.Finite,
  deletions: Schema.Finite,
  status: Schema.optional(Schema.Literals(["added", "deleted", "modified"])),
  /** The patch hit a size cap; [patch] is absent rather than a fake empty diff. */
  truncated: Schema.optional(Schema.Boolean),
  /** The file changed, but its patch has no text hunk (empty file or mode-only change). */
  noTextDiff: Schema.optional(Schema.Boolean),
  /** `git diff --numstat` reported `-`; there are no line counts to show. */
  binary: Schema.optional(Schema.Boolean),
}).annotate({ identifier: "VcsFileDiff" })
export type FileDiff = Schema.Schema.Type<typeof FileDiff>

export const BaseState = Schema.Literals(["ok", "unknownBase", "baseMissing", "noMergeBase", "noHead"])
export type BaseState = Schema.Schema.Type<typeof BaseState>

export const BaseInfo = Schema.Struct({
  state: BaseState,
  name: Schema.optional(Schema.String),
  ref: Schema.optional(Schema.String),
  mergeBase: Schema.optional(Schema.String),
}).annotate({ identifier: "VcsBaseInfo" })
export type BaseInfo = Schema.Schema.Type<typeof BaseInfo>

export const BaseOption = Schema.Struct({
  name: Schema.String,
  ref: Schema.String,
  kind: Schema.Literals(["remote", "local"]),
  isDefault: Schema.Boolean,
}).annotate({ identifier: "VcsBaseOption" })
export type BaseOption = Schema.Schema.Type<typeof BaseOption>

export const DiffSummary = Schema.Struct({
  base: BaseInfo,
  files: Schema.Array(FileDiff),
  /** Present only for the explicitly split summary reads. */
  counts: Schema.optional(Schema.Literals(["deferred", "complete"])),
}).annotate({ identifier: "VcsDiffSummary" })
export type DiffSummary = Schema.Schema.Type<typeof DiffSummary>

export const SummaryCounts = Schema.Literals(["deferred", "only"])
export type SummaryCounts = Schema.Schema.Type<typeof SummaryCounts>

export const FileStatus = Schema.Struct({
  file: Schema.String,
  additions: Schema.Finite,
  deletions: Schema.Finite,
  status: Schema.Literals(["added", "deleted", "modified"]),
}).annotate({ identifier: "VcsFileStatus" })
export type FileStatus = Schema.Schema.Type<typeof FileStatus>

export const ApplyInput = Schema.Struct({
  patch: Schema.String,
})
export type ApplyInput = Schema.Schema.Type<typeof ApplyInput>

export const ApplyResult = Schema.Struct({
  applied: Schema.Boolean,
})
export type ApplyResult = Schema.Schema.Type<typeof ApplyResult>

export class PatchApplyError extends Schema.TaggedErrorClass<PatchApplyError>()("VcsPatchApplyError", {
  message: Schema.String,
  reason: Schema.Literals(["non-git", "not-clean"]),
}) {}

export interface Interface {
  readonly init: () => Effect.Effect<void>
  readonly branch: () => Effect.Effect<string | undefined>
  readonly defaultBranch: () => Effect.Effect<string | undefined>
  readonly status: () => Effect.Effect<FileStatus[]>
  readonly diff: (mode: Mode, options?: DiffOptions) => Effect.Effect<FileDiff[]>
  readonly diffSummary: (mode: Mode, base?: string, counts?: SummaryCounts) => Effect.Effect<DiffSummary>
  readonly diffFile: (mode: Mode, file: string, base?: string) => Effect.Effect<FileDiff[]>
  readonly baseOptions: () => Effect.Effect<BaseOption[]>
  readonly diffRaw: () => Effect.Effect<string>
  readonly apply: (input: ApplyInput) => Effect.Effect<ApplyResult, PatchApplyError>
}

interface State {
  current: string | undefined
  root: Git.Base | undefined
  /** Merge-base target for the branch range; distinct from `root` (worktree reset). */
  base: Git.Base | undefined
  baseState: BaseState
  baseResolved: boolean
}

export class Service extends Context.Service<Service, Interface>()("@opencode/Vcs") {}

export const layer: Layer.Layer<Service, never, Git.Service | EventV2Bridge.Service> = Layer.effect(
  Service,
  Effect.gen(function* () {
    const git = yield* Git.Service
    const events = yield* EventV2Bridge.Service
    const scope = yield* Scope.Scope

    const state = yield* InstanceState.make<State>(
      Effect.fn("Vcs.state")(function* (ctx) {
        if (ctx.project.vcs !== "git") {
          return {
            current: undefined,
            root: undefined,
            base: undefined,
            baseState: "unknownBase",
            baseResolved: true,
          } satisfies State
        }

        const [current, root] = yield* Effect.all([git.branch(ctx.directory), git.defaultBranch(ctx.directory)], {
          concurrency: 2,
        })
        const value: State = {
          current,
          root,
          base: undefined,
          baseState: "unknownBase",
          baseResolved: false,
        }

        const unsubscribe = yield* events.listen((event) => {
          if (event.type !== Watcher.Event.Updated.type || event.location?.directory !== ctx.directory)
            return Effect.void
          const data = event.data as EventV2.Data<typeof Watcher.Event.Updated>
          if (isIndexMetadata(data.file)) return events.publish(Event.IndexUpdated, {}).pipe(Effect.asVoid)
          if (!isVcsMetadata(data.file)) return Effect.void
          return Effect.gen(function* () {
            const next = yield* git.branch(ctx.directory)
            // Re-resolve lazily on the next branch read; a ref event alone should
            // not pay for discovery when no one is looking at that range.
            value.baseResolved = false
            if (next !== value.current) {
              value.current = next
              yield* events.publish(Event.BranchUpdated, { branch: next })
            }
            yield* events.publish(Event.Updated, {})
          })
        })
        yield* Effect.addFinalizer(() => unsubscribe)

        return value
      }),
    )

    return Service.of({
      init: Effect.fn("Vcs.init")(function* () {
        yield* InstanceState.get(state).pipe(Effect.forkIn(scope))
      }),
      branch: Effect.fn("Vcs.branch")(function* () {
        return yield* InstanceState.use(state, (x) => x.current)
      }),
      defaultBranch: Effect.fn("Vcs.defaultBranch")(function* () {
        return yield* InstanceState.use(state, (x) => x.root?.name)
      }),
      status: Effect.fn("Vcs.status")(function* () {
        const ctx = yield* InstanceState.context
        if (ctx.project.vcs !== "git") return []
        const ref = (yield* git.hasHead(ctx.directory)) ? "HEAD" : undefined
        const [list, stats] = yield* Effect.all(
          [git.status(ctx.directory), ref ? git.stats(ctx.directory, ref) : Effect.succeed([])],
          { concurrency: 2 },
        )
        const map = nums(stats)
        return yield* Effect.forEach(
          list.toSorted((a, b) => a.file.localeCompare(b.file)),
          (item) =>
            Effect.gen(function* () {
              const stat =
                map.get(item.file) ??
                (item.status === "added" ? yield* git.statUntracked(ctx.worktree, item.file) : undefined)
              return {
                file: item.file,
                additions: stat?.additions ?? 0,
                deletions: stat?.deletions ?? 0,
                status: item.status,
              } satisfies FileStatus
            }),
        )
      }),
      diff: Effect.fn("Vcs.diff")(function* (mode: Mode, options?: DiffOptions) {
        const value = yield* InstanceState.get(state)
        const ctx = yield* InstanceState.context
        if (ctx.project.vcs !== "git") return []
        if (mode === "git") {
          return yield* track(git, ctx.directory, (yield* git.hasHead(ctx.directory)) ? "HEAD" : undefined, options)
        }
        if (mode !== "branch") {
          return yield* rangeDiff(git, ctx.directory, mode, options)
        }
        const base = yield* requestBaseInfo(git, ctx.directory, value, options?.base)
        if (base.state !== "ok" || !base.mergeBase) return []
        return yield* rangeDiff(git, ctx.directory, "branch", options, base.mergeBase)
      }),
      diffSummary: Effect.fn("Vcs.diffSummary")(function* (
        mode: Mode,
        selectedBase?: string,
        countMode?: SummaryCounts,
      ) {
        const value = yield* InstanceState.get(state)
        const ctx = yield* InstanceState.context
        if (ctx.project.vcs !== "git") {
          return { base: { state: "ok" }, files: [] } satisfies DiffSummary
        }
        const branch: BaseInfo =
          mode === "branch" ? yield* requestBaseInfo(git, ctx.directory, value, selectedBase) : { state: "ok" }
        if (mode === "branch" && (branch.state !== "ok" || !branch.mergeBase)) {
          return {
            base: branch,
            files: [],
            ...(countMode ? { counts: countMode === "only" ? ("complete" as const) : ("deferred" as const) } : {}),
          } satisfies DiffSummary
        }
        if (mode === "committed" && !(yield* git.hasHead(ctx.directory))) {
          return {
            base: { state: "noHead" },
            files: [],
            ...(countMode ? { counts: countMode === "only" ? ("complete" as const) : ("deferred" as const) } : {}),
          } satisfies DiffSummary
        }
        const noHeadGit = mode === "git" ? !(yield* git.hasHead(ctx.directory)) : false
        if (countMode === "only") {
          const files = countFiles(
            noHeadGit
              ? yield* track(git, ctx.directory, undefined, { summary: true })
              : yield* summaryCounts(git, ctx.directory, mode, branch.mergeBase),
          )
          return { base: branch, files, counts: "complete" } satisfies DiffSummary
        }
        const options =
          countMode === "deferred" && !noHeadGit
            ? ({ metadata: true } satisfies DiffOptions)
            : ({ summary: true } satisfies DiffOptions)
        const files =
          mode === "branch"
            ? yield* rangeDiff(git, ctx.directory, "branch", options, branch.mergeBase)
            : mode === "git"
              ? yield* track(git, ctx.directory, noHeadGit ? undefined : "HEAD", options)
              : yield* rangeDiff(git, ctx.directory, mode, options)
        yield* Effect.logDebug("vcs.diff.summary", {
          mode,
          files: files.length,
          patchBytes: 0,
        })
        return {
          base: branch,
          files,
          ...(countMode === "deferred"
            ? { counts: noHeadGit ? ("complete" as const) : ("deferred" as const) }
            : {}),
        } satisfies DiffSummary
      }),
      diffFile: Effect.fn("Vcs.diffFile")(function* (mode: Mode, file: string, selectedBase?: string) {
        const value = yield* InstanceState.get(state)
        const ctx = yield* InstanceState.context
        if (ctx.project.vcs !== "git" || !isSafeDiffPath(file)) return []
        const read = Effect.fnUntraced(function* (
          ref: string | undefined,
          query: Git.DiffQuery,
          untracked: boolean,
          statusOnly = false,
        ) {
          const result = yield* detailPatch(git, ctx.directory, ref, query, file, untracked, statusOnly)
          yield* Effect.logDebug("vcs.diff.file", {
            mode,
            file,
            results: result.length,
            patchBytes: result.reduce((total, item) => total + Buffer.byteLength(item.patch ?? ""), 0),
          })
          return result
        })
        if (mode === "git") {
          const hasHead = yield* git.hasHead(ctx.directory)
          const ref = hasHead ? "HEAD" : undefined
          return yield* read(ref, {}, true, !hasHead)
        }
        if (mode === "branch") {
          const base = yield* requestBaseInfo(git, ctx.directory, value, selectedBase)
          if (base.state !== "ok" || !base.mergeBase) return []
          const target = yield* rangeTarget(git, ctx.directory, "branch", base.mergeBase)
          if (!target) return []
          return yield* read(target.ref, target.query, false)
        }
        const target = yield* rangeTarget(git, ctx.directory, mode)
        if (!target) return []
        return yield* read(target.ref, target.query, mode === "unstaged")
      }),
      baseOptions: Effect.fn("Vcs.baseOptions")(function* () {
        const value = yield* InstanceState.get(state)
        const ctx = yield* InstanceState.context
        if (ctx.project.vcs !== "git") return []
        return yield* baseOptions(git, ctx.directory, value)
      }),
      diffRaw: Effect.fn("Vcs.diffRaw")(function* () {
        const ctx = yield* InstanceState.context
        if (ctx.project.vcs !== "git") return ""
        const [hasHead, status] = yield* Effect.all([git.hasHead(ctx.directory), git.status(ctx.directory)], {
          concurrency: 2,
        })
        const tracked = hasHead ? (yield* git.patchAll(ctx.directory, "HEAD")).text : ""
        const prefix = status.some((item) => item.code === "??") ? yield* git.prefix(ctx.directory) : ""
        const untracked = yield* Effect.forEach(
          status.filter((item) => item.code === "??"),
          (item) =>
            git.patchUntracked(ctx.directory, cwdRelative(prefix, item.file)).pipe(Effect.map((patch) => patch.text)),
        )
        return [tracked, ...untracked].filter(Boolean).join("\n")
      }),
      apply: Effect.fn("Vcs.apply")(function* (input: ApplyInput) {
        const ctx = yield* InstanceState.context
        if (ctx.project.vcs !== "git") {
          return yield* new PatchApplyError({
            message: "Patch can't be applied because the project is not git-based",
            reason: "non-git",
          })
        }
        const applied = yield* git.applyPatch(ctx.directory, input.patch)
        if (applied.exitCode !== 0) {
          return yield* new PatchApplyError({
            message: "Patch can't be applied",
            reason: "not-clean",
          })
        }
        return { applied: true }
      }),
    })
  }),
)

export const defaultLayer = layer.pipe(Layer.provide(Git.defaultLayer), Layer.provide(EventV2Bridge.defaultLayer))

export const node = LayerNode.make(layer, [Git.node, EventV2Bridge.node])

export * as Vcs from "./vcs"
