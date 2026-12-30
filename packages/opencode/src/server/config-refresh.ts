import { InstanceState } from "@/effect/instance-state"
import { refreshConfigInstance } from "@/effect/instance-registry"
import { InstanceStore } from "@/project/instance-store"
import { InstanceRef } from "@/effect/instance-ref"
import { EffectBridge } from "@/effect/bridge"
import { GlobalBus } from "@/bus/global"
import { WorkspaceContext } from "@/control-plane/workspace-context"
import { Event } from "./event"
import { Effect } from "effect"

// Invalidates only config-derived caches and emits config.updated.
export const refreshInstanceConfig = Effect.fn("Server.refreshInstanceConfig")(function* (providerID?: "deveco") {
  const ctx = yield* InstanceState.context
  yield* Effect.promise(() => refreshConfigInstance(ctx.directory, providerID ? "provider" : "config"))
  GlobalBus.emit("event", {
    directory: ctx.directory,
    project: ctx.project.id,
    workspace: WorkspaceContext.workspaceID,
    payload: {
      type: Event.ConfigUpdated.type,
      properties: { directory: ctx.directory, ...(providerID && { providerID }) },
    },
  })
  return true
})

// Refresh every loaded instance; same boot-wait semantics as disposeAll.
const refreshAllInstancesConfig = Effect.fn("Server.refreshAllInstancesConfig")(function* () {
  const store = yield* InstanceStore.Service
  for (const ctx of yield* store.loaded()) {
    yield* refreshInstanceConfig().pipe(Effect.provideService(InstanceRef, ctx))
  }
  return true
})

// Detached form for mutating routes (bridge.fork); a slow boot must not
// hold the response, and a disconnect must not abort the refresh.
export const refreshAllInstancesConfigInBackground = Effect.fn(
  "Server.refreshAllInstancesConfigInBackground",
)(function* () {
  yield* refreshAllInstancesConfig().pipe(
    Effect.catchCause((cause) => Effect.logWarning("global config refresh failed", { cause })),
    Effect.uninterruptible,
  )
})

// Instance-routed mutations of the shared global config (DELETE
// provider/model): the current request's instance invalidates its
// config-derived caches before the response, so an immediately-following
// request observes the mutation (read-your-writes). The routing middleware
// finishes booting this instance before the handler runs, so this stays a
// plain in-memory invalidation.
//
// The detached pass afterwards covers every loaded instance — including
// this one on purpose: a config rebuild that was already in flight when
// the inline invalidation ran may still land a stale entry, and this
// second invalidation is what heals it. A slow boot elsewhere must not
// hold the response, and a client disconnect must not abort the refresh.
export const refreshConfigForGlobalMutation = Effect.fn("Server.refreshConfigForGlobalMutation")(
  function* () {
    yield* refreshInstanceConfig()
    const bridge = yield* EffectBridge.make()
    bridge.fork(refreshAllInstancesConfigInBackground())
  },
)

export * as ConfigRefresh from "./config-refresh"
