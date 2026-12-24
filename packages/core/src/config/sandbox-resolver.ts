export * as SandboxResolver from "./sandbox-resolver"

import { Effect, Exit } from "effect"
import {
  BUILTIN_PROFILES,
  isBuiltinProfile,
  SandboxConfigError,
  type SandboxConfig,
  type ProfileDefinition,
  type MutableProfileDefinition,
  type ResolvedProfile,
  type AccessMode,
} from "./sandbox"
import { sanitizePath } from "../sanitize-path"

// ─── Layer identifiers ──────────────────────────────────────
export type ConfigLayer = "global" | "project" | "runtime"

export interface LayeredSandboxConfig {
  global?: SandboxConfig
  project?: SandboxConfig
  runtime?: SandboxConfig
}

// ─── 1. Deep-merge layered configs (S-MERGE-1..5) ───────────

/**
 * Deep-merge sandbox configs across layers: global → project → runtime.
 * Higher layers override lower ones (S-MERGE-1).
 * - profiles: same-name profiles are deep-merged entry-by-key (S-MERGE-2)
 * - workspace_roots arrays: concatenated and de-duplicated (S-MERGE-4)
 * - profile / allowed_profiles / network: highest-layer value wins
 * - Unknown keys would be caught by the schema decoder; this function
 *   only operates on already-decoded SandboxConfig values (S-MERGE-5)
 */
export function mergeLayers(layers: LayeredSandboxConfig): SandboxConfig {
  const ordered = [layers.global, layers.project, layers.runtime].filter(
    (c): c is SandboxConfig => c !== undefined,
  )
  if (ordered.length === 0) return {}

  const result: {
    profile?: string
    profiles?: Record<string, MutableProfileDefinition>
    allowed_profiles?: string[]
    network?: { enabled: boolean }
  } = { profiles: {} }

  for (const cfg of ordered) {
    if (cfg.profile !== undefined) result.profile = cfg.profile
    if (cfg.allowed_profiles !== undefined) result.allowed_profiles = [...cfg.allowed_profiles]
    if (cfg.network !== undefined) result.network = cfg.network
    if (cfg.profiles) mergeProfilesInto(cfg.profiles, result.profiles!)
  }

  if (result.profiles && Object.keys(result.profiles).length === 0) delete result.profiles
  return result as SandboxConfig
}

function mergeProfilesInto(
  profiles: Record<string, ProfileDefinition>,
  target: Record<string, MutableProfileDefinition>,
) {
  for (const [id, def] of Object.entries(profiles)) {
    const existing = target[id]
    target[id] = existing ? mergeProfileDefinitions(existing, toMutable(def)) : toMutable(def)
  }
}

function toMutable(def: ProfileDefinition): MutableProfileDefinition {
  return {
    ...(def.description !== undefined && { description: def.description }),
    ...(def.extends !== undefined && { extends: def.extends }),
    ...(def.workspace_roots !== undefined && { workspace_roots: [...def.workspace_roots] }),
    ...(def.filesystem !== undefined && { filesystem: { ...def.filesystem } }),
    ...(def.network !== undefined && { network: { ...def.network } }),
    ...(def.process !== undefined && { process: { deny_exec: [...def.process.deny_exec] } }),
  }
}

function mergeProfileDefinitions(
  base: MutableProfileDefinition,
  override: MutableProfileDefinition,
): MutableProfileDefinition {
  const merged: MutableProfileDefinition = { ...base }

  if (override.description !== undefined) merged.description = override.description
  if (override.extends !== undefined) merged.extends = override.extends

  // S-MERGE-4: filesystem entries merged by key
  if (override.filesystem) {
    merged.filesystem = { ...(base.filesystem ?? {}), ...override.filesystem }
  }

  // S-MERGE-4: workspace_roots concatenated and de-duplicated
  if (override.workspace_roots) {
    const combined = [...(merged.workspace_roots ?? []), ...override.workspace_roots]
    merged.workspace_roots = [...new Set(combined)]
  }

  if (override.network !== undefined) merged.network = override.network

  if (override.process !== undefined) merged.process = override.process

  return merged
}

// ─── 2. Flatten extends chain (S-MERGE-3) ───────────────────

/**
 * Flatten a profile's extends chain to produce a concrete profile definition.
 * Detects cycles (V-EXT-2) and missing references (V-EXT-1).
 * "full-access" cannot be used as extends parent (V-EXT-3).
 */
export function flattenProfile(
  id: string,
  profiles: Record<string, MutableProfileDefinition>,
): Effect.Effect<MutableProfileDefinition, SandboxConfigError> {
  return resolveProfileChain(id, id, profiles, [])
}

function resolveProfileChain(
  currentId: string,
  rootId: string,
  profiles: Record<string, MutableProfileDefinition>,
  visited: string[],
): Effect.Effect<MutableProfileDefinition, SandboxConfigError> {
  return Effect.gen(function* () {
    if (visited.includes(currentId)) {
      const chain = [...visited, currentId].join(" → ")
      return yield* Effect.fail(
        new SandboxConfigError({
          rule: "V-EXT-2",
          message: `extends chain cycle detected: ${chain}`,
          path: currentId,
        }),
      )
    }
    visited.push(currentId)

    const builtin = yield* resolveBuiltin(currentId, rootId)
    if (builtin) return builtin

    const def = profiles[currentId]
    if (!def) {
      return yield* Effect.fail(
        new SandboxConfigError({
          rule: "V-EXT-1",
          message: `extends references non-existent profile: "${currentId}"`,
          path: rootId,
        }),
      )
    }

    if (!def.extends) return { ...def }

    const parent = yield* resolveProfileChain(def.extends, rootId, profiles, visited)
    return mergeProfileDefinitions(parent, def)
  })
}

function resolveBuiltin(
  currentId: string,
  id: string,
): Effect.Effect<MutableProfileDefinition | undefined, SandboxConfigError> {
  return Effect.gen(function* () {
    if (!isBuiltinProfile(currentId)) return undefined
    if (currentId === "full-access") {
      return yield* Effect.fail(
        new SandboxConfigError({
          rule: "V-EXT-3",
          message: `extends: "full-access" is not allowed`,
          path: id,
        }),
      )
    }
    return toMutable(BUILTIN_PROFILES[currentId])
  })
}

// ─── 3. Load-time validation (V-NAME-1 to V-SEL-2) ──────────

/**
 * Execute all V-* validation rules from §3.3.4.
 * Returns the first error encountered, or void if all pass.
 */
export function validate(merged: SandboxConfig): Effect.Effect<void, SandboxConfigError> {
  return Effect.gen(function* () {
    const { errors } = collectValidationErrors(merged)
    if (errors.length > 0) yield* Effect.fail(errors[0])
  })
}

/**
 * Execute all V-* validation rules and collect every error.
 * Used by the /sandbox UI to display all config issues at once.
 */
export function validateAll(merged: SandboxConfig): SandboxConfigError[] {
  return collectValidationErrors(merged).errors
}

/**
 * Collect every W-* validation warning for the /sandbox UI (FR-UI-007:
 * custom profile details must show warnings, not only errors).
 * Only the synchronous warnings (W-1/W-2/W-3); the W-root existence check
 * is async and only runs in the detailed resolve pipeline below.
 */
export function validateAllWarnings(merged: SandboxConfig): string[] {
  return collectValidationErrors(merged).warnings
}

function collectValidationErrors(merged: SandboxConfig): { errors: SandboxConfigError[]; warnings: string[] } {
  const errors: SandboxConfigError[] = []
  const warnings: string[] = []
  const profiles = (merged.profiles ?? {}) as unknown as Record<string, MutableProfileDefinition>

  for (const [id, def] of Object.entries(profiles)) {
    validateProfileName(id, errors)
    validateExtends(id, def, profiles, errors)
    if (def.filesystem) validateFilesystem(id, def.filesystem, errors, warnings)
    if (!hasEffectiveFilesystem(id, profiles)) {
      warnings.push(`W-2: profile "${id}" has empty or missing filesystem — access remains restricted`)
    }
    if (def.network !== undefined && def.network.enabled === undefined) {
      errors.push(new SandboxConfigError({
        rule: "V-NET-1",
        message: `profile "${id}" has network object without "enabled" field`,
        path: `sandbox.profiles.${id}.network`,
      }))
    }
  }

  validateTopLevelNetwork(merged, errors)
  validateProfileSelection(merged, profiles, errors)

  return { errors, warnings }
}

function validateProfileName(id: string, errors: SandboxConfigError[]) {
  if (isBuiltinProfile(id)) {
    errors.push(new SandboxConfigError({
      rule: "V-NAME-1",
      message: `profile id "${id}" collides with built-in profile name`,
      path: `sandbox.profiles.${id}`,
    }))
  }
  if (id.startsWith(":")) {
    errors.push(new SandboxConfigError({
      rule: "V-NAME-1",
      message: `profile id "${id}" starts with ':' which is reserved for special paths`,
      path: `sandbox.profiles.${id}`,
    }))
  }
}

// W-2: check effective filesystem after extends inheritance.
function hasEffectiveFilesystem(
  id: string,
  profiles: Record<string, MutableProfileDefinition>,
  visited: Set<string> = new Set(),
): boolean {
  if (isBuiltinProfile(id)) return true
  if (visited.has(id)) return false
  visited.add(id)
  const def = profiles[id]
  if (!def) return false
  if (def.filesystem && Object.keys(def.filesystem).length > 0) return true
  if (def.extends) return hasEffectiveFilesystem(def.extends, profiles, visited)
  return false
}

function validateExtends(
  id: string,
  def: MutableProfileDefinition,
  profiles: Record<string, MutableProfileDefinition>,
  errors: SandboxConfigError[],
) {
  if (!def.extends) return
  const exit = Effect.runSyncExit(flattenProfile(id, profiles).pipe(
    Effect.map(() => null),
    Effect.catchTag("ConfigV2.Sandbox.SandboxConfigError", (e) => Effect.succeed(e)),
  ))
  if (Exit.isSuccess(exit) && exit.value instanceof SandboxConfigError) {
    errors.push(exit.value)
  } else if (Exit.isFailure(exit)) {
    errors.push(new SandboxConfigError({
      rule: "V-EXT-1",
      message: `extends resolution failed for profile "${id}"`,
      path: `sandbox.profiles.${id}`,
    }))
  }
}

function validateFilesystem(
  id: string,
  filesystem: Record<string, string>,
  errors: SandboxConfigError[],
  warnings: string[],
) {
  for (const [pathKey, mode] of Object.entries(filesystem)) {
    validatePathKey(id, pathKey, mode, errors, warnings)
  }
}

function validatePathKey(
  id: string,
  pathKey: string,
  mode: string,
  errors: SandboxConfigError[],
  warnings: string[],
) {
  if (!isAbsolutePath(pathKey)) {
    errors.push(new SandboxConfigError({
      rule: "V-PATH-1",
      message: `filesystem path "${pathKey}" in profile "${id}" is not an absolute path, home path (~/), or special path (:)`,
      path: `sandbox.profiles.${id}.filesystem.${pathKey}`,
    }))
  }
  validateGlobRule(id, pathKey, mode, errors)
  const scoped = parseScopedSpecialPath(pathKey)
  if (scoped) validateScopedSubPath(id, pathKey, mode, scoped, errors)
  validateSpecialPathWarnings(id, pathKey, mode, warnings)
}

function validateGlobRule(id: string, pathKey: string, mode: string, errors: SandboxConfigError[]) {
  if ((mode === "read" || mode === "write") && hasGlobChars(pathKey)) {
    if (!isTrailingGlob(pathKey)) {
      errors.push(new SandboxConfigError({
        rule: "V-GLOB-1",
        message: `glob in path "${pathKey}" for mode "${mode}" in profile "${id}" — read/write only allows trailing /**`,
        path: `sandbox.profiles.${id}.filesystem.${pathKey}`,
      }))
    }
  }
}

function validateSpecialPathWarnings(id: string, pathKey: string, mode: string, warnings: string[]) {
  const specialMatch = pathKey.match(/^(:[a-z_]+)/)
  if (specialMatch && !KNOWN_SPECIAL_PATHS.has(specialMatch[1])) {
    warnings.push(`W-1: unknown special path "${specialMatch[1]}" in profile "${id}" — will be ignored`)
  }
  if (pathKey === ":minimal" && mode === "write") {
    warnings.push(`W-3: :minimal = "write" in profile "${id}" — write is no-op, equivalent to read`)
  }
}

function validateScopedSubPath(
  id: string,
  pathKey: string,
  mode: string,
  scoped: { special: string; subPath: string },
  errors: SandboxConfigError[],
) {
  if (hasGlobChars(scoped.subPath) && mode !== "deny") {
    errors.push(new SandboxConfigError({
      rule: "V-GLOB-2",
      message: `glob in scoped sub-path "${pathKey}" in profile "${id}" — glob in special path sub-paths must be deny`,
      path: `sandbox.profiles.${id}.filesystem.${pathKey}`,
    }))
  }
  if (scoped.special === ":tmpdir" || scoped.special === ":slash_tmp" || scoped.special === ":root") {
    errors.push(new SandboxConfigError({
      rule: "V-NEST-1",
      message: `scoped sub-path "${pathKey}" in profile "${id}" — :tmpdir, :slash_tmp, and :root do not support scoped sub-paths`,
      path: `sandbox.profiles.${id}.filesystem.${pathKey}`,
    }))
  }
  for (const comp of scoped.subPath.split("/")) {
    if (comp === "." || comp === "..") {
      errors.push(new SandboxConfigError({
        rule: "V-NEST-2",
        message: `scoped sub-path "${pathKey}" in profile "${id}" contains "." or ".." component`,
        path: `sandbox.profiles.${id}.filesystem.${pathKey}`,
      }))
      break
    }
  }
}

function validateTopLevelNetwork(merged: SandboxConfig, errors: SandboxConfigError[]) {
  if (merged.network !== undefined && merged.network.enabled === undefined) {
    errors.push(new SandboxConfigError({
      rule: "V-NET-2",
      message: `sandbox.network object exists without "enabled" field`,
      path: `sandbox.network`,
    }))
  }
}

function validateProfileSelection(
  merged: SandboxConfig,
  profiles: Record<string, MutableProfileDefinition>,
  errors: SandboxConfigError[],
) {
  if (merged.profile !== undefined) {
    if (!isBuiltinProfile(merged.profile) && !profiles[merged.profile]) {
      errors.push(new SandboxConfigError({
        rule: "V-SEL-1",
        message: `sandbox.profile references undefined profile "${merged.profile}"`,
        path: `sandbox.profile`,
      }))
    }
  }
  if (merged.allowed_profiles && merged.profile !== undefined) {
    if (!merged.allowed_profiles.includes(merged.profile)) {
      errors.push(new SandboxConfigError({
        rule: "V-SEL-2",
        message: `sandbox.profile "${merged.profile}" is not in allowed_profiles [${merged.allowed_profiles.join(", ")}]`,
        path: `sandbox.profile`,
      }))
    }
  }
}

// ─── Path validation helper (V-PATH-1) ──────────────────────

function isAbsolutePath(path: string): boolean {
  // Absolute paths, home paths (~/), and special paths (:) are valid
  if (path.startsWith(":")) return true
  if (path.startsWith("~/")) return true
  if (path.startsWith("/")) return true
  if (/^[a-zA-Z]:[\\/]/.test(path)) return true
  return false
}

// ─── Glob and scoped sub-path helpers (V-GLOB-1/2, V-NEST-1/2) ──

const GLOB_CHARS = /[*?\[\]]/
const KNOWN_SPECIAL_PATHS = new Set([":root", ":workspace_roots", ":tmpdir", ":slash_tmp", ":minimal"])

function hasGlobChars(path: string): boolean {
  return GLOB_CHARS.test(path)
}

// Trailing /** is the only glob pattern allowed for read/write
function isTrailingGlob(path: string): boolean {
  return path.endsWith("/**")
}

// Parse :special/sub-path format. Returns null if not a scoped special path.
function parseScopedSpecialPath(path: string): { special: string; subPath: string } | null {
  const match = path.match(/^(:[a-z_]+)\/(.+)$/)
  if (!match) return null
  return { special: match[1], subPath: match[2] }
}

// ─── 4. Selection resolution (S-SEL-1..3) ───────────────────

export interface SelectionResult {
  profile_id: string
  is_implicit: boolean
  source_layer: ConfigLayer
}

/**
 * Resolve the effective profile selection.
 * S-SEL-1: highest-priority layer's explicit sandbox.profile wins
 * S-SEL-2: no declaration → implicit default full-access (temporary FR-DEF-001
 *   deviation D1: sandbox permission issues block workspace default; restore
 *   workspace once resolved — FR-DEF-001 verification then requires explicit
 *   sandbox.profile declaration)
 * S-SEL-3: resolved result must pass V-SEL-1 / V-SEL-2
 */
export function resolveSelection(layers: LayeredSandboxConfig): SelectionResult {
  // S-SEL-1: check layers from highest to lowest priority
  if (layers.runtime?.profile !== undefined) {
    return { profile_id: layers.runtime.profile, is_implicit: false, source_layer: "runtime" }
  }
  if (layers.project?.profile !== undefined) {
    return { profile_id: layers.project.profile, is_implicit: false, source_layer: "project" }
  }
  if (layers.global?.profile !== undefined) {
    return { profile_id: layers.global.profile, is_implicit: false, source_layer: "global" }
  }

  // S-SEL-2: no declaration → implicit default full-access (temporary D1
  // deviation from FR-DEF-001; see resolveSelection doc comment)
  return { profile_id: "full-access", is_implicit: true, source_layer: "global" }
}

// ─── 5. Resolve effective profile (merge + flatten + select) ──

export interface ProfileResolution {
  profile: ResolvedProfile
  warnings: string[]
}

/**
 * Full resolution pipeline: merge layers → validate → select → flatten → build ResolvedProfile.
 * Also resolves the effective network switch (S-NET-4). Returns the resolved
 * profile together with every collected warning (W-1/W-2/W-3 plus W-root) so
 * callers can surface them (FR-UI-007, /sandbox UI and shell denial hints).
 */
export function resolveProfileDetailed(
  layers: LayeredSandboxConfig,
): Effect.Effect<ProfileResolution, SandboxConfigError> {
  return Effect.gen(function* () {
    const merged = mergeLayers(layers)

    const { errors, warnings } = collectValidationErrors(merged)
    yield* logWarnings(warnings)
    if (errors.length > 0) yield* Effect.fail(errors[0])

    const selection = resolveSelection(layers)

    const profiles = (merged.profiles ?? {}) as unknown as Record<string, MutableProfileDefinition>
    const flatDef = isBuiltinProfile(selection.profile_id)
      ? toMutable(BUILTIN_PROFILES[selection.profile_id])
      : yield* flattenProfile(selection.profile_id, profiles)

    const rootWarnings = yield* collectRootWarnings(flatDef, selection.profile_id)
    yield* logWarnings(rootWarnings)

    const network_enabled = resolveNetworkSwitch(layers, flatDef as unknown as ProfileDefinition)
    const workspace_roots = flatDef.workspace_roots ?? []

    return {
      profile: {
        profile_id: selection.profile_id,
        filesystem: filterUnknownSpecialPaths((flatDef.filesystem ?? {}) as Record<string, AccessMode>),
        network_enabled,
        workspace_roots,
        process: flatDef.process,
        is_implicit: selection.is_implicit,
        source_layer: selection.source_layer,
      } satisfies ResolvedProfile,
      warnings: [...warnings, ...rootWarnings],
    }
  })
}

function logWarnings(warnings: string[]): Effect.Effect<void> {
  return Effect.gen(function* () {
    for (const w of warnings) yield* Effect.logWarning(`[sandbox] ${w}`)
  })
}

/** Drop unknown `:xxx` special paths so they never reach the native backend (W-1). */
function filterUnknownSpecialPaths(filesystem: Record<string, AccessMode>): Record<string, AccessMode> {
  return Object.fromEntries(
    Object.entries(filesystem).filter(([key]) => {
      const m = key.match(/^(:[a-z_]+)/)
      return !m || KNOWN_SPECIAL_PATHS.has(m[1])
    }),
  )
}

// W-root: a declared absolute workspace root that does not exist is
// silently materialized today (validation only checks types) — warn so
// users can locate a typo'd root. Relative/~/ roots defer to S-WR-1
// resolution semantics and are not checked here.
function collectRootWarnings(
  flatDef: MutableProfileDefinition,
  profileId: string,
): Effect.Effect<string[]> {
  return Effect.gen(function* () {
    const warnings: string[] = []
    for (const root of flatDef.workspace_roots ?? []) {
      if (!root.startsWith("/")) continue
      const exists = yield* Effect.promise(() => Bun.file(root).exists())
      if (!exists) {
        warnings.push(
          `W-root: workspace root "${sanitizePath(root)}" in profile "${profileId}" does not exist — check sandbox.profiles.${profileId}.workspace_roots`,
        )
      }
    }
    return warnings
  })
}

/**
 * Full resolution pipeline returning only the resolved profile (legacy shape).
 */
export function resolveProfile(
  layers: LayeredSandboxConfig,
): Effect.Effect<ResolvedProfile, SandboxConfigError> {
  return resolveProfileDetailed(layers).pipe(Effect.map((r) => r.profile))
}

export function validateWindowsProfile(
  layers: LayeredSandboxConfig,
  resolved: ResolvedProfile,
): Effect.Effect<"full-access" | "workspace", SandboxConfigError> {
  return Effect.gen(function* () {
    if (resolved.profile_id === "full-access") return "full-access" as const
    if (resolved.profile_id === "read-only") {
      return yield* new SandboxConfigError({
        rule: "V-WIN-PROFILE-1",
        message: 'Windows CLI supports only "full-access" and profiles based on "workspace"',
        path: "sandbox.profile",
      })
    }

    const merged = mergeLayers(layers)
    const profiles = (merged.profiles ?? {}) as unknown as Record<string, MutableProfileDefinition>
    if ((yield* windowsProfileAncestor(resolved.profile_id, profiles)) !== "workspace") {
      return yield* new SandboxConfigError({
        rule: "V-WIN-PROFILE-1",
        message: `Windows profile "${resolved.profile_id}" must extend "workspace"`,
        path: `sandbox.profiles.${resolved.profile_id}.extends`,
      })
    }
    if (merged.network?.enabled === false) {
      return yield* new SandboxConfigError({
        rule: "V-WIN-NET-1",
        message: "Windows workspace sandbox requires network access to remain enabled",
        path: "sandbox.network.enabled",
      })
    }

    const base = BUILTIN_PROFILES.workspace.filesystem ?? {}
    const unsupported = Object.entries(resolved.filesystem).find(([key, mode]) => base[key] !== mode && mode !== "read")
    if (unsupported) {
      return yield* new SandboxConfigError({
        rule: "V-WIN-FS-1",
        message: `Windows profile "${resolved.profile_id}" may add only read-only filesystem rules`,
        path: `sandbox.profiles.${resolved.profile_id}.filesystem.${unsupported[0]}`,
      })
    }
    if (resolved.filesystem[":workspace_roots"] !== "write") {
      return yield* new SandboxConfigError({
        rule: "V-WIN-FS-2",
        message: 'Windows workspace profiles cannot override ":workspace_roots" write access',
        path: `sandbox.profiles.${resolved.profile_id}.filesystem.:workspace_roots`,
      })
    }
    return "workspace" as const
  })
}

function windowsProfileAncestor(
  id: string,
  profiles: Record<string, MutableProfileDefinition>,
  visited: ReadonlySet<string> = new Set(),
): Effect.Effect<string, SandboxConfigError> {
  if (isBuiltinProfile(id)) return Effect.succeed(id)
  if (visited.has(id)) {
    return new SandboxConfigError({
      rule: "V-WIN-PROFILE-2",
      message: `Windows workspace profile inheritance cycle detected at "${id}"`,
      path: `sandbox.profiles.${id}`,
    })
  }

  const definition = profiles[id]
  if (!definition?.extends) {
    return new SandboxConfigError({
      rule: "V-WIN-PROFILE-1",
      message: `Windows profile "${id}" must extend "workspace"`,
      path: `sandbox.profiles.${id}.extends`,
    })
  }
  if (definition.filesystem && Object.values(definition.filesystem).some((mode) => mode !== "read")) {
    return new SandboxConfigError({
      rule: "V-WIN-FS-1",
      message: `Windows profile "${id}" may add only read-only filesystem rules`,
      path: `sandbox.profiles.${id}.filesystem`,
    })
  }
  if (definition.network?.enabled === false) {
    return new SandboxConfigError({
      rule: "V-WIN-NET-1",
      message: "Windows workspace sandbox requires network access to remain enabled",
      path: `sandbox.profiles.${id}.network.enabled`,
    })
  }
  return windowsProfileAncestor(definition.extends, profiles, new Set([...visited, id]))
}

/**
 * S-NET-4: resolve effective network switch.
 * 1. If any layer declares sandbox.network.enabled, take highest-priority layer's value
 * 2. Otherwise take the resolved profile's network.enabled
 * 3. Otherwise default to true (enabled)
 */
export function resolveNetworkSwitch(
  layers: LayeredSandboxConfig,
  flatDef: ProfileDefinition,
): boolean {
  if (layers.runtime?.network?.enabled !== undefined) return layers.runtime.network.enabled
  if (layers.project?.network?.enabled !== undefined) return layers.project.network.enabled
  if (layers.global?.network?.enabled !== undefined) return layers.global.network.enabled
  if (flatDef.network?.enabled !== undefined) return flatDef.network.enabled
  return true // S-NET-3: default = true
}

// ─── Full pipeline ──────────────────────────────────────────

/**
 * Complete sandbox resolution: merge → validate → select → flatten → resolve.
 */
export function resolveSandbox(
  layers: LayeredSandboxConfig,
): Effect.Effect<ResolvedProfile, SandboxConfigError> {
  return resolveProfile(layers)
}
