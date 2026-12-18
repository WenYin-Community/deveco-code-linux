import { existsSync, readFileSync } from 'node:fs'
import { homedir } from 'node:os'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'

const SCHEMA_PATH = fileURLToPath(new URL('../references/adaptation-matrix.schema.json', import.meta.url))
const CORE_SKILLS = Object.freeze([
  'hmos-multidevice-scenario-entry',
  'hmos-multidevice-screen-window-size',
])

// Every generated page is expected to run on all five supported families; the
// scope no longer asks the user to pick one. `foldable` (generic) is deliberately
// absent: the default names all three concrete foldable subtypes, and listing the
// generic value beside them would project two targets onto the same form factor.
export const DEFAULT_TARGETS = Object.freeze([
  'bar',
  'foldable-bifold',
  'foldable-trifold',
  'foldable-widefold',
  'tablet',
])

const SUPPORTED_SCHEMA_KEYS = new Set([
  '$schema', '$id', '$defs', '$ref', 'title', 'type', 'properties', 'required',
  'additionalProperties', 'items', 'minItems', 'maxItems', 'uniqueItems',
  'minLength', 'pattern', 'minimum', 'maximum', 'minProperties', 'maxProperties',
  'enum', 'const', 'default', 'allOf', 'anyOf', 'oneOf', 'not', 'if', 'then', 'else',
])

function isObject(value) {
  return value !== null && typeof value === 'object' && !Array.isArray(value)
}

function hasOwn(value, key) {
  return Object.prototype.hasOwnProperty.call(value, key)
}

function canonical(value) {
  if (Array.isArray(value)) return `[${value.map(canonical).join(',')}]`
  if (isObject(value)) {
    return `{${Object.keys(value).sort().map((key) => `${JSON.stringify(key)}:${canonical(value[key])}`).join(',')}}`
  }
  return JSON.stringify(value)
}

function deepEqual(left, right) {
  return canonical(left) === canonical(right)
}

function deepFreeze(value) {
  if (!value || typeof value !== 'object' || Object.isFrozen(value)) return value
  for (const child of Object.values(value)) deepFreeze(child)
  return Object.freeze(value)
}

function clone(value) {
  return structuredClone(value)
}

function childPath(path, key) {
  return /^[A-Za-z_$][A-Za-z0-9_$]*$/.test(key) ? `${path}.${key}` : `${path}[${JSON.stringify(key)}]`
}

function assertSupportedSchema(schema) {
  if (typeof schema === 'boolean') return
  if (!isObject(schema)) throw new TypeError('schema nodes must be objects or booleans')
  for (const key of Object.keys(schema)) {
    if (!SUPPORTED_SCHEMA_KEYS.has(key)) throw new TypeError(`unsupported JSON Schema keyword: ${key}`)
  }
  for (const key of ['$defs', 'properties']) {
    for (const child of Object.values(schema[key] ?? {})) assertSupportedSchema(child)
  }
  for (const key of ['items', 'additionalProperties', 'not', 'if', 'then', 'else']) {
    if (schema[key] !== undefined) assertSupportedSchema(schema[key])
  }
  for (const key of ['allOf', 'anyOf', 'oneOf']) {
    for (const child of schema[key] ?? []) assertSupportedSchema(child)
  }
}

function resolveRef(rootSchema, ref) {
  if (typeof ref !== 'string' || !ref.startsWith('#/')) throw new TypeError(`only local JSON Pointer refs are supported: ${ref}`)
  return ref.slice(2).split('/').reduce((node, token) => {
    const key = token.replaceAll('~1', '/').replaceAll('~0', '~')
    if (!isObject(node) || !hasOwn(node, key)) throw new TypeError(`unresolvable schema ref: ${ref}`)
    return node[key]
  }, rootSchema)
}

function matchesType(value, type) {
  if (type === 'object') return isObject(value)
  if (type === 'array') return Array.isArray(value)
  if (type === 'string') return typeof value === 'string'
  if (type === 'boolean') return typeof value === 'boolean'
  if (type === 'null') return value === null
  if (type === 'number') return typeof value === 'number' && Number.isFinite(value)
  if (type === 'integer') return Number.isInteger(value)
  throw new TypeError(`unsupported schema type: ${type}`)
}

function collectSchemaIssues(value, schema, rootSchema, path, issues) {
  if (schema === true) return issues
  if (schema === false) {
    issues.push(`${path} is disallowed by schema`)
    return issues
  }
  if (schema.$ref !== undefined) {
    return collectSchemaIssues(value, resolveRef(rootSchema, schema.$ref), rootSchema, path, issues)
  }
  if (schema.type !== undefined) {
    const types = Array.isArray(schema.type) ? schema.type : [schema.type]
    if (!types.some((type) => matchesType(value, type))) {
      issues.push(`${path} must be ${types.join(' or ')}`)
      return issues
    }
  }
  if (schema.const !== undefined && !deepEqual(value, schema.const)) {
    issues.push(`${path} must equal ${JSON.stringify(schema.const)}`)
  }
  if (schema.enum !== undefined && !schema.enum.some((candidate) => deepEqual(value, candidate))) {
    issues.push(`${path} must be one of ${schema.enum.map((item) => JSON.stringify(item)).join(', ')}`)
  }
  if (typeof value === 'string') {
    if (schema.minLength !== undefined && value.length < schema.minLength) {
      issues.push(`${path} must have length >= ${schema.minLength}`)
    }
    if (schema.pattern !== undefined && !new RegExp(schema.pattern).test(value)) {
      issues.push(`${path} must match ${schema.pattern}`)
    }
  }
  if (typeof value === 'number') {
    if (schema.minimum !== undefined && value < schema.minimum) issues.push(`${path} must be >= ${schema.minimum}`)
    if (schema.maximum !== undefined && value > schema.maximum) issues.push(`${path} must be <= ${schema.maximum}`)
  }
  if (Array.isArray(value)) {
    if (schema.minItems !== undefined && value.length < schema.minItems) {
      issues.push(`${path} must contain at least ${schema.minItems} items`)
    }
    if (schema.maxItems !== undefined && value.length > schema.maxItems) {
      issues.push(`${path} must contain at most ${schema.maxItems} items`)
    }
    if (schema.uniqueItems === true) {
      const seen = new Map()
      for (const [index, item] of value.entries()) {
        const key = canonical(item)
        if (seen.has(key)) {
          issues.push(`${path}[${index}] duplicates item at index ${seen.get(key)}`)
        } else {
          seen.set(key, index)
        }
      }
    }
    if (schema.items !== undefined) {
      for (const [index, item] of value.entries()) {
        collectSchemaIssues(item, schema.items, rootSchema, `${path}[${index}]`, issues)
      }
    }
  }
  if (isObject(value)) {
    if (schema.minProperties !== undefined && Object.keys(value).length < schema.minProperties) {
      issues.push(`${path} must contain at least ${schema.minProperties} properties`)
    }
    if (schema.maxProperties !== undefined && Object.keys(value).length > schema.maxProperties) {
      issues.push(`${path} must contain at most ${schema.maxProperties} properties`)
    }
    for (const key of schema.required ?? []) {
      if (!hasOwn(value, key)) issues.push(`${childPath(path, key)} is required`)
    }
    const properties = schema.properties ?? {}
    for (const [key, child] of Object.entries(value)) {
      if (hasOwn(properties, key)) {
        collectSchemaIssues(child, properties[key], rootSchema, childPath(path, key), issues)
        continue
      }
      if (schema.additionalProperties === false) {
        issues.push(`${childPath(path, key)} is not an allowed property`)
      } else if (isObject(schema.additionalProperties) || typeof schema.additionalProperties === 'boolean') {
        collectSchemaIssues(child, schema.additionalProperties, rootSchema, childPath(path, key), issues)
      }
    }
  }
  for (const part of schema.allOf ?? []) collectSchemaIssues(value, part, rootSchema, path, issues)
  if (schema.anyOf !== undefined && !schema.anyOf.some((part) => collectSchemaIssues(value, part, rootSchema, path, []).length === 0)) {
    issues.push(`${path} must match at least one anyOf schema`)
  }
  if (schema.oneOf !== undefined) {
    const matches = schema.oneOf.filter((part) => collectSchemaIssues(value, part, rootSchema, path, []).length === 0).length
    if (matches !== 1) issues.push(`${path} must match exactly one oneOf schema, matched ${matches}`)
  }
  if (schema.not !== undefined && collectSchemaIssues(value, schema.not, rootSchema, path, []).length === 0) {
    issues.push(`${path} must not match the disallowed schema`)
  }
  if (schema.if !== undefined) {
    const branch = collectSchemaIssues(value, schema.if, rootSchema, path, []).length === 0 ? schema.then : schema.else
    if (branch !== undefined) collectSchemaIssues(value, branch, rootSchema, path, issues)
  }
  return issues
}

export function loadAdaptationSchema() {
  const schema = JSON.parse(readFileSync(SCHEMA_PATH, 'utf8'))
  assertSupportedSchema(schema)
  return schema
}

const ADAPTATION_SCHEMA = loadAdaptationSchema()

export function validateAgainstSchema(value, schema, options = {}) {
  const rootSchema = options.rootSchema ?? schema
  assertSupportedSchema(rootSchema)
  return [...new Set(collectSchemaIssues(value, schema, rootSchema, options.path ?? '$', []))]
}

export function validateAdaptationMatrix(matrix) {
  return validateAgainstSchema(matrix, ADAPTATION_SCHEMA)
}

export function collectDeviceScopeIssues(deviceScope, options = {}) {
  const schema = options.allowMissingPreflight
    ? {
        ...ADAPTATION_SCHEMA.$defs.deviceScope,
        allOf: ADAPTATION_SCHEMA.$defs.deviceScope.allOf.filter((rule) => !rule.then?.required?.includes('dependencyPreflight')),
      }
    : ADAPTATION_SCHEMA.$defs.deviceScope
  const issues = validateAgainstSchema(deviceScope, schema, {
    rootSchema: ADAPTATION_SCHEMA,
    path: '$.deviceScope',
  })
  if (options.preCheckCompleted === true && deviceScope?.clarificationStatus === 'pending') {
    issues.push('$.deviceScope.clarificationStatus must not be pending when preCheckCompleted=true')
  }
  const preflight = deviceScope?.dependencyPreflight
  if (preflight) {
    if (preflight.status === 'core-missing' && preflight.coreMissing.length === 0) {
      issues.push('$.deviceScope.dependencyPreflight.coreMissing must not be empty when status=core-missing')
    }
    if (preflight.status === 'core-missing' && deviceScope.adaptationMode !== 'disabled' && deviceScope.clarificationStatus !== 'pending') {
      issues.push('$.deviceScope.clarificationStatus must be pending when dependencyPreflight=core-missing and no 响应式基线 choice was made')
    }
    if (preflight.status === 'core-ok') {
      if (preflight.coreMissing.length > 0) issues.push('$.deviceScope.dependencyPreflight.coreMissing must be empty when status=core-ok')
    }
    for (const name of preflight.versionsUnread ?? []) {
      if (!CORE_SKILLS.includes(name)) issues.push(`$.deviceScope.dependencyPreflight.versionsUnread must only list core skills, got ${name}`)
      if (preflight.coreMissing.includes(name)) issues.push(`$.deviceScope.dependencyPreflight.versionsUnread must not include missing core skill ${name}`)
      if (typeof preflight.versions?.[name] === 'string') issues.push(`$.deviceScope.dependencyPreflight.versionsUnread must not include ${name} with a readable version`)
    }
    if (preflight.status === 'not-checked' && options.preCheckCompleted === true && enabledByTruthTable(deviceScope)) {
      issues.push('$.deviceScope.dependencyPreflight.status must be core-ok or core-missing when 多设备适配 is enabled and the pre-check is complete')
    }
    for (const name of preflight.conditionalMissing) {
      if (CORE_SKILLS.includes(name)) issues.push(`$.deviceScope.dependencyPreflight.conditionalMissing must not include core skill ${name}`)
    }
  }
  if (
    deviceScope?.clarificationStatus === 'pending' &&
    deviceScope.adaptationMode !== 'disabled' &&
    typeof deviceScope.question !== 'string'
  ) {
    issues.push('$.deviceScope.question is required while the dependency decision is pending')
  }
  return [...new Set(issues)]
}

export function collectRequirementDeviceScopeIssues(clarification) {
  if (!isObject(clarification) || !hasOwn(clarification, 'deviceScope')) return []
  return collectDeviceScopeIssues(clarification.deviceScope, {
    preCheckCompleted: clarification.preCheckCompleted,
  }).map((issue) => `stage 1 requirement clarification ${issue.replace(/^\$\.deviceScope/, 'deviceScope')}`)
}

export function assertDeviceScope(deviceScope, options = {}) {
  const issues = collectDeviceScopeIssues(deviceScope, options)
  if (issues.length > 0) throw new TypeError(issues.join('; '))
  return deviceScope
}

// Only fields that declare a schema default belong in the default scope. The
// question/dependency fields have no default, so cloning them would inject
// explicit `undefined` values that the schema then rejects.
const defaultScope = Object.fromEntries(
  Object.entries(ADAPTATION_SCHEMA.$defs.deviceScope.properties)
    .filter(([, property]) => hasOwn(property, 'default'))
    .map(([key, property]) => [key, clone(property.default)]),
)

export const DEFAULT_DEVICE_SCOPE = deepFreeze(defaultScope)

export function createDefaultDeviceScope() {
  return { ...clone(DEFAULT_DEVICE_SCOPE), dependencyPreflight: emptyDependencyPreflight() }
}

function inputRecord(value, label) {
  if (value === undefined || value === null) return {}
  if (!isObject(value)) throw new TypeError(`${label} must be an object`)
  return value
}

function inputArray(value, label) {
  if (value === undefined) return undefined
  if (!Array.isArray(value)) throw new TypeError(`${label} must be an array`)
  return value
}

const SUPPORTED_TARGETS = new Set(['bar', 'tablet', 'foldable', 'foldable-bifold', 'foldable-trifold', 'foldable-widefold'])

// HarmonyOS manifests say "phone"; this workflow's enum says "bar".
function canonicalTarget(target) {
  return target === 'phone' ? 'bar' : target
}

function splitSupportedTargets(list) {
  return {
    kept: unique(list.map(canonicalTarget).filter((target) => SUPPORTED_TARGETS.has(target))),
    dropped: unique(list.filter((target) => !SUPPORTED_TARGETS.has(canonicalTarget(target)))),
  }
}

function sameMembers(left, right) {
  return canonical([...left].sort()) === canonical([...right].sort())
}

function unique(values) {
  return [...new Set(values)]
}

function defaultOverride(reason, fallback) {
  return typeof reason === 'string' && reason.length > 0 ? reason : fallback
}

function resumePendingScope(previous) {
  assertDeviceScope(previous)
  const coreMissing = previous.dependencyPreflight?.status === 'core-missing'
  return {
    deviceScope: clone(previous),
    needsClarification: true,
    needsDependencyDecision: coreMissing,
    resumePending: true,
    question: previous.question ?? '',
  }
}

// The device scope is no longer a question. A new run targets every supported
// family unless the user states otherwise in the request; `manifest` is
// deliberately not a source, because DevEco templates declare
// `deviceTypes: ["phone"]` by default and would silently narrow every real
// project back to bar.
function buildDeviceScopeIntent(input = {}) {
  const user = inputRecord(input.user, 'user')
  const preference = input.preference === undefined ? undefined : inputRecord(input.preference, 'preference')
  if (user.clarificationStatus !== undefined && user.clarificationStatus !== 'answered') {
    throw new TypeError('user.clarificationStatus must be answered when provided')
  }
  const rawUserTargets = inputArray(user.targets, 'user.targets')
  if (rawUserTargets?.length === 0) {
    throw new TypeError('user.targets must not be empty when explicitly provided; omit it to keep the default set')
  }
  // HarmonyOS manifests say "phone" and may mention families this workflow does
  // not cover. Unsupported values are dropped with a recorded reason instead of
  // failing the run on a schema path.
  const userSplit = rawUserTargets === undefined ? null : splitSupportedTargets(rawUserTargets)
  // Writing the default five back is not a request: stage 1 tells the agent to
  // record exactly those when the user said nothing, so an identical list must
  // keep scopeSource=default and must not defeat the project-level skip memory.
  const declaresRange = userSplit !== null && userSplit.kept.length > 0 && !sameMembers(userSplit.kept, DEFAULT_TARGETS)
  const declaredTargets = declaresRange ? userSplit.kept : undefined
  const droppedTargets = unique(userSplit?.dropped ?? [])
  // A project-level "skip" is remembered, but only while the user says nothing
  // about the range; any explicit request in this run overrides it.
  const preferenceDisabled =
    preference?.adaptationMode === 'disabled' &&
    !declaresRange &&
    !hasOwn(user, 'adaptationMode') &&
    !hasOwn(user, 'requestedScenes') &&
    !hasOwn(user, 'windowStates')
  const disabled = user.adaptationMode === 'disabled' || preferenceDisabled
  // A settled previous scope is deliberately not merged here: resolveDeviceScope
  // resumes a pending scope before reaching this function, and every other run
  // recomputes the range from this request plus the project preference.
  const requestedScenes = clone(
    hasOwn(user, 'requestedScenes') ? inputArray(user.requestedScenes, 'user.requestedScenes') : [],
  )
  const windowStates = clone(
    hasOwn(user, 'windowStates') ? inputArray(user.windowStates, 'user.windowStates') : [],
  )
  const targets = clone(declaredTargets ?? DEFAULT_TARGETS)
  const scopeSource = declaredTargets !== undefined ? 'user' : 'default'
  const barOnlyScope =
    sameMembers(targets, ['bar']) &&
    requestedScenes.length === 0 &&
    windowStates.length === 0
  const adaptationMode = disabled ? 'disabled' : (user.adaptationMode ?? 'auto')
  let overrideReason = typeof user.overrideReason === 'string' ? user.overrideReason : ''
  if (adaptationMode === 'disabled') {
    overrideReason = defaultOverride(
      overrideReason,
      preferenceDisabled
        ? '项目已记住“仅响应式布局”的选择（改 .deveco/multidevice-preference.json，或删除该文件恢复默认）'
        : '当前用户明确禁用多设备适配，覆盖默认的多形态目标',
    )
  } else if (barOnlyScope && adaptationMode === 'auto') {
    overrideReason = defaultOverride(overrideReason, '用户明确仅直板机，覆盖默认的多形态目标')
  }
  if (droppedTargets.length > 0) {
    const note = `已忽略不在覆盖范围的形态：${droppedTargets.join('、')}`
    overrideReason = overrideReason.length > 0 ? `${overrideReason}；${note}` : note
  }
  const userHasEvidence = Object.keys(user).some((key) => key !== 'clarificationStatus')
  const sourceRefs = unique([
    ...(preferenceDisabled ? ['project://.deveco/multidevice-preference.json'] : []),
    ...(userHasEvidence && !Array.isArray(user.sourceRefs) ? ['prompt://current'] : []),
    ...(Array.isArray(user.sourceRefs) ? user.sourceRefs : []),
  ])
  const deviceScope = {
    targets,
    scopeSource,
    baselineForm: user.baselineForm ?? DEFAULT_DEVICE_SCOPE.baselineForm,
    adaptationMode,
    requestedScenes,
    windowStates,
    sourceRefs,
    overrideReason,
    clarificationStatus: 'not-needed',
  }
  if (typeof user.customRequirements === 'string' && user.customRequirements.trim().length > 0) {
    deviceScope.customRequirements = user.customRequirements.trim()
    deviceScope.customRequirementsSource = 'user'
  }
  assertDeviceScope(deviceScope, { allowMissingPreflight: true })
  return deviceScope
}

const CONDITIONAL_SKILLS = Object.freeze([
  'hmos-multidevice-fold-state',
  'hmos-multidevice-avoid-areas',
  'hmos-multidevice-interaction-methods',
  'hmos-multidevice-natural-orientation',
  'hmos-multidevice-hardware-access',
])

function emptyDependencyPreflight() {
  return {
    status: 'not-checked',
    coreSource: 'none',
    roots: [],
    coreMissing: [],
    conditionalMissing: [],
    versions: {},
    versionsUnread: [],
  }
}

const ALL_SKILLS = Object.freeze([...CORE_SKILLS, ...CONDITIONAL_SKILLS])
const SKILL_ROOT_LABELS = Object.freeze(['home-agents', 'project-agents', 'project-deveco', 'config-path', 'custom'])

function normalizeSkillRoots(skillRoots) {
  const home = { path: join(homedir(), '.agents', 'skills'), label: 'home-agents' }
  // Probed roots are exactly what the caller names; only an omitted list falls
  // back to the host's default agents directory. Explicit `[]` means "session
  // list only", which keeps tests and CI independent of the machine.
  if (skillRoots === undefined) return [home]
  if (!Array.isArray(skillRoots)) throw new TypeError('skillRoots must be an array')
  const roots = []
  for (const item of skillRoots) {
    if (typeof item === 'string' && item.length > 0) {
      roots.push({ path: item, label: item === home.path ? 'home-agents' : 'custom' })
      continue
    }
    if (isObject(item) && typeof item.path === 'string' && item.path.length > 0) {
      if (item.label !== undefined && !SKILL_ROOT_LABELS.includes(item.label)) {
        throw new TypeError(`skillRoots label must be one of ${SKILL_ROOT_LABELS.join(', ')}`)
      }
      roots.push({ path: item.path, label: item.label ?? 'custom' })
      continue
    }
    throw new TypeError('skillRoots items must be a path string or {path, label}')
  }
  return roots.filter((root, index) => roots.findIndex((candidate) => candidate.path === root.path) === index)
}

// Presence decides the verdict. The session skill list carries name, description
// and location only, so a missing `metadata.version` says nothing about whether
// the package is installed; treating an unreadable version as a missing package
// reports every correctly installed machine as core-missing.
//
// A package installed during this run is not visible to the running session, but
// the workflow reads SKILL.md by path, so resolving the package from the install
// root is enough: installing no longer forces a restart.
export function inspectSkillPackages(input = {}) {
  const skills = Array.isArray(input.availableSkills) ? input.availableSkills : []
  const roots = normalizeSkillRoots(input.skillRoots)
  const listNames = new Map()
  for (const skill of skills) {
    if (typeof skill?.name === 'string' && skill.name.length > 0) listNames.set(skill.name, skill)
  }
  const found = new Map()
  for (const name of ALL_SKILLS) {
    if (listNames.has(name)) found.set(name, { source: 'session-list' })
  }
  const usedRoots = new Set()
  for (const root of roots) {
    for (const name of ALL_SKILLS) {
      if (found.has(name)) continue
      if (!existsSync(join(root.path, name, 'SKILL.md'))) continue
      found.set(name, { source: 'direct-path', root: root.label })
      usedRoots.add(root.label)
    }
  }
  const coreMissing = CORE_SKILLS.filter((name) => !found.has(name))
  const conditionalMissing = CONDITIONAL_SKILLS.filter((name) => !found.has(name))
  // Every scenario package present while a core package is missing is not a
  // plausible install; the caller almost certainly probed a filtered subset. Fail
  // loudly instead of asking the user to install what is there.
  if (found.size > 0 && coreMissing.length > 0 && conditionalMissing.length === 0) {
    throw new TypeError(
      'skill packages are contradictory: every conditional package is present but a core package is missing; re-probe with the complete list and install roots',
    )
  }
  const versionOf = (name) => {
    const version = listNames.get(name)?.metadata?.version ?? listNames.get(name)?.version
    return typeof version === 'string' && version.length > 0 ? version : null
  }
  const coreSource = coreMissing.length > 0
    ? 'none'
    : CORE_SKILLS.every((name) => found.get(name).source === 'session-list')
      ? 'session-list'
      : 'direct-path'
  return {
    status: coreMissing.length > 0 ? 'core-missing' : 'core-ok',
    coreSource,
    roots: [...usedRoots],
    coreMissing,
    conditionalMissing,
    versions: Object.fromEntries(CORE_SKILLS.filter((name) => versionOf(name) !== null).map((name) => [name, versionOf(name)])),
    versionsUnread: CORE_SKILLS.filter((name) => found.has(name) && versionOf(name) === null),
  }
}

// List-only entry point for callers that do not resolve install roots.
export function inspectAvailableSkills(availableSkills) {
  return inspectSkillPackages({ availableSkills })
}

const TARGET_LABELS = Object.freeze({
  bar: '手机（直板）',
  tablet: '平板',
  foldable: '折叠屏',
  'foldable-bifold': '双折叠屏',
  'foldable-trifold': '三折叠屏',
  'foldable-widefold': '阔折叠屏',
})
const SCENE_LABELS = Object.freeze({
  fold: '折展',
  avoid: '避让',
  interaction: '键鼠交互',
  orientation: '屏幕方向',
  hardware: '硬件能力',
  validation: '多形态验证',
})
const WINDOW_LABELS = Object.freeze({
  portrait: '竖屏',
  landscape: '横屏',
  'split-screen': '分屏',
  'free-window': '自由窗口',
  folded: '折叠态',
  'half-folded': '半折叠态',
  expanded: '展开态',
  'triple-screen': '三屏态',
})

// ---------------------------------------------------------------------------
// 设计基线 (design baseline)
//
// The design source carries a form factor the scope answer cannot express: a
// 600vp artboard is not a bar phone. These helpers only name what the canvas
// looks like. They never derive tiers or breakpoint tables, and they never guess
// a foldable subtype the user did not state.
// ---------------------------------------------------------------------------

export const BASELINE_UNITS = Object.freeze(['vp', 'design-px'])

export const BASELINE_FAMILIES = Object.freeze([
  'bar',
  'tablet',
  'foldable',
  'foldable-bifold',
  'foldable-trifold',
  'foldable-widefold',
])
export const BASELINE_CONFIDENCE = Object.freeze(['high', 'medium', 'low'])
const FOLDABLE_FAMILIES = Object.freeze(['foldable', 'foldable-bifold', 'foldable-trifold', 'foldable-widefold'])

// Ranges come from the skill's existing breakpoints (sm < 600, md 600-840,
// lg 840-1440, xl >= 1440). No new thresholds are introduced here.
const BASELINE_CANDIDATE_RANGES = Object.freeze([
  { below: 600, candidates: ['bar'], confidence: 'high', range: 'sm' },
  { below: 840, candidates: ['foldable', 'tablet'], confidence: 'medium', range: 'md' },
  { below: 1440, candidates: ['tablet', 'foldable-trifold'], confidence: 'medium', range: 'lg' },
  { below: Infinity, candidates: ['tablet'], confidence: 'low', range: 'xl' },
])

// A design-px canvas is the same drawing at a higher bitmap scale: every vp
// threshold in this workflow is about the logical canvas, so convert once here.
// design-px without a positive scale is an unreadable canvas, not a 1x one.
export function logicalCanvasVp(canvas) {
  const width = Number(canvas?.width)
  const height = Number(canvas?.height)
  if (!Number.isFinite(width) || width <= 0 || !Number.isFinite(height) || height <= 0) return null
  if (canvas.unit !== 'design-px') return { width, height }
  const scale = Number(canvas.scale)
  if (!Number.isFinite(scale) || scale <= 0) return null
  return { width: width / scale, height: height / scale }
}

export function inferBaselineCandidates(canvasWidth) {
  const width = Number(canvasWidth)
  if (!Number.isFinite(width) || width <= 0) {
    return {
      candidates: ['bar'],
      confidence: 'low',
      range: 'unknown',
      reason: 'canvas width is unreadable; fall back to the bar baseline',
    }
  }
  const hit = BASELINE_CANDIDATE_RANGES.find((entry) => width < entry.below)
  return {
    candidates: [...hit.candidates],
    confidence: hit.confidence,
    range: hit.range,
    reason: `canvas width ${width}vp falls in the ${hit.range} breakpoint range`,
  }
}

export function deriveBaselineForm({ family, canvas } = {}) {
  // Thresholds and the aspect ratio are logical-vp relations. A uniform scale
  // leaves the ratio unchanged, but converting both axes keeps one source of truth.
  const logical = logicalCanvasVp(canvas)
  const readable = logical !== null
  const ratio = readable ? logical.width / logical.height : null
  const width = readable ? logical.width : 0
  const height = readable ? logical.height : 0
  if (family !== 'bar' && family !== 'tablet' && !FOLDABLE_FAMILIES.includes(family)) {
    return {
      family: 'bar',
      windowState: 'portrait',
      value: 'bar.portrait',
      confidence: 'low',
      reason: 'unknown device family; keep the bar portrait baseline',
    }
  }
  if (!readable) {
    const windowState = family === 'bar' || family === 'tablet' ? 'portrait' : 'expanded'
    return { family, windowState, value: `${family}.${windowState}`, confidence: 'low', reason: 'canvas size is unreadable' }
  }
  if (FOLDABLE_FAMILIES.includes(family)) {
    if (family === 'foldable-trifold') {
      if (ratio >= 1.8) return { family, windowState: 'triple-screen', value: `${family}.triple-screen`, confidence: 'high', reason: 'wide foldable canvas spanning three panes' }
      if (width >= 600) return { family, windowState: 'expanded', value: `${family}.expanded`, confidence: 'medium', reason: 'unfolded foldable canvas' }
      return { family, windowState: 'folded', value: `${family}.folded`, confidence: 'medium', reason: 'narrow foldable canvas' }
    }
    if (width < 600 && height / width > 1.5) {
      return { family, windowState: 'folded', value: `${family}.folded`, confidence: 'high', reason: 'narrow tall canvas matches the folded state' }
    }
    const confidence = width >= 600 || ratio >= 0.8 ? 'medium' : 'low'
    return { family, windowState: 'expanded', value: `${family}.expanded`, confidence, reason: 'canvas is too wide for a folded state' }
  }
  const windowState = height / width >= 1.15 ? 'portrait' : 'landscape'
  return { family, windowState, value: `${family}.${windowState}`, confidence: 'high', reason: `canvas aspect ratio selects ${windowState}` }
}

// What the design evidence says about the baseline, given what the user declared.
// A foldable stay foldable even on a 360vp canvas: that canvas is the folded state,
// not a bar phone.
// Targets state where the page must run, not what the artboard draws. A 375vp
// draft stays a bar-phone baseline even when the user asks for foldable support;
// targets only break ties when the canvas itself is ambiguous (600-840 can be a
// foldable or a small tablet).
export function resolveObservedBaseline({ targets, canvas } = {}) {
  const declared = (targets ?? []).filter((target) => typeof target === 'string' && target !== 'bar')
  const candidates = inferBaselineCandidates(logicalCanvasVp(canvas)?.width).candidates
  const hint = declared.find(
    (target) => candidates.includes(target) || (FOLDABLE_FAMILIES.includes(target) && candidates.includes('foldable'))
  )
  const family = hint ?? candidates[0]
  return {
    ...deriveBaselineForm({ family, canvas }),
    candidates,
    outOfCandidates: declared.length > 0 && hint === undefined,
  }
}

// A run whose canvas contradicts the recorded scope is not an error: the trap this
// artifact exists to surface is a wide artboard silently recorded as a bar phone.
// Record it here instead of failing the stage.
// The contradiction worth recording is a wide artboard whose form nobody
// declared: the derived baseline says foldable/tablet, the scope says nothing.
// A phone-width draft asked to run on foldable is normal — the target is a goal,
// the baseline is what was drawn.
export function describeDesignBaselineConflict({ targets, canvas, declaredBaseline } = {}) {
  // The 600vp condition is about the logical canvas, so a 750px 2x draft is a
  // 375vp bar-phone artboard and must not be reported as a conflict.
  const width = logicalCanvasVp(canvas)?.width
  if (!Number.isFinite(width) || width < 600) return null
  const observed = resolveObservedBaseline({ targets, canvas })
  if (observed.family === 'bar') return null
  const hasTargetFamily = (targets ?? []).some((target) => target !== 'bar' && typeof target === 'string')
  if (hasTargetFamily && !observed.outOfCandidates) return null
  const range = inferBaselineCandidates(width).range
  return {
    kind: 'scope-vs-canvas',
    deviceScopeBaseline: declaredBaseline ?? 'bar.portrait',
    observedBaseline: observed.value,
    summary: hasTargetFamily
      ? `声明的形态与画板候选 ${observed.candidates.join('/')} 不一致；基线按画板推导为 ${observed.value}`
      : `画板逻辑宽 ${width}vp 落在 ${range} 断点区间，候选为 ${observed.candidates.join('/')}，但本次范围没有声明形态；基线按画板推导为 ${observed.value}，请确认是否符合预期`,
  }
}

// User-facing text uses product vocabulary: never surface skill package ids,
// schema field names or internal artifact names as something the user must judge.
function humanList(values, labels, empty = '未声明') {
  if (!Array.isArray(values) || values.length === 0) return empty
  return values.map((value) => labels[value] ?? value).join('、')
}

const DEPENDENCY_CHOICES = Object.freeze(['manual', 'agent', 'skip'])

// Every user-facing string lives in references/multidevice-prompts.json so an
// asker can read the exact text without parsing this module.
const PROMPTS = JSON.parse(
  readFileSync(fileURLToPath(new URL('../references/multidevice-prompts.json', import.meta.url)), 'utf8'),
)
const DEPENDENCY_INSTALL_GUIDANCE = PROMPTS.installGuidance

// One frozen question: the device range is no longer asked, only how to obtain
// the packages when they are missing. Askers render this template verbatim;
// runtime facts belong in `details`.
export const DEVICE_SCOPE_DEPENDENCY_TEMPLATE = deepFreeze(PROMPTS.dependencyDecision)

const ORDINAL_MARKS = Object.freeze(['①', '②', '③', '④', '⑤'])

const DEPENDENCY_STATES = Object.freeze(Object.keys(DEVICE_SCOPE_DEPENDENCY_TEMPLATE.states))

// Two honest states instead of one blanket "not detected": the packages are
// absent, or the authorized automatic install did not produce readable files.
function dependencyState(state) {
  if (state === undefined) return 'missing'
  if (!DEPENDENCY_STATES.includes(state)) {
    throw new TypeError(`dependency question state must be one of ${DEPENDENCY_STATES.join(', ')}`)
  }
  return state
}

function optionLines(options) {
  return options.map((option, index) => `${ORDINAL_MARKS[index]}「${option.label}」：${option.description}`).join('\n')
}

function dependencyQuestionText(state) {
  const template = DEVICE_SCOPE_DEPENDENCY_TEMPLATE
  return [template.question, template.states[dependencyState(state)], template.body].join('\n')
}

function dependencyQuestionBody(state) {
  const template = DEVICE_SCOPE_DEPENDENCY_TEMPLATE
  return [dependencyQuestionText(state), optionLines(template.options), DEPENDENCY_INSTALL_GUIDANCE].join('\n')
}

// Structured form for the interactive question tool: fixed header, fixed
// question, fixed option labels, with runtime install instructions in details.
// `state` is `missing` (packages absent) or `installFailed` (the authorized
// automatic install did not produce seven readable packages).
export function getDependencyDecisionPrompt(state) {
  const template = DEVICE_SCOPE_DEPENDENCY_TEMPLATE
  return {
    header: template.header,
    question: dependencyQuestionText(state),
    options: template.options.map((option) => ({ label: option.label, description: option.description })),
    details: DEPENDENCY_INSTALL_GUIDANCE,
  }
}

function wantsAdaptation(deviceScope) {
  if (deviceScope.adaptationMode === 'disabled') return false
  if (deviceScope.adaptationMode === 'requested') return true
  if (deviceScope.requestedScenes.length > 0 || deviceScope.windowStates.length > 0) return true
  return deviceScope.targets.length > 1 || deviceScope.targets.some((target) => target !== 'bar')
}

function settledScope(deviceScope, extra = {}) {
  return {
    deviceScope,
    needsClarification: extra.needsClarification === true,
    needsDependencyDecision: extra.needsDependencyDecision === true,
    resumePending: extra.resumePending === true,
    question: extra.question ?? '',
    ...(extra.dependencyState === undefined ? {} : { dependencyState: extra.dependencyState }),
  }
}

// Resolve the package question, not the device range. `skip` is the only path
// that turns adaptation off; a successful install or an install root that
// already holds the packages both continue immediately, because the workflow
// reads SKILL.md by path instead of waiting for the session to rescan skills.
// The probe may throw when the installed set is self-contradictory (every
// conditional package present, a core package missing). That is a probe fact, not
// a reason to refuse a decision the user already made.
function safeSkillProbe(input) {
  try {
    return { preflight: inspectSkillPackages(input), note: '' }
  } catch {
    return { preflight: emptyDependencyPreflight(), note: '技能包状态自相矛盾（场景包齐全但缺少核心包）' }
  }
}

function settleDependency(scope, input, resumed) {
  const choice = input.dependencyChoice
  if (choice === 'agent') {
    // Authorization is per-run: it never persists to config and is re-asked next run.
    scope.installAuthorization = { mode: 'agent', scope: 'this-run' }
    if (input.installResult?.applied === true) {
      scope.installApplied = true
      scope.installPackages = Array.isArray(input.installResult.packages)
        ? unique(input.installResult.packages)
        : [...ALL_SKILLS]
    }
  }
  if (choice !== undefined) scope.dependencyChoice = choice
  if (choice === 'skip') {
    scope.adaptationMode = 'disabled'
    scope.overrideReason = defaultOverride(scope.overrideReason, '用户选择仅响应式布局，本次跳过形态适配')
    scope.clarificationStatus = 'answered'
    // The user gave up form adaptation, so the probe result no longer decides
    // anything; a contradictory package set must not block recording the choice.
    const probe = safeSkillProbe(input)
    if (probe.note.length > 0) {
      scope.overrideReason = `${scope.overrideReason}；${probe.note}，本次未做一致性校验`
    }
    scope.dependencyPreflight = probe.preflight
    return settledScope(scope)
  }
  const preflight = inspectSkillPackages(input)
  scope.dependencyPreflight = preflight
  if (preflight.status === 'core-ok') {
    scope.clarificationStatus = resumed ? 'answered' : 'not-needed'
    return settledScope(scope, { resumePending: false })
  }
  const state = choice === 'agent' && input.installResult?.failed === true ? 'installFailed' : 'missing'
  scope.clarificationStatus = 'pending'
  scope.question = dependencyQuestionBody(state)
  return settledScope(scope, {
    needsClarification: true,
    needsDependencyDecision: true,
    resumePending: resumed,
    question: scope.question,
    dependencyState: state,
  })
}

export function resolveDeviceScope(input = {}) {
  const previous = isObject(input.previous) ? input.previous : undefined
  const choice = input.dependencyChoice
  if (choice !== undefined && !DEPENDENCY_CHOICES.includes(choice)) {
    throw new TypeError(`dependencyChoice must be one of ${DEPENDENCY_CHOICES.join(', ')} when provided`)
  }
  // A pending scope means the package question is still unanswered. Resuming
  // without a choice restores the recorded question verbatim; resuming with a
  // choice settles the dependency and keeps the recorded range.
  if (previous?.clarificationStatus === 'pending') {
    if (choice === undefined) return resumePendingScope(previous)
    const scope = { ...clone(previous), clarificationStatus: 'not-needed' }
    return settleDependency(scope, input, true)
  }
  const scope = buildDeviceScopeIntent(input)
  if (!wantsAdaptation(scope)) {
    scope.dependencyPreflight = emptyDependencyPreflight()
    return settledScope(scope)
  }
  return settleDependency(scope, input, false)
}

function preflightDelivery(deviceScope) {
  const preflight = deviceScope.dependencyPreflight
  if (!preflight) return ''
  if (preflight.status === 'core-ok') {
    const versions = Object.values(preflight.versions ?? {})
    const versionText = versions.length > 0 ? `，版本 ${versions.join(' / ')}` : ''
    const unread = (preflight.versionsUnread ?? []).length > 0 ? '，版本号未读到' : ''
    const source = preflight.coreSource === 'direct-path' ? '，从安装目录直接读取' : ''
    const missing = preflight.conditionalMissing.length > 0
      ? `；未安装的场景资料：${humanList(preflight.conditionalMissing, SCENE_LABELS)}`
      : ''
    return `多设备适配技能：已就绪（${CORE_SKILLS.length} 个基础技能${versionText}${unread}${source}${missing}）。`
  }
  if (preflight.status === 'core-missing') {
    if (deviceScope.adaptationMode === 'disabled') {
      return '多设备适配技能：未安装；已选择仅响应式布局，本次只做基础响应式布局。'
    }
    if (deviceScope.installApplied === true) {
      return '多设备适配技能：已安装，但未能从安装目录读到完整技能文件；检查安装路径后重试。'
    }
    return '多设备适配技能：未安装；待选择“由你手动安装”“由我自动安装”或“仅响应式布局”。'
  }
  return wantsAdaptation(deviceScope)
    ? '依赖预检：未执行；完成 1+6 技能预检后再交付。'
    : '依赖预检：未执行（多设备适配 未启用，零外部读取）。'
}

function enabledByTruthTable(deviceScope) {
  if (deviceScope.clarificationStatus === 'pending' || deviceScope.adaptationMode === 'disabled') return false
  return wantsAdaptation(deviceScope)
}

export function isAdaptationEnabled(deviceScope) {
  assertDeviceScope(deviceScope)
  return enabledByTruthTable(deviceScope)
}

// Default targets describe where the page must run, not what the artboard draws.
// Only user-declared targets may break a canvas tie.
export function scopeTargetsForBaseline(deviceScope) {
  if (deviceScope === undefined) return []
  return deviceScope.scopeSource === 'user' ? deviceScope.targets : []
}

function scopeLabel(deviceScope) {
  return humanList(deviceScope.targets, TARGET_LABELS, '未声明')
}

function getDeviceScopeBaseDelivery(deviceScope) {
  if (deviceScope === undefined) {
    return '需求澄清未包含 deviceScope：本次按纯响应式基线交付，不读取外部多设备资料、不生成 adaptation-matrix.json；新 run 应由 scripts/device-scope.mjs 写入该对象。'
  }
  if (deviceScope.clarificationStatus === 'pending') {
    return [
      `多设备范围：${scopeLabel(deviceScope)}。多设备适配技能还没就绪，等待用户选择一次处置；选择前不读取外部资料，不生成 adaptation-matrix.json。`,
      deviceScope.question ?? '',
    ]
      .filter((line) => line.length > 0)
      .join('\n')
  }
  if (deviceScope.adaptationMode === 'disabled') {
    return `多设备范围：${scopeLabel(deviceScope)}；本次只做基础响应式布局（${deviceScope.overrideReason}）。未读取外部多设备资料，不生成 adaptation-matrix.json。`
  }
  if (enabledByTruthTable(deviceScope)) {
    const source = deviceScope.scopeSource === 'user'
      ? '用户指定'
      : '默认覆盖直板机、双折叠、三折叠、阔折叠与平板，未声明专项目标'
    return `多设备范围：${scopeLabel(deviceScope)}（${source}）。多设备适配：已启用；技能预检结论见下，场景资料在设计阶段按实际路由读取，本阶段不生成 adaptation-matrix.json。`
  }
  return `多设备范围：${scopeLabel(deviceScope)}。多设备适配：未启用（仅直板机目标，无其他形态或场景请求）；未读取外部多设备资料。`
}

export function getDeviceScopeDelivery(deviceScope) {
  if (deviceScope === undefined) return getDeviceScopeBaseDelivery(deviceScope)
  const base = getDeviceScopeBaseDelivery(deviceScope)
  const preflight = deviceScope.dependencyPreflight
  if (preflight?.status === 'core-missing' && deviceScope.adaptationMode !== 'disabled' && deviceScope.clarificationStatus !== 'pending') {
    return `${base}\n多设备适配还缺一套技能。请选择“由你手动安装”“由我自动安装”或“仅响应式布局”；未选择前不生成 adaptation-matrix.json。\n${DEPENDENCY_INSTALL_GUIDANCE}\n${preflightDelivery(deviceScope)}`
  }
  return `${base}\n${preflightDelivery(deviceScope)}`
}

export function getDeviceScopeDecision(deviceScope) {
  if (deviceScope !== undefined) assertDeviceScope(deviceScope)
  const pending = deviceScope?.clarificationStatus === 'pending'
  const enabled = deviceScope === undefined || pending ? false : enabledByTruthTable(deviceScope)
  const scopeKind = deviceScope === undefined
    ? 'historical'
    : pending
      ? 'dependency-pending'
      : deviceScope.adaptationMode === 'disabled'
        ? 'disabled'
        : enabled
          ? 'multidevice'
          : 'bar-only'
  return {
    enabled,
    scopeKind,
    needsDependencyDecision: pending,
    externalSkillReads: enabled ? [...CORE_SKILLS] : [],
    adaptationMatrix: enabled ? 'conditional-on-core-dependencies' : 'not-produced',
    delivery: getDeviceScopeDelivery(deviceScope),
  }
}
