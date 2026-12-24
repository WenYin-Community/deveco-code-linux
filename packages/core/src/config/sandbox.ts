export * as ConfigSandbox from "./sandbox"

import { Schema } from "effect"

// ─── Access Mode ────────────────────────────────────────────
// §3.3.3: read = ✓ read ✗ write; write = ✓ read ✓ write; deny = ✗ read ✗ write

export const AccessMode = Schema.Literals(["read", "write", "deny"]).annotate({
  identifier: "ConfigV2.Sandbox.AccessMode",
  description: "File access mode: read, write, deny",
})
export type AccessMode = typeof AccessMode.Type

// ─── Network Override ───────────────────────────────────────
// §3.3.2: sandbox.network = { "enabled": boolean } (required when present)

export const NetworkOverride = Schema.Struct({
  enabled: Schema.Boolean,
}).annotate({
  identifier: "ConfigV2.Sandbox.NetworkOverride",
  description: "Independent network switch; highest-priority-layer value wins (S-NET-4)",
})
export type NetworkOverride = typeof NetworkOverride.Type

// ─── Process Override ──────────────────────────────────────
// User-configurable process exec deny list; maps to native ProcessSandboxPolicy

export const ProcessOverride = Schema.Struct({
  deny_exec: Schema.Array(Schema.String),
}).annotate({
  identifier: "ConfigV2.Sandbox.ProcessOverride",
  description: "Process exec deny list; absolute paths to block from direct exec",
})
export type ProcessOverride = typeof ProcessOverride.Type

// ─── Profile Definition ─────────────────────────────────────
// §3.3.2: profiles.<id> = { description, extends, workspace_roots, filesystem, network }

export const ProfileDefinition = Schema.Struct({
  description: Schema.String.pipe(Schema.optional),
  extends: Schema.String.pipe(Schema.optional),
  workspace_roots: Schema.Array(Schema.String).pipe(Schema.optional),
  filesystem: Schema.Record(Schema.String, AccessMode).pipe(Schema.optional),
  network: NetworkOverride.pipe(Schema.optional),
  process: ProcessOverride.pipe(Schema.optional),
}).annotate({
  identifier: "ConfigV2.Sandbox.ProfileDefinition",
  description: "A named sandbox profile definition; extends flattens at load time",
})
export type ProfileDefinition = typeof ProfileDefinition.Type

// ─── Profile Map ────────────────────────────────────────────
export const Profiles = Schema.Record(Schema.String, ProfileDefinition).annotate({
  identifier: "ConfigV2.Sandbox.Profiles",
  description:
    "User-defined profile map; keys must not start with ':' or collide with built-in names (V-NAME-1)",
})
export type Profiles = typeof Profiles.Type

// ─── Sandbox Config ─────────────────────────────────────────
// §3.3.2: the full sandbox key

export const SandboxConfig = Schema.Struct({
  profile: Schema.String.pipe(Schema.optional),
  profiles: Profiles.pipe(Schema.optional),
  allowed_profiles: Schema.Array(Schema.String).pipe(Schema.optional),
  network: NetworkOverride.pipe(Schema.optional),
}).annotate({
  identifier: "ConfigV2.Sandbox.SandboxConfig",
  description:
    "Sandbox configuration: profile selection, definitions, whitelist, and network override",
})
export type SandboxConfig = typeof SandboxConfig.Type

// ─── S-MERGE-5: Strict shape validation ─────────────────────
// Validates the basic shape of a parsed JSON object before casting to SandboxConfig.
// Unknown keys are hard errors, matching the config framework (parse.ts rejects
// unrecognized top-level keys). FR-FAIL-001: callers fail closed on the returned
// error — never silently drop the layer, which fails open to full-access.
// Messages name the offending key only; config values are never included.

const shapeError = (message: string, path: string) => new SandboxConfigError({ rule: "S-MERGE-5", message, path })

export function validateSandboxShape(raw: unknown): SandboxConfig | SandboxConfigError {
  if (!raw || typeof raw !== "object") return shapeError('"sandbox" must be an object', "sandbox")
  const obj = raw as Record<string, unknown>

  const knownTopKeys = new Set(["profile", "profiles", "allowed_profiles", "network"])
  for (const key of Object.keys(obj)) {
    if (!knownTopKeys.has(key)) return shapeError(`unknown key "${key}" in "sandbox"`, `sandbox.${key}`)
  }

  if (obj.profile !== undefined && typeof obj.profile !== "string")
    return shapeError('"sandbox.profile" must be a string', "sandbox.profile")

  if (obj.allowed_profiles !== undefined) {
    if (!Array.isArray(obj.allowed_profiles) || !obj.allowed_profiles.every((v) => typeof v === "string"))
      return shapeError('"sandbox.allowed_profiles" must be an array of strings', "sandbox.allowed_profiles")
  }

  if (obj.network !== undefined) {
    const error = validateNetwork(obj.network, "sandbox.network")
    if (error) return error
  }

  if (obj.profiles !== undefined) {
    if (typeof obj.profiles !== "object" || obj.profiles === null)
      return shapeError('"sandbox.profiles" must be an object', "sandbox.profiles")
    for (const [id, val] of Object.entries(obj.profiles as Record<string, unknown>)) {
      const error = validateProfileDefinition(id, val)
      if (error) return error
    }
  }

  return obj as SandboxConfig
}

const knownNetKeys = new Set(["enabled"])
const knownProfileKeys = new Set(["description", "extends", "workspace_roots", "filesystem", "network", "process"])

function validateNetwork(raw: unknown, at: string): SandboxConfigError | undefined {
  if (typeof raw !== "object" || raw === null) return shapeError(`"${at}" must be an object`, at)
  const net = raw as Record<string, unknown>
  for (const key of Object.keys(net)) {
    if (!knownNetKeys.has(key)) return shapeError(`unknown key "${key}" in "${at}"`, `${at}.${key}`)
  }
  if (typeof net.enabled !== "boolean") return shapeError(`"${at}.enabled" must be a boolean`, `${at}.enabled`)
}

function validateProfileDefinition(id: string, raw: unknown): SandboxConfigError | undefined {
  const at = `sandbox.profiles.${id}`
  if (!raw || typeof raw !== "object") return shapeError(`profile "${id}" must be an object`, at)
  const p = raw as Record<string, unknown>
  for (const key of Object.keys(p)) {
    if (!knownProfileKeys.has(key)) return shapeError(`unknown key "${key}" in profile "${id}"`, `${at}.${key}`)
  }
  if (p.description !== undefined && typeof p.description !== "string")
    return shapeError(`"${at}.description" must be a string`, `${at}.description`)
  if (p.extends !== undefined && typeof p.extends !== "string")
    return shapeError(`"${at}.extends" must be a string`, `${at}.extends`)
  if (p.workspace_roots !== undefined) {
    const error = validateWorkspaceRoots(at, p.workspace_roots)
    if (error) return error
  }
  if (p.network !== undefined) {
    const error = validateNetwork(p.network, `${at}.network`)
    if (error) return error
  }
  if (p.filesystem !== undefined) {
    const error = validateFilesystemField(at, p.filesystem)
    if (error) return error
  }
  if (p.process !== undefined) return validateProcessField(at, p.process)
}

function validateProcessField(at: string, value: unknown): SandboxConfigError | undefined {
  if (typeof value !== "object" || value === null) return shapeError(`"${at}.process" must be an object`, `${at}.process`)
  const proc = value as Record<string, unknown>
  for (const key of Object.keys(proc)) {
    if (key !== "deny_exec") return shapeError(`unknown key "${key}" in "${at}.process"`, `${at}.process.${key}`)
  }
  if (!Array.isArray(proc.deny_exec) || !proc.deny_exec.every((v) => typeof v === "string"))
    return shapeError(`"${at}.process.deny_exec" must be an array of strings`, `${at}.process.deny_exec`)
}

function validateWorkspaceRoots(at: string, value: unknown): SandboxConfigError | undefined {
  if (!Array.isArray(value) || !value.every((v) => typeof v === "string"))
    return shapeError(`"${at}.workspace_roots" must be an array of strings`, `${at}.workspace_roots`)
}

function validateFilesystemField(at: string, value: unknown): SandboxConfigError | undefined {
  if (typeof value !== "object" || value === null) return shapeError(`"${at}.filesystem" must be an object`, `${at}.filesystem`)
  // Entry keys are user-supplied paths, so the message names the field only.
  for (const v of Object.values(value as Record<string, unknown>)) {
    if (v !== "read" && v !== "write" && v !== "deny")
      return shapeError(`"${at}.filesystem" values must be "read", "write", or "deny"`, `${at}.filesystem`)
  }
}

// ─── Built-in Profile IDs ────────────────────────────────────
// §3.3.2: read-only, workspace, full-access

export const BUILTIN_PROFILE_IDS = ["read-only", "workspace", "full-access"] as const
export type BuiltinProfileId = (typeof BUILTIN_PROFILE_IDS)[number]

export function isBuiltinProfile(id: string): id is BuiltinProfileId {
  return (BUILTIN_PROFILE_IDS as readonly string[]).includes(id)
}

// ─── Built-in Profile Equivalent Definitions ────────────────
// §3.3.2

export const BUILTIN_PROFILES: Record<BuiltinProfileId, ProfileDefinition> = {
  "read-only": {
    filesystem: { ":root": "read" },
    network: { enabled: false },
  },
  workspace: {
    filesystem: {
      ":root": "read",
      ":workspace_roots": "write",
      ":slash_tmp": "write",
      ":tmpdir": "write",
      ":workspace_roots/.git": "read",
      ":workspace_roots/.agents": "read",
      ":workspace_roots/.bitfun": "read",
      ":workspace_roots/.codex": "read",
    },
    network: { enabled: false },
  },
  "full-access": {
    network: { enabled: true },
  },
}

// ─── Validation Error ───────────────────────────────────────
// §3.4.2: config_invalid

export class SandboxConfigError extends Schema.TaggedErrorClass<SandboxConfigError>()(
  "ConfigV2.Sandbox.SandboxConfigError",
  {
    rule: Schema.String,
    message: Schema.String,
    path: Schema.String.pipe(Schema.optional),
  },
) {
  override toString() {
    return `[config_invalid] ${this.rule}: ${this.message}${this.path ? ` (at ${this.path})` : ""}`
  }
}

// ─── Resolved Profile Context ──────────────────────────────
// The resolved profile after merge + flatten + selection + materialization

export const ResolvedProfile = Schema.Struct({
  profile_id: Schema.String,
  filesystem: Schema.Record(Schema.String, AccessMode),
  network_enabled: Schema.Boolean,
  workspace_roots: Schema.Array(Schema.String),
  process: ProcessOverride.pipe(Schema.optional),
  is_implicit: Schema.Boolean,
  source_layer: Schema.String,
}).annotate({
  identifier: "ConfigV2.Sandbox.ResolvedProfile",
  description: "Effective profile after merge, flatten, selection, and constraint check",
})
export type ResolvedProfile = typeof ResolvedProfile.Type

// ─── Mutable profile definition (for merge operations) ─────
// Schema types are readonly; use a mutable type for internal merge logic

export type MutableProfileDefinition = {
  description?: string
  extends?: string
  workspace_roots?: string[]
  filesystem?: Record<string, AccessMode>
  network?: NetworkOverride
  process?: ProcessOverride
}
