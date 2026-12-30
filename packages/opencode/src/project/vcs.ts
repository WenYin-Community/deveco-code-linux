import { LayerNode } from "@opencode-ai/core/effect/layer-node"
import { Effect, Layer, Context, Schema, Stream, Scope } from "effect"
import { formatPatch, structuredPatch } from "diff"
import { InstanceState } from "@/effect/instance-state"
import { Watcher } from "@opencode-ai/core/filesystem/watcher"
import { Git } from "@/git"
import { EventV2Bridge } from "@/event-v2-bridge"
import { EventV2 } from "@opencode-ai/core/event"
import fs from "fs/promises"
import path from "path"

const PATCH_CONTEXT_LINES = 2_147_483_647
const MAX_PATCH_BYTES = 10_000_000
const MAX_TOTAL_PATCH_BYTES = 10_000_000
const MAX_BRANCHES = 500
const UNTRACKED_BATCH_STAT_LIMIT = 300
const MAX_UNTRACKED_STAT_BYTES = 512 * 1024
const UNTRACKED_STAT_CHUNK_BYTES = 64 * 1024
const UNTRACKED_BINARY_SNIFF_BYTES = 8 * 1024
const UNTRACKED_STAT_CONCURRENCY = 8
const COMMIT_CURSOR = /^(?<oid>[0-9a-f]{40}|[0-9a-f]{64}):(?<offset>\d+)$/
export const remainingPatchBudget = (total: number) =>
  Math.max(0, Math.min(MAX_PATCH_BYTES, MAX_TOTAL_PATCH_BYTES - total))
// The empty tree lets the first commit use the same "two commits" diff path as
// every later commit. Git's well-known SHA-1 object id is stable and accepted by
// `git diff` even when it is not present in the object database.
const EMPTY_TREE_SHA1 = "4b825dc642cb6eb9a060e54bf8d69288fbee4904"
const EMPTY_TREE_SHA256 = "6ef19b41225c5369f1c104d45d8d85efa9b057b53b14b4b9b939dd74decc5321"
export const isCommitOid = (value: string) => /^(?:[0-9a-f]{40}|[0-9a-f]{64})$/.test(value)
const emptyTree = (oid: string) => (oid.length === 64 ? EMPTY_TREE_SHA256 : EMPTY_TREE_SHA1)
type DiffOptions = {
  readonly context?: number
  readonly commitOid?: string
  readonly sourceOid?: string
  readonly targetOid?: string
  /** List files and counts only; no patch is generated. */
  readonly summary?: boolean
  /** List files with tracked counts deferred; untracked files are still counted in-process. */
  readonly metadata?: boolean
  /** Signals that at least one tracked row still needs the counts-only read. */
  readonly onDeferredTracked?: () => void
}
type RangeSelection = Pick<DiffOptions, "commitOid" | "sourceOid" | "targetOid">
type RangeTarget = { readonly ref: string | undefined; readonly query: Git.DiffQuery }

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

type UntrackedSniff = { readonly binary: boolean; readonly sniffed: number }

const binaryStat = (file: string): Git.Stat => ({ file, additions: 0, deletions: 0, binary: true })

const containsNulByte = (buf: Buffer, length: number) => {
  for (let i = 0; i < length; i++) {
    if (buf[i] === 0) return true
  }
  return false
}

const countNewlines = (buf: Buffer, length: number) => {
  let lines = 0
  for (let i = 0; i < length; i++) {
    if (buf[i] === 0x0a) lines++
  }
  return lines
}

const sniffChunk = (buf: Buffer, bytesRead: number, sniffed: number): UntrackedSniff => {
  if (sniffed >= UNTRACKED_BINARY_SNIFF_BYTES) return { binary: false, sniffed }
  const checkLen = Math.min(bytesRead, UNTRACKED_BINARY_SNIFF_BYTES - sniffed)
  if (containsNulByte(buf, checkLen)) return { binary: true, sniffed }
  return { binary: false, sniffed: sniffed + checkLen }
}

async function statOpenFile(
  handle: fs.FileHandle,
  info: { isFile(): boolean; size: number },
  relative: string,
): Promise<Git.Stat | undefined> {
  if (!info.isFile()) return undefined
  if (info.size === 0) return { file: relative, additions: 0, deletions: 0 }
  const oversized = info.size > MAX_UNTRACKED_STAT_BYTES
  const buf = Buffer.allocUnsafe(Math.min(info.size, UNTRACKED_STAT_CHUNK_BYTES))
  const limit = Math.min(info.size, MAX_UNTRACKED_STAT_BYTES)
  let offset = 0
  let lines = 0
  let lastByte = 0x0a
  let sniffed = 0
  while (offset < limit) {
    const { bytesRead } = await handle.read(buf, 0, Math.min(buf.length, limit - offset), offset)
    if (bytesRead <= 0) break
    const sniff = sniffChunk(buf, bytesRead, sniffed)
    if (sniff.binary) return binaryStat(relative)
    sniffed = sniff.sniffed
    // Oversized text files skip the line scan; single-file detail reads compute counts on demand.
    if (!oversized) {
      lines += countNewlines(buf, bytesRead)
      lastByte = buf[bytesRead - 1]!
    } else if (sniffed >= UNTRACKED_BINARY_SNIFF_BYTES) {
      return undefined
    }
    offset += bytesRead
  }
  if (oversized) return undefined
  if (lastByte !== 0x0a) lines++
  return { file: relative, additions: lines, deletions: 0 }
}

async function readUntrackedStat(cwd: string, relative: string): Promise<Git.Stat | undefined> {
  const handle = await fs.open(path.resolve(cwd, relative), "r")
  try {
    return await statOpenFile(handle, await handle.stat(), relative)
  } finally {
    await handle.close()
  }
}

/**
 * Fast, bounded in-process line & binary counter for untracked files.
 * Avoids spawning one `git diff --no-index --numstat` subprocess per file.
 */
const statUntrackedFile = Effect.fnUntraced(function* (cwd: string, relative: string) {
  return yield* Effect.tryPromise({
    try: () => readUntrackedStat(cwd, relative),
    catch: () => undefined,
  }).pipe(Effect.catch(() => Effect.succeed(undefined)))
})

const needsUntrackedStat = (item: Git.Item, metadata: boolean) =>
  item.code === "??" || (!metadata && item.status === "added")

const statUntrackedBatch = Effect.fnUntraced(function* (cwd: string, prefix: string, items: Git.Item[]) {
  const entries = yield* Effect.forEach(
    items,
    (item) =>
      Effect.map(statUntrackedFile(cwd, cwdRelative(prefix, item.file)), (stat) => [item.file, stat] as const),
    { concurrency: UNTRACKED_STAT_CONCURRENCY },
  )
  return new Map(entries.flatMap(([file, stat]) => (stat ? [[file, stat] as const] : [])))
})

const summaryFile = (
  item: Git.Item,
  stat: { additions: number; deletions: number; binary?: boolean } | undefined,
) => ({
  file: item.file,
  additions: stat?.additions ?? -1,
  deletions: stat?.deletions ?? -1,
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
  const summarized = options?.summary === true || metadata
  const pendingUntracked = list.filter((item) => !map.has(item.file) && needsUntrackedStat(item, metadata))
  const statUntracked =
    pendingUntracked.length > 0 &&
    (!summarized || pendingUntracked.length <= UNTRACKED_BATCH_STAT_LIMIT)
  const needsPrefix =
    list.some((item) => item.code === "??") && (statUntracked || !summarized)
  const prefix = needsPrefix ? yield* git.prefix(cwd) : ""
  const untrackedStats = statUntracked
    ? yield* statUntrackedBatch(cwd, prefix, pendingUntracked)
    : new Map<string, Git.Stat>()
  if (metadata && list.some((item) => item.code !== "??")) options?.onDeferredTracked?.()

  for (const item of list.toSorted((a, b) => a.file.localeCompare(b.file))) {
    const stat = map.get(item.file) ?? untrackedStats.get(item.file)
    const binary = stat?.binary === true
    if (options?.summary || options?.metadata) {
      next.push(summaryFile(item, stat))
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
  const counts =
    (metadata && (item.code !== "??" || stat === undefined)) ||
    (summary && stat === undefined)
      ? { additions: -1, deletions: -1, binary: false }
      : rangeStat(stat)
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
 * - `committed`: one explicit commit against its first parent (or empty tree);
 * - `branch`: one explicit source commit against the merge-base with a target.
 *
 * Kept separate from [track]/[diffAgainstRef] so the worktree-inclusive ranges
 * keep their existing output. Patches are per file with full context (the
 * changes view rebuilds both sides from them) and bounded by the same byte caps
 * as the snapshot.
 */
const rangeTarget = Effect.fnUntraced(function* (git: Git.Interface, cwd: string, mode: "unstaged" | "staged") {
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
  resolved?: RangeTarget,
) {
  const target = resolved ?? (mode === "unstaged" || mode === "staged" ? yield* rangeTarget(git, cwd, mode) : undefined)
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
  const pendingUntracked = rows.filter((item) => !map.has(item.file) && needsUntrackedStat(item, metadata))
  const summarized = summary || metadata
  const statUntracked =
    pendingUntracked.length > 0 &&
    (!summarized || pendingUntracked.length <= UNTRACKED_BATCH_STAT_LIMIT)
  const needsPrefix =
    rows.some((item) => item.code === "??") && (statUntracked || !summarized)
  const prefix = needsPrefix ? yield* git.prefix(cwd) : ""
  const untrackedStats = statUntracked
    ? yield* statUntrackedBatch(cwd, prefix, pendingUntracked)
    : new Map<string, Git.Stat>()
  if (metadata && rows.some((item) => item.code !== "??")) options?.onDeferredTracked?.()
  const out: FileDiff[] = []
  let total = 0
  for (const item of rows.toSorted((a, b) => a.file.localeCompare(b.file))) {
    const stat = map.get(item.file) ?? untrackedStats.get(item.file)
    const result = yield* rangeFile(git, cwd, ref, query, item, stat, prefix, context, summary, metadata, total)
    total += result.bytes
    out.push(result.diff)
  }
  return out
})

const summaryCounts = Effect.fnUntraced(function* (
  git: Git.Interface,
  cwd: string,
  mode: Mode,
  resolved?: RangeTarget,
) {
  if (resolved) return yield* git.stats(cwd, resolved.ref, resolved.query)
  if (mode === "git") {
    if (!(yield* git.hasHead(cwd))) return []
    return yield* git.stats(cwd, "HEAD")
  }
  const target = mode === "unstaged" || mode === "staged" ? yield* rangeTarget(git, cwd, mode) : undefined
  if (!target) return []
  return yield* git.stats(cwd, target.ref, target.query)
})

const countFiles = (list: Git.Stat[]): FileDiff[] =>
  list
    .toSorted((a, b) => a.file.localeCompare(b.file))
    .map(
      (item) =>
        ({
          file: item.file,
          additions: item.additions,
          deletions: item.deletions,
          ...(item.binary ? { binary: true } : {}),
        }) satisfies FileDiff,
    )

const isSafeRef = (ref: string) =>
  (ref.startsWith("refs/heads/") || ref.startsWith("refs/remotes/")) &&
  ref.length > (ref.startsWith("refs/heads/") ? 11 : 13) &&
  !ref.includes("..") &&
  !ref.includes("@{") &&
  !/[\\~^:?*\[\]\u0000-\u001f\u007f]/.test(ref)

const baseName = (ref: string) =>
  ref.startsWith("refs/remotes/") ? ref.slice("refs/remotes/".length) : ref.slice("refs/heads/".length)

type ListedRef = { readonly ref: string; readonly oid: string; readonly symbolic: boolean }

/** One `for-each-ref` scan used by the branch picker. */
const listRefs = Effect.fnUntraced(function* (git: Git.Interface, cwd: string) {
  const listed = yield* git.run(
    ["for-each-ref", "--format=%(refname)%09%(objectname)%09%(symref)", "refs/heads", "refs/remotes"],
    { cwd },
  )
  return listed
    .text()
    .split(/\r?\n/)
    .map((line) => line.split("\t"))
    .filter((parts) => parts.length >= 3 && isSafeRef(parts[0] ?? ""))
    .map((parts) => ({ ref: parts[0]!, oid: parts[1] ?? "", symbolic: (parts[2] ?? "").length > 0 }))
})

/**
 * Ref updates can change the current branch and every ref-derived commit OID.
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
  const stat = nums(stats).get(file) ?? (item.status === "added" ? yield* statUntrackedFile(cwd, relative) : undefined)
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
  headOid: Schema.optional(Schema.String),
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

export const BaseState = Schema.Literals(["ok", "baseMissing", "noMergeBase", "invalidCommit", "missingParent"])
export type BaseState = Schema.Schema.Type<typeof BaseState>

export const BaseInfo = Schema.Struct({
  state: BaseState,
  name: Schema.optional(Schema.String),
  ref: Schema.optional(Schema.String),
  mergeBase: Schema.optional(Schema.String),
}).annotate({ identifier: "VcsBaseInfo" })
export type BaseInfo = Schema.Schema.Type<typeof BaseInfo>

export const Resolution = Schema.Union([
  Schema.Struct({
    kind: Schema.Literal("committed"),
    commitOid: Schema.String,
    parentOid: Schema.optional(Schema.String),
    parentCount: Schema.Finite,
    subject: Schema.String,
  }),
  Schema.Struct({
    kind: Schema.Literal("branch"),
    sourceOid: Schema.String,
    targetOid: Schema.String,
    mergeBaseOid: Schema.optional(Schema.String),
  }),
]).annotate({ identifier: "VcsDiffResolution" })
export type Resolution = Schema.Schema.Type<typeof Resolution>

export const CommitSummary = Schema.Struct({
  oid: Schema.String,
  shortOid: Schema.String,
  subject: Schema.String,
  author: Schema.String,
  authoredAt: Schema.Finite,
  parentCount: Schema.Finite,
  isHead: Schema.Boolean,
}).annotate({ identifier: "VcsCommitSummary" })
export type CommitSummary = Schema.Schema.Type<typeof CommitSummary>

export const CommitPage = Schema.Struct({
  headOid: Schema.optional(Schema.String),
  commits: Schema.Array(CommitSummary),
  nextCursor: Schema.optional(Schema.String),
}).annotate({ identifier: "VcsCommitPage" })
export type CommitPage = Schema.Schema.Type<typeof CommitPage>

export const BranchInfo = Schema.Struct({
  name: Schema.String,
  ref: Schema.String,
  oid: Schema.String,
  kind: Schema.Literals(["remote", "local"]),
  isCurrent: Schema.Boolean,
}).annotate({ identifier: "VcsBranchInfo" })
export type BranchInfo = Schema.Schema.Type<typeof BranchInfo>

export const BranchList = Schema.Struct({
  currentRef: Schema.optional(Schema.String),
  headOid: Schema.optional(Schema.String),
  branches: Schema.Array(BranchInfo),
  truncated: Schema.Boolean,
}).annotate({ identifier: "VcsBranchList" })
export type BranchList = Schema.Schema.Type<typeof BranchList>

export const DiffSummary = Schema.Struct({
  base: BaseInfo,
  files: Schema.Array(FileDiff),
  resolution: Schema.optional(Resolution),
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

type InspectedCommit =
  | {
      readonly state: "ok"
      readonly oid: string
      readonly firstParent?: string
      readonly parentCount: number
      readonly subject: string
    }
  | { readonly state: "invalidCommit" | "missingParent"; readonly oid: string }

type ResolvedRange = {
  readonly target?: RangeTarget
  readonly base: BaseInfo
  readonly resolution?: Resolution
}

const headCommit = Effect.fnUntraced(function* (git: Git.Interface, cwd: string) {
  const result = yield* git.run(["rev-parse", "--verify", "--quiet", "HEAD^{commit}"], { cwd })
  if (result.exitCode !== 0) return
  const oid = result.text().trim()
  return isCommitOid(oid) ? oid : undefined
})

const inspected = (value: InspectedCommit): InspectedCommit => value
const resolvedRange = (value: ResolvedRange): ResolvedRange => value

const inspectCommit = Effect.fnUntraced(function* (git: Git.Interface, cwd: string, oid: string) {
  if (!isCommitOid(oid)) return inspected({ state: "invalidCommit", oid })
  const raw = yield* git.run(["cat-file", "-p", oid], { cwd })
  if (raw.exitCode !== 0) return inspected({ state: "invalidCommit", oid })
  const lines = raw.text().split(/\r?\n/)
  if (!lines[0]?.startsWith("tree ")) return inspected({ state: "invalidCommit", oid })
  const boundary = lines.indexOf("")
  const header = boundary < 0 ? lines : lines.slice(0, boundary)
  const parents = header
    .filter((line) => line.startsWith("parent "))
    .map((line) => line.slice("parent ".length).trim())
    .filter(isCommitOid)
  const firstParent = parents[0]
  if (firstParent) {
    const exists = yield* git.run(["cat-file", "-e", `${firstParent}^{commit}`], { cwd })
    if (exists.exitCode !== 0) return inspected({ state: "missingParent", oid })
  }
  const message = boundary < 0 ? [] : lines.slice(boundary + 1)
  const subject = message.find((line) => line.trim().length > 0)?.trim() ?? oid.slice(0, 7)
  return inspected({
    state: "ok",
    oid,
    ...(firstParent ? { firstParent } : {}),
    parentCount: parents.length,
    subject,
  })
})

const resolveExplicitRange = Effect.fnUntraced(function* (
  git: Git.Interface,
  cwd: string,
  mode: Mode,
  selection?: RangeSelection,
) {
  if (mode === "committed") {
    if (
      !selection?.commitOid ||
      selection.sourceOid !== undefined ||
      selection.targetOid !== undefined ||
      !isCommitOid(selection.commitOid)
    ) {
      return resolvedRange({ base: { state: "invalidCommit" } })
    }
    const commit = yield* inspectCommit(git, cwd, selection.commitOid)
    if (commit.state !== "ok") return resolvedRange({ base: { state: commit.state } })
    return resolvedRange({
      target: {
        ref: commit.firstParent ?? emptyTree(commit.oid),
        query: { to: commit.oid },
      },
      base: { state: "ok" },
      resolution: {
        kind: "committed",
        commitOid: commit.oid,
        ...(commit.firstParent ? { parentOid: commit.firstParent } : {}),
        parentCount: commit.parentCount,
        subject: commit.subject,
      },
    })
  }
  if (mode !== "branch") return
  if (
    selection?.commitOid !== undefined ||
    !selection?.sourceOid ||
    !selection.targetOid ||
    !isCommitOid(selection.sourceOid) ||
    !isCommitOid(selection.targetOid)
  ) {
    return resolvedRange({ base: { state: "invalidCommit" } })
  }
  const { sourceOid, targetOid } = selection
  const resolutionBase = { kind: "branch" as const, sourceOid, targetOid }
  const source = yield* git.run(["cat-file", "-e", `${sourceOid}^{commit}`], { cwd })
  if (source.exitCode !== 0) return resolvedRange({ base: { state: "invalidCommit" } })
  const targetExists = yield* git.run(["cat-file", "-e", `${targetOid}^{commit}`], { cwd })
  if (targetExists.exitCode !== 0) {
    return resolvedRange({ base: { state: "baseMissing", ref: targetOid }, resolution: resolutionBase })
  }
  const mergeBase = yield* git.mergeBase(cwd, targetOid, sourceOid)
  if (!mergeBase) {
    return resolvedRange({ base: { state: "noMergeBase", ref: targetOid }, resolution: resolutionBase })
  }
  return resolvedRange({
    target: { ref: mergeBase, query: { to: sourceOid } },
    base: { state: "ok", ref: targetOid, mergeBase },
    resolution: { ...resolutionBase, mergeBaseOid: mergeBase },
  })
})

const listCommitPage = Effect.fnUntraced(function* (git: Git.Interface, cwd: string, limit: number, cursor?: string) {
  const head = yield* headCommit(git, cwd)
  if (!head) return { commits: [] }
  const parsed = cursor ? COMMIT_CURSOR.exec(cursor)?.groups : undefined
  const anchor = parsed?.oid ?? head
  const offset = Math.max(0, Number(parsed?.offset ?? "0"))
  const result = yield* git.run(
    [
      "log",
      anchor,
      "--topo-order",
      `--skip=${offset}`,
      `--max-count=${limit + 1}`,
      "--format=%H%x1f%h%x1f%P%x1f%an%x1f%at%x1f%s%x1e",
    ],
    { cwd },
  )
  if (result.exitCode !== 0) return { headOid: head, commits: [] }
  const rows = result
    .text()
    .split("\x1e")
    .map((item) => item.trim())
    .filter(Boolean)
    .map((item) => item.split("\x1f"))
    .filter((parts) => parts.length >= 6 && isCommitOid(parts[0] ?? ""))
  const page = rows.slice(0, limit)
  return {
    headOid: head,
    commits: page.map((parts) => ({
      oid: parts[0]!,
      shortOid: parts[1] ?? parts[0]!.slice(0, 7),
      subject: parts[5] ?? "",
      author: parts[3] ?? "",
      authoredAt: Number(parts[4] ?? 0),
      parentCount: (parts[2] ?? "").split(/\s+/).filter(Boolean).length,
      isHead: parts[0] === head,
    })),
    ...(rows.length > limit ? { nextCursor: `${anchor}:${offset + limit}` } : {}),
  }
})

const listBranches = Effect.fnUntraced(function* (git: Git.Interface, cwd: string) {
  const [current, head] = yield* Effect.all([git.branch(cwd), headCommit(git, cwd)], { concurrency: 2 })
  const refs = (yield* listRefs(git, cwd)).filter((item) => !item.symbolic && isCommitOid(item.oid))
  const currentRef = current ? `refs/heads/${current}` : undefined
  const branches = refs
    .map((item) => ({
      name: baseName(item.ref),
      ref: item.ref,
      oid: item.oid,
      kind: item.ref.startsWith("refs/remotes/") ? ("remote" as const) : ("local" as const),
      isCurrent: item.ref === currentRef,
    }))
    .toSorted((left, right) => {
      if (left.isCurrent !== right.isCurrent) return left.isCurrent ? -1 : 1
      if (left.kind !== right.kind) return left.kind === "local" ? -1 : 1
      return left.name.localeCompare(right.name)
    })
  return {
    ...(currentRef ? { currentRef } : {}),
    ...(head ? { headOid: head } : {}),
    branches: branches.slice(0, MAX_BRANCHES),
    truncated: branches.length > MAX_BRANCHES,
  }
})

export interface Interface {
  readonly init: () => Effect.Effect<void>
  readonly branch: () => Effect.Effect<string | undefined>
  readonly headOid: () => Effect.Effect<string | undefined>
  readonly defaultBranch: () => Effect.Effect<string | undefined>
  readonly status: () => Effect.Effect<FileStatus[]>
  readonly diff: (mode: Mode, options?: DiffOptions) => Effect.Effect<FileDiff[]>
  readonly diffSummary: (mode: Mode, counts?: SummaryCounts, selection?: RangeSelection) => Effect.Effect<DiffSummary>
  readonly diffFile: (mode: Mode, file: string, selection?: RangeSelection) => Effect.Effect<FileDiff[]>
  readonly commits: (limit: number, cursor?: string) => Effect.Effect<CommitPage>
  readonly branches: () => Effect.Effect<BranchList>
  readonly diffRaw: () => Effect.Effect<string>
  readonly apply: (input: ApplyInput) => Effect.Effect<ApplyResult, PatchApplyError>
}

interface State {
  current: string | undefined
  root: Git.Base | undefined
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
          } satisfies State
        }

        const [current, root] = yield* Effect.all([git.branch(ctx.directory), git.defaultBranch(ctx.directory)], {
          concurrency: 2,
        })
        const value: State = {
          current,
          root,
        }

        const unsubscribe = yield* events.listen((event) => {
          if (event.type !== Watcher.Event.Updated.type || event.location?.directory !== ctx.directory)
            return Effect.void
          const data = event.data as EventV2.Data<typeof Watcher.Event.Updated>
          if (isIndexMetadata(data.file)) return events.publish(Event.IndexUpdated, {}).pipe(Effect.asVoid)
          if (!isVcsMetadata(data.file)) return Effect.void
          return Effect.gen(function* () {
            const next = yield* git.branch(ctx.directory)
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
        const ctx = yield* InstanceState.context
        if (ctx.project.vcs !== "git") return
        yield* InstanceState.get(state)
        return yield* git.branch(ctx.directory)
      }),
      headOid: Effect.fn("Vcs.headOid")(function* () {
        const ctx = yield* InstanceState.context
        if (ctx.project.vcs !== "git") return
        return yield* headCommit(git, ctx.directory)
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
        const pending = list.filter((item) => !map.has(item.file) && needsUntrackedStat(item, false))
        const untracked = yield* statUntrackedBatch(ctx.worktree, "", pending)
        return list.toSorted((a, b) => a.file.localeCompare(b.file)).map((item) => {
          const stat = map.get(item.file) ?? untracked.get(item.file)
          return {
            file: item.file,
            additions: stat?.additions ?? 0,
            deletions: stat?.deletions ?? 0,
            status: item.status,
          } satisfies FileStatus
        })
      }),
      diff: Effect.fn("Vcs.diff")(function* (mode: Mode, options?: DiffOptions) {
        const ctx = yield* InstanceState.context
        if (ctx.project.vcs !== "git") return []
        if (mode === "git") {
          return yield* track(git, ctx.directory, (yield* git.hasHead(ctx.directory)) ? "HEAD" : undefined, options)
        }
        const explicit = yield* resolveExplicitRange(git, ctx.directory, mode, options)
        if (explicit) {
          if (!explicit.target) return []
          return yield* rangeDiff(git, ctx.directory, mode, options, explicit.target)
        }
        if (mode === "unstaged" || mode === "staged") {
          return yield* rangeDiff(git, ctx.directory, mode, options)
        }
        return []
      }),
      diffSummary: Effect.fn("Vcs.diffSummary")(function* (
        mode: Mode,
        countMode?: SummaryCounts,
        selection?: RangeSelection,
      ) {
        const ctx = yield* InstanceState.context
        if (ctx.project.vcs !== "git") {
          return { base: { state: "ok" }, files: [] } satisfies DiffSummary
        }
        const explicit = yield* resolveExplicitRange(git, ctx.directory, mode, selection)
        if (explicit) {
          if (mode === "git" || !explicit.target) {
            return {
              base: explicit.base,
              files: [],
              ...(explicit.resolution ? { resolution: explicit.resolution } : {}),
              ...(countMode ? { counts: "complete" as const } : {}),
            } satisfies DiffSummary
          }
          if (countMode === "only") {
            const files = countFiles(yield* git.stats(ctx.directory, explicit.target.ref, explicit.target.query))
            return {
              base: explicit.base,
              files,
              ...(explicit.resolution ? { resolution: explicit.resolution } : {}),
              counts: "complete",
            } satisfies DiffSummary
          }
          let trackedDeferred = false
          const options =
            countMode === "deferred"
              ? ({
                  metadata: true,
                  onDeferredTracked: () => {
                    trackedDeferred = true
                  },
                } satisfies DiffOptions)
              : ({ summary: true } satisfies DiffOptions)
          const files = yield* rangeDiff(git, ctx.directory, mode, options, explicit.target)
          return {
            base: explicit.base,
            files,
            ...(explicit.resolution ? { resolution: explicit.resolution } : {}),
            ...(countMode === "deferred"
              ? { counts: trackedDeferred ? ("deferred" as const) : ("complete" as const) }
              : {}),
          } satisfies DiffSummary
        }
        const noHeadGit = mode === "git" ? !(yield* git.hasHead(ctx.directory)) : false
        if (countMode === "only") {
          const files = countFiles(
            noHeadGit
              ? yield* track(git, ctx.directory, undefined, { summary: true })
              : yield* summaryCounts(git, ctx.directory, mode),
          )
          return { base: { state: "ok" }, files, counts: "complete" } satisfies DiffSummary
        }
        let trackedDeferred = false
        const options =
          countMode === "deferred" && !noHeadGit
            ? {
                metadata: true,
                onDeferredTracked: () => {
                  trackedDeferred = true
                },
              }
            : { summary: true }
        const files =
          mode === "git"
            ? yield* track(git, ctx.directory, noHeadGit ? undefined : "HEAD", options)
            : mode === "unstaged" || mode === "staged"
              ? yield* rangeDiff(git, ctx.directory, mode, options)
              : []
        yield* Effect.logDebug("vcs.diff.summary", {
          mode,
          files: files.length,
          patchBytes: 0,
        })
        return {
          base: { state: "ok" },
          files,
          ...(countMode === "deferred"
            ? { counts: trackedDeferred ? ("deferred" as const) : ("complete" as const) }
            : {}),
        } satisfies DiffSummary
      }),
      diffFile: Effect.fn("Vcs.diffFile")(function* (mode: Mode, file: string, selection?: RangeSelection) {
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
        const explicit = yield* resolveExplicitRange(git, ctx.directory, mode, selection)
        if (explicit) {
          if (!explicit.target) return []
          return yield* read(explicit.target.ref, explicit.target.query, false)
        }
        if (mode === "git") {
          const hasHead = yield* git.hasHead(ctx.directory)
          const ref = hasHead ? "HEAD" : undefined
          return yield* read(ref, {}, true, !hasHead)
        }
        if (mode !== "unstaged" && mode !== "staged") return []
        const target = yield* rangeTarget(git, ctx.directory, mode)
        if (!target) return []
        return yield* read(target.ref, target.query, mode === "unstaged")
      }),
      commits: Effect.fn("Vcs.commits")(function* (limit: number, cursor?: string) {
        const ctx = yield* InstanceState.context
        if (ctx.project.vcs !== "git") return { commits: [] }
        return yield* listCommitPage(git, ctx.directory, limit, cursor)
      }),
      branches: Effect.fn("Vcs.branches")(function* () {
        const ctx = yield* InstanceState.context
        if (ctx.project.vcs !== "git") return { branches: [], truncated: false }
        return yield* listBranches(git, ctx.directory)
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
