export * as McpConfigWriter from "./config-writer"

import path from "node:path"
import { parse, modify, applyEdits, type ParseError as JsoncParseError, printParseErrorCode } from "jsonc-parser"
import { mergeDeep } from "remeda"
import { Flock } from "@opencode-ai/core/util/flock"
import { ConfigMCPV1 } from "@opencode-ai/core/v1/config/mcp"
import { Global } from "@opencode-ai/core/global"
import { Runtime } from "@opencode-ai/core/runtime"
import { Flag } from "@opencode-ai/core/flag/flag"
import { Effect, Schema, SchemaIssue } from "effect"
import { ConfigVariable } from "@/config/variable"
import * as Filesystem from "@/util/filesystem"
import { isRecord } from "@/util/record"

// Config-file persistence for MCP entries. Writes go through jsonc-parser
// `modify` so comments and formatting in deveco.jsonc survive (NFR-2). Every
// write takes a per-file flock: concurrent PUT/DELETE from two windows must
// not interleave read-modify-write cycles and lose updates (design doc §10.3).

export type Scope = "global" | "project"

export interface EntryContext {
  readonly directory: string
  readonly worktree: string
  readonly projectID: string
}

export class ConfigFileError extends Error {
  readonly file: string

  constructor(message: string, file: string) {
    super(message)
    this.file = file
  }
}

export class ValidationError extends Error {
  constructor(
    message: string,
    readonly issues: readonly string[] = [],
  ) {
    super(message)
  }
}

export class EntryNotFoundError extends Error {
  constructor(name: string) {
    super(`MCP server not found in config: ${name}`)
    this.name = name
  }
}

const FORMATTING = { tabSize: 2, insertSpaces: true } as const

// Mirrors `globalConfigFile()` in config/config.ts: write to the highest-priority
// existing global file, creating deveco.jsonc when none exists.
export function globalFile() {
  const candidates = ["deveco.jsonc", "deveco.json", "config.json"].map((file) => path.join(Global.Path.config, file))
  for (const file of candidates) if (Filesystem.stat(file)) return file
  return candidates[0]
}

export function targetFile(scope: Scope, ctx: EntryContext) {
  if (scope === "global") return globalFile()
  return Runtime.current.mode === "deveco-studio"
    ? path.join(Global.projectConfig(ctx.projectID), "deveco.json")
    : path.join(ctx.worktree, ".deveco", "deveco.json")
}

export const validate = Effect.fn("McpConfigWriter.validate")(function* (name: string, config: unknown, file = globalFile()) {
  // `ide` is the reserved name of the ACP-injected IDE MCP: a global entry with
  // the same name would be indistinguishable from that runtime override
  // (design doc §0 v1.11 / architect SE doc §2.3). Applies to add and rename,
  // since rename goes through the same PUT.
  if (name.trim().toLowerCase() === "ide") {
    return yield* Effect.fail(
      new ValidationError("Invalid MCP configuration", ["name: 'ide' is reserved for the built-in IDE MCP"]),
    )
  }
  const issues: string[] = []
  const decoded = yield* Schema.decodeUnknownEffect(ConfigMCPV1.Info)(config).pipe(
    Effect.mapError((error) => {
      const messages = Schema.isSchemaError(error)
        ? SchemaIssue.makeFormatterStandardSchemaV1()(error.issue).issues.map(
            (issue) => `${issue.path?.map(String).join(".") ?? ""}: ${issue.message}`.replace(/^: /, ""),
          )
        : [String(error)]
      return new ValidationError("Invalid MCP configuration", messages)
    }),
  )
  // Two checks sit on top of the schema (design doc §17.2): the schema accepts
  // an empty command array and any string url, both are useless at connect time.
  // The url check runs on the substituted form — the loader replaces env/file
  // placeholder references across the whole file text before decoding, so
  // entries legitimately carry placeholders and a raw canParse would reject
  // every round-trip of one (review finding). Substitution that yields an
  // empty or unreadable value stays tolerated like the loader does: the
  // connect attempt surfaces it.
  if (decoded.type === "local" && decoded.command.length === 0) issues.push("command: must be a non-empty array")
  if (decoded.type === "remote") {
    const url = yield* Effect.tryPromise(() =>
      ConfigVariable.substitute({ text: decoded.url, type: "path", path: file }),
    ).pipe(Effect.catch(() => Effect.succeed(undefined)))
    if (url && !URL.canParse(url)) issues.push("url: must be a parseable URL")
  }
  if (issues.length) return yield* Effect.fail(new ValidationError("Invalid MCP configuration", issues))
  return decoded
})

// The MCP runtime never substitutes by itself — the instance config arrives
// pre-substituted from the loader (config.ts substitutes the whole file text
// before decoding). Management applies must mirror that: hand mcp.add the
  // substituted form while the file keeps the raw placeholders, so an edited
  // env/file placeholder entry round-trips on disk and still connects at runtime
  // (review finding). Any substitution failure (an unreadable file reference, an
  // env value that corrupts the JSON round-trip) falls back to the raw entry — the
  // connect attempt then surfaces the real error, exactly like an instance whose
  // env went missing between loads.
export async function substituteForRuntime<A>(config: A, file = globalFile()): Promise<A> {
  try {
    const substituted = JSON.parse(
      await ConfigVariable.substitute({ text: JSON.stringify(config), type: "path", path: file }),
    )
    return isRecord(substituted) ? (substituted as A) : config
  } catch {
    return config
  }
}

// True when any project-level file also defines this name (scope=project or
// overridden): the current instance's runtime serves a project-influenced
// entry, so global writes must not replace or tear down its client (folded
// scheme, design doc §10.1/§10.3) — file writes still happen, other
// instances pick the global change up at rebuild.
export async function shadowedByProject(ctx: EntryContext, name: string): Promise<boolean> {
  const merged = await readMerged(ctx)
  const entry = merged[name]
  return entry !== undefined && (entry.scope === "project" || entry.overridden)
}

function parseOrThrow(text: string, file: string) {
  const errors: JsoncParseError[] = []
  const data = parse(text, errors, { allowTrailingComma: true })
  if (errors.length) {
    const first = errors[0]
    throw new ConfigFileError(
      `Config file parse error at offset ${first.offset} (${printParseErrorCode(first.error)})`,
      file,
    )
  }
  return data
}

async function readOrThrow(file: string) {
  try {
    return await Filesystem.readText(file)
  } catch (error) {
    if (typeof error === "object" && error !== null && "code" in error && error.code === "ENOENT") return "{}"
    throw error
  }
}

function lockKey(file: string) {
  return `mcp-config:${file}`
}

// Ascending-priority config files of one scope — the exact list readMerged
// folds, so "which file owns the entry" can never drift from what the runtime
// loads next.
async function scopeFiles(scope: Scope, ctx: EntryContext): Promise<string[]> {
  const sources = scope === "global" ? globalSources() : await projectSources(ctx)
  return sources.map((source) => source.file)
}

// Every file of the scope that contains the name, in ascending priority — the
// last entry is the one whose fields win in the merged view. Entries can
// legitimately live in a lower-priority file (legacy config.json, hand edits),
// so updates must locate them instead of always writing the priority file,
// and a stale copy left in another file would resurrect after the next
// rebuild once the winner goes away.
async function containing(files: string[], name: string) {
  const hits: string[] = []
  for (const file of files) {
    const data = parseOrThrow(await readOrThrow(file), file)
    const mcp = isRecord(data) ? data.mcp : undefined
    if (isRecord(mcp) && name in mcp) hits.push(file)
  }
  return hits
}

async function removeFromFile(file: string, name: string) {
  return Flock.withLock(lockKey(file), async () => {
    const text = await readOrThrow(file)
    const data = parseOrThrow(text, file)
    const mcp = isRecord(data) ? data.mcp : undefined
    if (!isRecord(mcp) || !(name in mcp)) return
    const edits = modify(text, ["mcp", name], undefined, { formattingOptions: FORMATTING })
    await Filesystem.write(file, applyEdits(text, edits))
  })
}

export async function write(scope: Scope, ctx: EntryContext, name: string, config: unknown) {
  const hits = await containing(await scopeFiles(scope, ctx), name)
  // Upsert where the entry already lives (highest-priority occurrence) so the
  // update is never shadowed by a stale copy; new entries land in the scope's
  // default file. Same-name duplicates in other files of the scope are then
  // removed — they were invisible in the merged view, so this changes no
  // behavior, but a copy left behind would resurrect after DELETE + rebuild.
  const file = hits.at(-1) ?? targetFile(scope, ctx)
  await Flock.withLock(lockKey(file), async () => {
    const text = await readOrThrow(file)
    parseOrThrow(text, file)
    const edits = modify(text, ["mcp", name], config, { formattingOptions: FORMATTING })
    await Filesystem.write(file, applyEdits(text, edits))
  })
  for (const other of hits) if (other !== file) await removeFromFile(other, name)
  // The actual file anchors {file:...} placeholder resolution for the runtime
  // substitution — the loader resolves against the declaring file's directory.
  return file
}

export async function remove(scope: Scope, ctx: EntryContext, name: string) {
  // Delete every occurrence in the scope: a copy left in a lower-priority file
  // would silently re-become the effective entry after the next rebuild.
  for (const file of await containing(await scopeFiles(scope, ctx), name)) await removeFromFile(file, name)
}

// Lightweight enable flip (design doc §10.5): the plugin sends only the boolean,
// the entry is re-read from disk inside the lock so a concurrent edit to any
// other field of this server can never be overwritten by a stale full config.
// The flip lands in the file where the entry lives — a lower-priority file must
// not 404 while detail still lists the row (review finding). Returns the
// updated entry and the owning file; the file anchors {file:...} substitution
// for validate and the runtime apply.
export async function setEnabled(scope: Scope, ctx: EntryContext, name: string, enabled: boolean) {
  const hit = (await containing(await scopeFiles(scope, ctx), name)).at(-1)
  if (!hit) throw new EntryNotFoundError(name)
  const entry = await Flock.withLock(lockKey(hit), async () => {
    const text = await readOrThrow(hit)
    const data = parseOrThrow(text, hit)
    const mcp = isRecord(data) ? data.mcp : undefined
    const entry = isRecord(mcp) ? mcp[name] : undefined
    if (!isRecord(entry)) throw new EntryNotFoundError(name)
    const next: Record<string, unknown> = { ...entry, enabled }
    const edits = modify(text, ["mcp", name], next, { formattingOptions: FORMATTING })
    await Filesystem.write(hit, applyEdits(text, edits))
    return next
  })
  return { entry, file: hit }
}

export interface MergedEntry {
  readonly config: Record<string, unknown>
  readonly scope: Scope
  // True when a project-level file also defines this name (folded scheme,
  // design doc v1.12): the row is shown with an override marker and its
  // operations are disabled. `config` stays the global-side merge so the user
  // sees what the global layer defines; runtime status still reflects the
  // effective (project) entry.
  readonly overridden: boolean
}

// Live view of configured MCP entries for GET /mcp/detail: global files are
// merged in loader order (config.json < deveco.json < deveco.jsonc), then
// project files walk up from the opened directory — same discovery and merge
// semantics as the legacy Config loader, so a same-name project entry
// influences the merged entry exactly like at runtime. Any name touched by a
// project file is tagged "project" and stays off the settings list.
// A corrupted file surfaces as ConfigFileError (HTTP 409, design doc §10.6).
export async function readMerged(ctx: EntryContext): Promise<Record<string, MergedEntry>> {
  const merged: Record<string, MergeState> = {}
  for (const source of await collectSources(ctx)) await applySource(merged, source)
  return Object.fromEntries(
    Object.entries(merged).map(([name, value]) =>
      value.inGlobal
        ? [name, { config: value.config, scope: "global", overridden: value.project }]
        : [name, { config: value.config, scope: "project", overridden: false }],
    ),
  )
}

// Folds one config file into the merged map: every valid MCP entry updates the
// per-name state by its layer's rule.
async function applySource(merged: Record<string, MergeState>, source: Source) {
  const data = parseOrThrow(await readOrThrow(source.file), source.file)
  const mcp = isRecord(data) ? data.mcp : undefined
  if (!isRecord(mcp)) return
  for (const [name, entry] of Object.entries(mcp)) {
    if (!isRecord(entry)) continue
    merged[name] = source.scope === "global" ? withGlobal(merged[name], entry) : withProject(merged[name], entry)
  }
}

// Intermediate per-name state while folding sources; `inGlobal` decides the
// final scope/overridden projection in readMerged.
interface MergeState {
  config: Record<string, unknown>
  project: boolean
  inGlobal: boolean
}

interface Source {
  readonly file: string
  readonly scope: Scope
}

async function collectSources(ctx: EntryContext): Promise<Source[]> {
  const sources = globalSources()
  const project = await projectSources(ctx)
  return project.length ? sources.concat(project) : sources
}

function globalSources(): Source[] {
  return ["config.json", "deveco.json", "deveco.jsonc"]
    .map((name) => path.join(Global.Path.config, name))
    .filter((file) => Filesystem.stat(file))
    .map((file) => ({ file, scope: "global" as const }))
}

// Project sources mirror the real loader's discovery and merge order exactly
// (config.ts loadInstanceState + ConfigPaths.directories), each source with its
// own gate: Runtime turns configSources.project off entirely in deveco-studio
// mode, yet the loader still merges the isolated studio project config there —
// it is gated by mode only (ConfigPaths.directories). A blanket
// configSources.project early-return made readMerged blind to project entries
// in the production mode, defeating the shadowed-by-project guard.
// Direct deveco.json/jsonc files walk up from the opened directory (nearest
// merges last and wins), then .deveco directories in ConfigPaths.directories
// order — worktree chain (nearest first, farther wins), home, explicit
// DEVECO_CONFIG_DIR, and the deveco-studio isolated project config last
// (highest priority); deveco.json before deveco.jsonc inside a directory.
// Explicit DEVECO_CONFIG / DEVECO_CONFIG_CONTENT file sources are deliberately
// not mirrored: CLI/test-only paths the settings page never reaches (v1.16).
async function projectSources(ctx: EntryContext): Promise<Source[]> {
  const discover = Runtime.current.configSources.project && !Flag.DEVECO_DISABLE_PROJECT_CONFIG
  const direct = discover
    ? (await Filesystem.findUp(["deveco.jsonc", "deveco.json"], ctx.directory, ctx.worktree)).toReversed()
    : []
  const dirs = [
    ...(discover ? await Filesystem.findUp(".deveco", ctx.directory, ctx.worktree) : []),
    ...(Runtime.current.configSources.home
      ? await Filesystem.findUp(".deveco", Global.Path.home, Global.Path.home)
      : []),
    ...(Runtime.current.configSources.explicit && Flag.DEVECO_CONFIG_DIR ? [Flag.DEVECO_CONFIG_DIR] : []),
    ...(Runtime.current.mode === "deveco-studio" ? [Global.projectConfig(ctx.projectID)] : []),
  ]
  const files = [
    ...direct,
    ...dirs.flatMap((dir) =>
      ["deveco.json", "deveco.jsonc"].map((name) => path.join(dir, name)).filter((file) => Filesystem.stat(file)),
    ),
  ]
  return files.map((file) => ({ file, scope: "project" as const }))
}

// A global layer merges on top of earlier global layers (loader order) and
// marks the name global-owned.
function withGlobal(existing: MergeState | undefined, entry: Record<string, unknown>): MergeState {
  return {
    config: existing?.inGlobal ? (mergeDeep(existing.config, entry) as Record<string, unknown>) : { ...entry },
    project: existing?.project ?? false,
    inGlobal: true,
  }
}

// Project sources never change the displayed global config; they mark the
// name overridden and only extend the config of project-only names, which
// stay off the settings list anyway.
function withProject(existing: MergeState | undefined, entry: Record<string, unknown>): MergeState {
  return {
    config: projectConfig(existing, entry),
    project: true,
    inGlobal: existing?.inGlobal ?? false,
  }
}

function projectConfig(existing: MergeState | undefined, entry: Record<string, unknown>) {
  if (existing?.inGlobal) return existing.config
  if (existing) return mergeDeep(existing.config, entry) as Record<string, unknown>
  return { ...entry }
}
