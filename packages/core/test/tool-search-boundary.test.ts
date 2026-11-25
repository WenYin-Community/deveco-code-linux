import { describe, expect } from "bun:test"
import { Effect, Layer } from "effect"
import { FSUtil } from "@opencode-ai/core/fs-util"
import { Location } from "@opencode-ai/core/location"
import { LocationMutation } from "@opencode-ai/core/location-mutation"
import { PermissionV2 } from "@opencode-ai/core/permission"
import { Ripgrep } from "@opencode-ai/core/ripgrep"
import { AbsolutePath } from "@opencode-ai/core/schema"
import { SessionV2 } from "@opencode-ai/core/session"
import { GlobTool } from "@opencode-ai/core/tool/glob"
import { GrepTool } from "@opencode-ai/core/tool/grep"
import { ToolRegistry } from "@opencode-ai/core/tool/registry"
import { location } from "./fixture/location"
import { tmpdir } from "./fixture/tmpdir"
import { testEffect } from "./lib/effect"
import { executeTool, toolIdentity } from "./lib/tool"

const sessionID = SessionV2.ID.make("ses_search_boundary_test")
const assertions: PermissionV2.AssertInput[] = []
const searchCwds: string[] = []
let denyAction: string | undefined

const reset = () => {
  assertions.length = 0
  searchCwds.length = 0
  denyAction = undefined
}

const permission = Layer.succeed(
  PermissionV2.Service,
  PermissionV2.Service.of({
    assert: (input) =>
      Effect.sync(() => {
        assertions.push(input)
      }).pipe(
        Effect.andThen(
          input.action === denyAction ? Effect.fail(new PermissionV2.DeniedError({ rules: [] })) : Effect.void,
        ),
      ),
    ask: () => Effect.die("unused"),
    reply: () => Effect.die("unused"),
    get: () => Effect.die("unused"),
    forSession: () => Effect.die("unused"),
    list: () => Effect.die("unused"),
  }),
)

const ripgrep = Layer.succeed(
  Ripgrep.Service,
  Ripgrep.Service.of({
    find: () => Effect.die("unused"),
    glob: (input) =>
      Effect.sync(() => {
        searchCwds.push(input.cwd)
        return []
      }),
    grep: (input) =>
      Effect.sync(() => {
        searchCwds.push(input.cwd)
        return []
      }),
  }),
)

const withTools = <A, E, R>(directory: string, body: (registry: ToolRegistry.Interface) => Effect.Effect<A, E, R>) => {
  const activeLocation = Layer.succeed(
    Location.Service,
    Location.Service.of(location({ directory: AbsolutePath.make(directory) })),
  )
  const filesystem = FSUtil.defaultLayer
  const resolution = LocationMutation.layer.pipe(Layer.provide(filesystem), Layer.provide(activeLocation))
  const registry = ToolRegistry.defaultLayer.pipe(Layer.provide(permission))
  const search = Layer.merge(GlobTool.layer, GrepTool.layer).pipe(
    Layer.provide(registry),
    Layer.provide(permission),
    Layer.provide(resolution),
    Layer.provide(filesystem),
    Layer.provide(activeLocation),
    Layer.provide(ripgrep),
  )
  return Effect.gen(function* () {
    return yield* body(yield* ToolRegistry.Service)
  }).pipe(Effect.provide(Layer.mergeAll(registry, resolution, search)))
}

const call = (name: string, input: Record<string, unknown>, id = "call-search") => ({
  sessionID,
  ...toolIdentity,
  call: { type: "tool-call" as const, id, name, input },
})

const it = testEffect(Layer.empty)

describe("search tool path boundary", () => {
  it.live("glob rejects relative escape without searching or asking external approval", () =>
    Effect.acquireUseRelease(
      Effect.promise(() => tmpdir()),
      (tmp) => {
        reset()
        return withTools(tmp.path, (registry) =>
          Effect.gen(function* () {
            const result = yield* executeTool(registry, call("glob", { pattern: "**/*.txt", path: "../escape" }))
            expect(result.type).toBe("error")
            expect(assertions).toEqual([])
            expect(searchCwds).toEqual([])
          }),
        )
      },
      (tmp) => Effect.promise(() => tmp[Symbol.asyncDispose]()),
    ),
  )

  it.live("glob requires external_directory approval before searching an external absolute path", () =>
    Effect.acquireUseRelease(
      Effect.promise(() => Promise.all([tmpdir(), tmpdir()])),
      ([active, outside]) => {
        reset()
        return withTools(active.path, (registry) =>
          Effect.gen(function* () {
            const result = yield* executeTool(registry, call("glob", { pattern: "**/*.txt", path: outside.path }))
            expect(result.type).toBe("text")
            expect(assertions.map((input) => input.action)).toEqual(["external_directory", "glob"])
            expect(assertions[0].resources).toEqual([`${outside.path}/*`])
            expect(searchCwds).toEqual([outside.path])
          }),
        )
      },
      ([active, outside]) =>
        Effect.promise(() =>
          Promise.all([active[Symbol.asyncDispose](), outside[Symbol.asyncDispose]()]).then(() => undefined),
        ),
    ),
  )

  it.live("glob denial of external_directory blocks the search", () =>
    Effect.acquireUseRelease(
      Effect.promise(() => Promise.all([tmpdir(), tmpdir()])),
      ([active, outside]) => {
        reset()
        denyAction = "external_directory"
        return withTools(active.path, (registry) =>
          Effect.gen(function* () {
            const result = yield* executeTool(registry, call("glob", { pattern: "**/*.txt", path: outside.path }))
            expect(result.type).toBe("error")
            expect(searchCwds).toEqual([])
            expect(assertions.map((input) => input.action)).toEqual(["external_directory"])
          }),
        )
      },
      ([active, outside]) =>
        Effect.promise(() =>
          Promise.all([active[Symbol.asyncDispose](), outside[Symbol.asyncDispose]()]).then(() => undefined),
        ),
    ),
  )

  it.live("grep inside the Location asserts only the grep action", () =>
    Effect.acquireUseRelease(
      Effect.promise(() => tmpdir()),
      (tmp) => {
        reset()
        return withTools(tmp.path, (registry) =>
          Effect.gen(function* () {
            const result = yield* executeTool(registry, call("grep", { pattern: "foo", path: "." }))
            expect(result.type).toBe("text")
            expect(assertions.map((input) => input.action)).toEqual(["grep"])
            expect(searchCwds).toEqual([tmp.path])
          }),
        )
      },
      (tmp) => Effect.promise(() => tmp[Symbol.asyncDispose]()),
    ),
  )

  it.live("grep requires external_directory approval for an external absolute path", () =>
    Effect.acquireUseRelease(
      Effect.promise(() => Promise.all([tmpdir(), tmpdir()])),
      ([active, outside]) => {
        reset()
        return withTools(active.path, (registry) =>
          Effect.gen(function* () {
            const result = yield* executeTool(registry, call("grep", { pattern: "foo", path: outside.path }))
            expect(result.type).toBe("text")
            expect(assertions.map((input) => input.action)).toEqual(["external_directory", "grep"])
            expect(assertions[0].resources).toEqual([`${outside.path}/*`])
            expect(searchCwds).toEqual([outside.path])
          }),
        )
      },
      ([active, outside]) =>
        Effect.promise(() =>
          Promise.all([active[Symbol.asyncDispose](), outside[Symbol.asyncDispose]()]).then(() => undefined),
        ),
    ),
  )

  it.live("grep rejects relative escape without searching", () =>
    Effect.acquireUseRelease(
      Effect.promise(() => tmpdir()),
      (tmp) => {
        reset()
        return withTools(tmp.path, (registry) =>
          Effect.gen(function* () {
            const result = yield* executeTool(registry, call("grep", { pattern: "foo", path: "../../etc" }))
            expect(result.type).toBe("error")
            expect(assertions).toEqual([])
            expect(searchCwds).toEqual([])
          }),
        )
      },
      (tmp) => Effect.promise(() => tmp[Symbol.asyncDispose]()),
    ),
  )
})
