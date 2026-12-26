import type { ConfigV1 } from "@opencode-ai/core/v1/config/config"

type Key = string | symbol
type ConfigObject = Record<Key, unknown>

// A plugin's config hook runs once, when its instance's plugin runtime
// loads, and mutates the Config object in place. That object lives in the
// config-category cache: a light refresh drops it while keeping the plugin
// runtime that produced the mutations, so they must be re-applied or the
// plugin-injected agent/provider/command config silently disappears.
//
// The hooks' effect is captured as data and re-applied on every rebuild —
// instead of re-executing the hook code — so a light refresh never re-fires
// hook side effects (telemetry, locks, logging), does not assume the hooks
// are idempotent, and needs no receiver binding: the init-time call goes
// through the property, so object-method hooks run with their owner as
// `this`, and the value derived from it is what gets re-applied. The
// change-set is recomputed whenever the plugin runtime itself reloads
// (full dispose + boot).
//
// Hooks that derive values from state beyond cfg (auth, accounts, env)
// therefore have those derived values frozen at plugin-load time: the
// change-set replays what they derived then, and they re-derive only when
// the plugin runtime itself reloads.
export type ConfigChange = {
  path: Key[]
  /** Symbol metadata is a single property, including its visibility and access flags. */
  descriptor?: PropertyDescriptor
  /** Cloned value to assign at `path`; absent when the hook removed the key. */
  value?: unknown
  deleted?: boolean
  /**
   * Items the hook appended to an array leaf. Replay concatenates them onto
   * whatever the rebuild produced, so the user's own edits to that array
   * survive alongside the hook's additions; any other array mutation
   * (reorder, splice) is captured as a whole-value replacement instead.
   */
  appended?: unknown[]
}

const changesByDirectory = new Map<string, Set<ConfigChange[]>>()

function isPlainObject(value: unknown): value is ConfigObject {
  return typeof value === "object" && value !== null && !Array.isArray(value)
}

// Plugins can attach non-enumerable symbols. Keep hidden string keys out of config replay.
function keys(value: object) {
  return [...Object.keys(value), ...Object.getOwnPropertySymbols(value)]
}

function cloneDescriptor(descriptor: PropertyDescriptor, seen?: WeakMap<object, unknown>): PropertyDescriptor {
  return "value" in descriptor ? { ...descriptor, value: clone(descriptor.value, seen) } : descriptor
}

// Deep clone for config data: plain objects and arrays are copied so later
// in-place mutations cannot reach the snapshot. Other values (functions,
// class instances) are kept by reference so unsupported payloads cannot
// make the capture throw. `seen` keeps the walk finite if a plugin injects
// a cycle into the config.
function clone(value: unknown, seen: WeakMap<object, unknown> = new WeakMap()): unknown {
  if (Array.isArray(value)) {
    if (seen.has(value)) return seen.get(value)
    const result: unknown[] = []
    seen.set(value, result)
    for (const item of value) result.push(clone(item, seen))
    return result
  }
  if (!isPlainObject(value)) return value
  if (seen.has(value)) return seen.get(value)
  const result: ConfigObject = {}
  seen.set(value, result)
  for (const key of keys(value)) {
    if (typeof key === "symbol") {
      const descriptor = Object.getOwnPropertyDescriptor(value, key)
      if (descriptor) Object.defineProperty(result, key, cloneDescriptor(descriptor, seen))
      continue
    }
    result[key] = clone(value[key], seen)
  }
  return result
}

function same(a: unknown, b: unknown): boolean {
  if (a === b) return true
  if (Array.isArray(a) && Array.isArray(b)) {
    return a.length === b.length && a.every((item, index) => same(item, b[index]))
  }
  if (isPlainObject(a) && isPlainObject(b)) {
    const aKeys = keys(a)
    if (aKeys.length !== keys(b).length) return false
    return aKeys.every((key) =>
      typeof key === "symbol"
        ? same(Object.getOwnPropertyDescriptor(a, key), Object.getOwnPropertyDescriptor(b, key))
        : key in b && same(a[key], b[key]),
    )
  }
  return false
}

export function snapshot(info: ConfigV1.Info): ConfigV1.Info {
  return clone(info) as ConfigV1.Info
}

// Every leaf the hooks added or changed becomes an assignment; keys they
// removed become deletions. Objects the hooks introduced are enumerated
// leaf by leaf, so applying the change-set merges into a rebuild that grew
// siblings of its own instead of replacing whole subtrees.
export function captureChanges(before: ConfigV1.Info, after: ConfigV1.Info): ConfigChange[] {
  const changes: ConfigChange[] = []
  collect(before as unknown, after as unknown, [], changes)
  return changes
}

// The tail a hook appended to an array leaf (the config loader itself
// concatenates instructions this way). Anything that is not a clean
// suffix-append — reorder, splice, shrink — reports undefined so the
// caller falls back to capturing the whole array.
function appendedItems(before: unknown, after: unknown): unknown[] | undefined {
  if (!Array.isArray(before) || !Array.isArray(after)) return undefined
  if (after.length <= before.length) return undefined
  for (let index = 0; index < before.length; index++) {
    if (!same(before[index], after[index])) return undefined
  }
  return after.slice(before.length).map((item) => clone(item))
}

function collect(before: unknown, after: unknown, path: Key[], out: ConfigChange[]): void {
  if (isPlainObject(after)) {
    const previous = isPlainObject(before) ? before : {}
    for (const key of new Set([...keys(previous), ...keys(after)])) {
      if (typeof key === "symbol") {
        const descriptor = Object.getOwnPropertyDescriptor(after, key)
        if (same(Object.getOwnPropertyDescriptor(previous, key), descriptor)) continue
        const change = descriptor ? { descriptor: cloneDescriptor(descriptor) } : { deleted: true }
        out.push({ path: [...path, key], ...change })
        continue
      }
      if (!(key in after)) {
        out.push({ path: [...path, key], deleted: true })
        continue
      }
      collect(previous[key], after[key], [...path, key], out)
    }
    return
  }
  const appended = appendedItems(before, after)
  if (appended !== undefined) {
    out.push({ path, appended })
    return
  }
  if (!same(before, after)) out.push({ path, value: clone(after) })
}

// Apply a recorded deletion without resurrecting parents: a rebuild may
// have dropped the whole subtree the hook trimmed, and recreating the
// parent chain just to delete under it would bring it back as an empty
// object.
function applyDeletion(target: ConfigV1.Info, path: Key[]): void {
  const leaf = path[path.length - 1]
  if (leaf === undefined) return
  let parent: ConfigObject | undefined = target as ConfigObject
  for (const key of path.slice(0, -1)) {
    const next: unknown = parent[key]
    parent = isPlainObject(next) ? next : undefined
    if (parent === undefined) return
  }
  Reflect.deleteProperty(parent, leaf)
}

// Walk (creating plain objects along the way) to the parent node a change
// assigns under.
function resolveParent(target: ConfigV1.Info, path: Key[]): ConfigObject {
  let node = target as ConfigObject
  for (const key of path.slice(0, -1)) {
    const next: unknown = node[key]
    if (isPlainObject(next)) {
      node = next
      continue
    }
    const created: ConfigObject = {}
    node[key] = created
    node = created
  }
  return node
}

function applyMutation(target: ConfigV1.Info, change: ConfigChange, leaf: Key): void {
  const node = resolveParent(target, change.path)
  if (change.descriptor) {
    Object.defineProperty(node, leaf, cloneDescriptor(change.descriptor))
    return
  }
  if (change.appended !== undefined) {
    // Concatenate onto whatever the rebuild produced — the append
    // semantics re-running the hook would have had — so the user's own
    // edits to the array survive alongside the hook's additions.
    const existing: unknown = node[leaf]
    node[leaf] = Array.isArray(existing)
      ? [...existing, ...change.appended.map((item) => clone(item))]
      : change.appended.map((item) => clone(item))
    return
  }
  node[leaf] = clone(change.value)
}

export function applyChanges(target: ConfigV1.Info, changes: ConfigChange[]): void {
  for (const change of changes) {
    const leaf = change.path[change.path.length - 1]
    if (leaf === undefined) continue
    if (change.deleted) {
      applyDeletion(target, change.path)
      continue
    }
    applyMutation(target, change, leaf)
  }
}

export function registerConfigChanges(directory: string, changes: ConfigChange[]): () => void {
  let registered = changesByDirectory.get(directory)
  if (!registered) {
    registered = new Set()
    changesByDirectory.set(directory, registered)
  }
  registered.add(changes)
  return () => {
    const current = changesByDirectory.get(directory)
    current?.delete(changes)
    if (current?.size === 0) changesByDirectory.delete(directory)
  }
}

export function applyForDirectory(target: ConfigV1.Info, directory: string): void {
  const registered = changesByDirectory.get(directory)
  if (!registered) return
  for (const changes of registered) applyChanges(target, changes)
}

export * as ConfigTransforms from "./transforms"
