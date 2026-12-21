import { LayerNode } from "@opencode-ai/core/effect/layer-node"
import path from "path"
import { pathToFileURL } from "url"
import { Effect, Layer, Context, Schema } from "effect"
import { NamedError } from "@opencode-ai/core/util/error"
import type { Agent } from "@/agent/agent"
import { EventV2Bridge } from "@/event-v2-bridge"
import { EventV2 } from "@opencode-ai/core/event"
import { InstanceState } from "@/effect/instance-state"
import { Global } from "@opencode-ai/core/global"
import { Permission } from "@/permission"
import { FSUtil } from "@opencode-ai/core/fs-util"
import { Config } from "@/config/config"
import { FrontmatterError } from "@opencode-ai/core/v1/config/error"
import { ConfigMarkdown } from "@/config/markdown"
import { RuntimeFlags } from "@/effect/runtime-flags"
import { Glob } from "@opencode-ai/core/util/glob"
import { InstallationVersion } from "@opencode-ai/core/installation/version"
import { sanitizePath } from "@opencode-ai/core/sanitize-path"
import { Discovery } from "./discovery"
import { Defaults } from "./defaults"
import { isRecord } from "@/util/record"
import { SkillPreference } from "./preference"
import { Runtime } from "@opencode-ai/core/runtime"

const CLAUDE_EXTERNAL_DIR = ".claude"
const AGENTS_EXTERNAL_DIR = ".agents"
const EXTERNAL_SKILL_PATTERN = "skills/**/SKILL.md"
const DEVECO_SKILL_PATTERN = "{skill,skills}/**/SKILL.md"
const SKILL_PATTERN = "**/SKILL.md"
const LEGACY_SKILL_ALIASES: Record<string, readonly string[]> = {
  "hmos-design-to-arkts": ["hmos-design2arkts", "hmos-d2a"],
}

export const Info = Schema.Struct({
  name: Schema.String,
  description: Schema.optional(Schema.String),
  location: Schema.String,
  content: Schema.String,
})
export type Info = Schema.Schema.Type<typeof Info>

export const Scope = Schema.Literals(["global", "project", "builtin"])
export type Scope = Schema.Schema.Type<typeof Scope>

export const Status = Schema.Struct({
  ...Info.fields,
  scope: Scope,
  enabled: Schema.Boolean,
  bundled: Schema.optional(Schema.Boolean),
})
export type Status = Schema.Schema.Type<typeof Status>

export const UpdateInput = Schema.Struct({
  scope: Scope,
  enabled: Schema.Boolean,
})
export type UpdateInput = Schema.Schema.Type<typeof UpdateInput>

export const Event = {
  Updated: EventV2.define({
    type: "skill.updated",
    schema: {
      total: Schema.Number,
      added: Schema.Array(Schema.String),
      removed: Schema.Array(Schema.String),
    },
  }),
}

export const RefreshResult = Schema.Struct({
  total: Schema.Number,
  added: Schema.Array(Schema.String),
  removed: Schema.Array(Schema.String),
})
export type RefreshResult = Schema.Schema.Type<typeof RefreshResult>

const Issue = Schema.StructWithRest(
  Schema.Struct({
    message: Schema.String,
    path: Schema.Array(Schema.String),
  }),
  [Schema.Record(Schema.String, Schema.Unknown)],
)

function isSkillFrontmatter(data: unknown): data is { name: string; description?: string } {
  return (
    isRecord(data) &&
    typeof data.name === "string" &&
    (data.description === undefined || typeof data.description === "string")
  )
}

export class InvalidError extends Schema.TaggedErrorClass<InvalidError>()("SkillInvalidError", {
  path: Schema.String,
  message: Schema.optional(Schema.String),
  issues: Schema.optional(Schema.Array(Issue)),
}) {}

export class NameMismatchError extends Schema.TaggedErrorClass<NameMismatchError>()("SkillNameMismatchError", {
  path: Schema.String,
  expected: Schema.String,
  actual: Schema.String,
}) {}

export class NotFoundError extends Schema.TaggedErrorClass<NotFoundError>()("Skill.NotFoundError", {
  name: Schema.String,
  available: Schema.Array(Schema.String),
}) {
  override get message() {
    return `Skill "${this.name}" not found. Available skills: ${this.available.join(", ") || "none"}`
  }
}

type Entry = Info & { scope: Scope; bundled?: boolean }

type ScanState = {
  matches: Map<string, Scope>
  ignored: Set<string>
}

export interface Interface {
  readonly get: (name: string) => Effect.Effect<Info | undefined>
  readonly require: (name: string) => Effect.Effect<Info, NotFoundError>
  readonly all: () => Effect.Effect<Info[]>
  readonly statuses: () => Effect.Effect<Status[]>
  readonly setEnabled: (name: string, scope: Scope, enabled: boolean) => Effect.Effect<Status, NotFoundError>
  readonly dirs: () => Effect.Effect<string[]>
  readonly available: (agent?: Agent.Info) => Effect.Effect<Info[]>
  readonly refresh: () => Effect.Effect<RefreshResult>
}

const read = Effect.fnUntraced(function* (
  match: { path: string; scope: Scope },
  events: EventV2Bridge.Service["Service"],
) {
  const md = yield* Effect.tryPromise({
    try: () => ConfigMarkdown.parse(match.path),
    catch: (err) => err,
  }).pipe(
    Effect.catch(
      Effect.fnUntraced(function* (err) {
        const message = FrontmatterError.isInstance(err) ? err.data.message : `Failed to parse skill ${match.path}`
        const { Session } = yield* Effect.promise(() => import("@/session/session"))
        yield* events.publish(Session.Event.Error, { error: new NamedError.Unknown({ message }).toObject() })
        yield* Effect.logError("failed to load skill", { skill: match.path, error: err })
        return undefined
      }),
    ),
  )

  if (!md) return

  if (!isSkillFrontmatter(md.data)) return

  return {
    name: md.data.name,
    description: md.data.description,
    location: match.path,
    content: md.content,
    scope: match.scope,
  }
})

const scan = Effect.fnUntraced(function* (
  state: ScanState,
  root: string,
  pattern: string,
  opts: { skillScope: Scope; dot?: boolean; logScope?: string },
) {
  const matches = yield* Effect.tryPromise({
    try: () =>
      Glob.scan(pattern, {
        cwd: root,
        absolute: true,
        include: "file",
        symlink: true,
        dot: opts?.dot,
        ignoreChildren: state.ignored.size ? (dir) => state.ignored.has(dir) : undefined,
      }),
    catch: (error) => error,
  }).pipe(
    Effect.catch((error) => {
      if (!opts.logScope) return Effect.die(error)
      return Effect.logError(`failed to scan ${opts.logScope} skills`, { dir: root, error: error }).pipe(
        Effect.as([] as string[]),
      )
    }),
  )

  for (const match of matches) {
    state.matches.set(match, opts.skillScope)
  }
})

function projectScope(target: string, directory: string, worktree: string): Scope {
  for (const root of [directory, ...(worktree === "/" ? [] : [worktree])]) {
    if (FSUtil.contains(root, target)) return "project"
  }
  return "global"
}

const discoverSkills = Effect.fnUntraced(function* (
  config: Config.Interface,
  discovery: Discovery.Interface,
  fsys: FSUtil.Interface,
  global: Global.Interface,
  flags: RuntimeFlags.Service["Service"],
  events: EventV2Bridge.Service["Service"],
  directory: string,
  worktree: string,
  projectID: string,
) {
  const state: ScanState = { matches: new Map(), ignored: new Set() }
  const cfg = yield* config.get()
  // Only the Harness hook marks its root. User paths named dist/skill remain recursive.
  const source: unknown = cfg.skills && Reflect.get(cfg.skills, Symbol.for("deveco.harness.skillRoot"))
  const bundle = typeof source === "string" && path.isAbsolute(source) ? source : undefined

  const readMatches = Effect.fnUntraced(function* (cache?: Map<string, Entry | undefined>) {
    const entries = yield* Effect.forEach(
      state.matches,
      Effect.fnUntraced(function* ([file, scope]) {
        const entry = cache?.has(file) ? cache.get(file) : yield* read({ path: file, scope }, events)
        cache?.set(file, entry)
        if (entry) return entry.scope === scope ? entry : { ...entry, scope }
      }),
      { concurrency: "unbounded" },
    )
    state.matches.clear()
    return entries.filter((entry) => entry !== undefined)
  })

  if (!flags.disableDefaultSkills) {
    if (bundle && !flags.pure && !flags.disableDefaultPlugins) {
      // Keep the global enable/disable preference. Nested SDK resources are not Skills.
      yield* scan(state, bundle, "*/SKILL.md", { skillScope: "global", logScope: "Harness" })
    }
    const defaultDir = yield* Defaults.ensure(InstallationVersion, fsys).pipe(Effect.orDie)
    yield* scan(state, defaultDir, SKILL_PATTERN, { skillScope: "builtin" })
  }
  const defaults = yield* readMatches()
  const names = new Set(defaults.map((entry) => entry.name))
  const builtinNames = new Set(defaults.filter((entry) => entry.scope === "builtin").map((entry) => entry.name))
  // A built-in Skill owns its alias names at global scope.
  const aliases = new Map(
    Object.entries(LEGACY_SKILL_ALIASES).flatMap(([name, legacy]) =>
      builtinNames.has(name) ? legacy.map((alias) => [alias, name] as const) : [],
    ),
  )
  // A broader user search path may also contain the package.
  if (bundle) state.ignored.add(bundle)
  const roots = Array.from(new Set([global.config, Global.Path.config].map((dir) => path.join(dir, "skills"))))
  // Only the standard global Skill roots shadow built-in and Harness names.
  // Explicitly configured global sources (skills.paths, skills.urls) keep
  // overriding the defaults.
  const standardGlobalRoots = [
    ...roots,
    path.join(global.home, ".deveco", "skills"),
    path.join(global.home, AGENTS_EXTERNAL_DIR, "skills"),
    path.join(global.home, CLAUDE_EXTERNAL_DIR, "skills"),
  ]
  const hidden = (location: string) => Array.from(state.ignored).some((dir) => FSUtil.contains(dir, location))
  const reported = new Set<string>()
  const shadowed = (entry: Entry) => {
    if (entry.scope !== "global" || !standardGlobalRoots.some((root) => FSUtil.contains(root, entry.location))) {
      return undefined
    }
    const alias = aliases.get(entry.name)
    if (alias) return `legacy alias of built-in Skill ${alias}`
    if (names.has(entry.name)) return "same-name built-in or Harness Skill"
    return undefined
  }
  const ignoreShadowed = Effect.fnUntraced(function* (entry: Entry) {
    const reason = shadowed(entry)
    if (!reason) return false
    state.ignored.add(path.dirname(entry.location))
    if (reported.has(entry.location)) return true
    reported.add(entry.location)
    yield* Effect.logInfo("skill ignored", { name: entry.name, reason, location: sanitizePath(entry.location) })
    return true
  })
  const ignoreHidden = Effect.fnUntraced(function* (entry: Entry) {
    if (reported.has(entry.location)) return true
    reported.add(entry.location)
    yield* Effect.logInfo("skill ignored", {
      name: entry.name,
      reason: "inside a hidden Skill directory",
      location: sanitizePath(entry.location),
    })
    return true
  })

  // Check the manifest name before pruning an old installation. A renamed
  // directory, a customized Skill or a partial bundle must work without markers.
  const cached = new Map<string, Entry | undefined>()
  const externalDirs: string[] = []
  const externalEnabled = Runtime.current.mode === "default" && !flags.disableExternalSkills
  if (externalEnabled) {
    if (!flags.disableClaudeCodeSkills) externalDirs.push(CLAUDE_EXTERNAL_DIR)
    externalDirs.push(AGENTS_EXTERNAL_DIR)
  }
  const scanGlobalExternals = Effect.fnUntraced(function* () {
    for (const dir of externalDirs) {
      const root = path.join(global.home, dir)
      if (!(yield* fsys.isDir(root))) continue
      yield* scan(state, root, EXTERNAL_SKILL_PATTERN, { dot: true, skillScope: "global", logScope: "global" })
    }
  })
  const globalEntries: Entry[] = []
  if (names.size) {
    for (const root of roots) {
      yield* scan(state, root, "*/SKILL.md", { skillScope: "global", logScope: "global" })
    }
    for (const entry of yield* readMatches(cached)) {
      yield* ignoreShadowed(entry)
    }
    if (externalEnabled) {
      yield* scanGlobalExternals()
      const entries = yield* readMatches(cached)
      for (const entry of entries) yield* ignoreShadowed(entry)
      for (const entry of entries) {
        if (hidden(entry.location)) {
          yield* ignoreHidden(entry)
          continue
        }
        globalEntries.push(entry)
      }
    }
  }

  if (externalEnabled) {
    if (!names.size) yield* scanGlobalExternals()

    const upDirs = yield* fsys
      .up({ targets: externalDirs, start: directory, stop: worktree })
      .pipe(Effect.catch(() => Effect.succeed([] as string[])))

    for (const root of upDirs) {
      yield* scan(state, root, EXTERNAL_SKILL_PATTERN, { dot: true, skillScope: "project", logScope: "project" })
    }
  }

  // Project Skills remain repository-scoped even when Studio mode disables
  // project .deveco configuration files. Only Skill manifests are scanned here.
  if (Runtime.current.mode === "default") {
    const projectSkillDirs = yield* fsys
      .up({ targets: [".deveco"], start: directory, stop: worktree })
      .pipe(Effect.catch(() => Effect.succeed([] as string[])))
    for (const dir of projectSkillDirs) {
      yield* scan(state, dir, DEVECO_SKILL_PATTERN, { skillScope: "project", logScope: "project" })
    }
  }

  const configDirs = yield* config.directories()
  const isolatedProject = Runtime.current.mode === "deveco-studio" ? Global.projectConfig(projectID) : undefined
  for (const dir of configDirs) {
    const knownGlobal = dir === global.config || dir === Global.Path.config || dir === path.join(global.home, ".deveco")
    yield* scan(state, dir, DEVECO_SKILL_PATTERN, {
      skillScope: dir === isolatedProject ? "project" : knownGlobal ? "global" : projectScope(dir, directory, worktree),
    })
  }

  for (const item of cfg.skills?.paths ?? []) {
    const expanded = item.startsWith("~/") ? path.join(global.home, item.slice(2)) : item
    const dir = path.isAbsolute(expanded) ? expanded : path.join(directory, expanded)
    if (bundle && FSUtil.contains(bundle, dir)) continue
    if (roots.some((root) => path.relative(root, dir) === "")) continue
    if (!(yield* fsys.isDir(dir))) {
      yield* Effect.logWarning("skill path not found", { path: sanitizePath(dir) })
      continue
    }

    yield* scan(state, dir, SKILL_PATTERN, {
      skillScope: item.startsWith("~/") ? "global" : projectScope(dir, directory, worktree),
    })
  }

  for (const url of cfg.skills?.urls ?? []) {
    const pulledDirs = yield* discovery.pull(url)
    for (const dir of pulledDirs) {
      yield* scan(state, dir, SKILL_PATTERN, { skillScope: "global" })
    }
  }

  // Merge in discovery order, independent of how quickly each file was read.
  const skills: Record<string, Entry> = Object.create(null)
  for (const entry of defaults) {
    skills[entry.name] = entry.scope === "global" ? { ...entry, bundled: true } : entry
  }
  const remaining = [...globalEntries, ...(yield* readMatches(cached))]
  for (const entry of remaining) yield* ignoreShadowed(entry)
  for (const entry of remaining) {
    if (hidden(entry.location)) {
      yield* ignoreHidden(entry)
      continue
    }
    if (skills[entry.name]) {
      yield* Effect.logWarning("duplicate skill name", {
        name: entry.name,
        existing: skills[entry.name].location,
        duplicate: entry.location,
      })
    }
    skills[entry.name] = entry
  }
  yield* Effect.logInfo("init", { count: Object.keys(skills).length })
  return { skills }
})

export class Service extends Context.Service<Service, Interface>()("@opencode/Skill") {}

export const layer = Layer.effect(
  Service,
  Effect.gen(function* () {
    const discovery = yield* Discovery.Service
    const config = yield* Config.Service
    const events = yield* EventV2Bridge.Service
    const fsys = yield* FSUtil.Service
    const global = yield* Global.Service
    const flags = yield* RuntimeFlags.Service
    const disabled = Effect.fn("Skill.disabled")(function* () {
      const ctx = yield* InstanceState.context
      return yield* Effect.promise(() => SkillPreference.disabled(global.config, ctx.project.id))
    })
    const isBlocked = (info: Entry, blocked: { global: Set<string>; project: Set<string> }) =>
      info.scope === "builtin" ? false : blocked[info.scope].has(info.name)
    const state = yield* InstanceState.make(
      Effect.fn("Skill.discovery")(function* (ctx) {
        return yield* discoverSkills(
          config,
          discovery,
          fsys,
          global,
          flags,
          events,
          ctx.directory,
          ctx.worktree,
          ctx.project.id,
        )
      }),
      { category: "config" },
    )

    const get = Effect.fn("Skill.get")(function* (name: string) {
      const s = yield* InstanceState.get(state)
      const info = s.skills[name]
      if (!info || isBlocked(info, yield* disabled())) return undefined
      return info
    })

    const require = Effect.fn("Skill.require")(function* (name: string) {
      const s = yield* InstanceState.get(state)
      const info = s.skills[name]
      const blocked = yield* disabled()
      if (info && !isBlocked(info, blocked)) return info
      return yield* new NotFoundError({
        name,
        available: Object.keys(s.skills)
          .filter((item) => !isBlocked(s.skills[item], blocked))
          .toSorted(),
      })
    })

    const all = Effect.fn("Skill.all")(function* () {
      const s = yield* InstanceState.get(state)
      const blocked = yield* disabled()
      return Object.values(s.skills).filter((item) => !isBlocked(item, blocked))
    })

    const statuses = Effect.fn("Skill.statuses")(function* () {
      const s = yield* InstanceState.get(state)
      const blocked = yield* disabled()
      return Object.values(s.skills)
        .map((item) => ({ ...item, enabled: !isBlocked(item, blocked) }))
        .toSorted((a, b) => a.name.localeCompare(b.name))
    })

    const setEnabled = Effect.fn("Skill.setEnabled")(function* (name: string, scope: Scope, enabled: boolean) {
      if (scope === "builtin")
        return yield* new NotFoundError({
          name,
          available: Object.keys((yield* InstanceState.get(state)).skills).toSorted(),
        })
      const s = yield* InstanceState.get(state)
      const info = s.skills[name]
      if (!info || info.scope !== scope)
        return yield* new NotFoundError({ name, available: Object.keys(s.skills).toSorted() })
      const ctx = yield* InstanceState.context
      yield* Effect.promise(() => SkillPreference.setEnabled(global.config, ctx.project.id, scope, name, enabled))
      return { ...info, enabled }
    })

    const dirs = Effect.fn("Skill.dirs")(function* () {
      const s = yield* InstanceState.get(state)
      const blocked = yield* disabled()
      return Array.from(
        new Set(
          Object.values(s.skills)
            .filter((item) => !isBlocked(item, blocked))
            .map((item) => path.dirname(item.location)),
        ),
      )
    })

    const available = Effect.fn("Skill.available")(function* (agent?: Agent.Info) {
      const s = yield* InstanceState.get(state)
      const blocked = yield* disabled()
      const list = Object.values(s.skills)
        .filter((item) => !isBlocked(item, blocked))
        .toSorted((a, b) => a.name.localeCompare(b.name))
      if (!agent) return list
      return list.filter((skill) => Permission.evaluate("skill", skill.name, agent.permission).action !== "deny")
    })

    const refresh = Effect.fn("Skill.refresh")(function* () {
      const before = yield* all()
      yield* InstanceState.invalidate(state)
      const after = yield* all()
      const beforeNames = new Set(before.map((item) => item.name))
      const afterNames = new Set(after.map((item) => item.name))
      const result = {
        total: after.length,
        added: after
          .filter((item) => !beforeNames.has(item.name))
          .map((item) => item.name)
          .toSorted(),
        removed: before
          .filter((item) => !afterNames.has(item.name))
          .map((item) => item.name)
          .toSorted(),
      }
      yield* events.publish(Event.Updated, result)
      return result
    })

    return Service.of({ get, require, all, statuses, setEnabled, dirs, available, refresh })
  }),
)

export const defaultLayer = layer.pipe(
  Layer.provide(Discovery.defaultLayer),
  Layer.provide(Config.defaultLayer),
  Layer.provide(EventV2Bridge.defaultLayer),
  Layer.provide(FSUtil.defaultLayer),
  Layer.provide(Global.layer),
  Layer.provide(RuntimeFlags.defaultLayer),
)

export function fmt(list: Info[], opts: { verbose: boolean }) {
  const described = list.filter((skill) => skill.description !== undefined)
  if (described.length === 0) return "No skills are currently available."
  if (opts.verbose) {
    return [
      "<available_skills>",
      ...described
        .toSorted((a, b) => a.name.localeCompare(b.name))
        .flatMap((skill) => [
          "  <skill>",
          `    <name>${skill.name}</name>`,
          `    <description>${skill.description}</description>`,
          `    <location>${pathToFileURL(skill.location).href}</location>`,
          "  </skill>",
        ]),
      "</available_skills>",
    ].join("\n")
  }

  return [
    "## Available Skills",
    ...described
      .toSorted((a, b) => a.name.localeCompare(b.name))
      .map((skill) => `- **${skill.name}**: ${skill.description}`),
  ].join("\n")
}

export const node = LayerNode.make(layer, [
  Discovery.node,
  Config.node,
  EventV2Bridge.node,
  FSUtil.node,
  Global.node,
  RuntimeFlags.node,
])

export * as Skill from "."
