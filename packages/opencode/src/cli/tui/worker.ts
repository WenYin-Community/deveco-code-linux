import { Server } from "@/server/server"
import { InstanceRuntime } from "@/project/instance-runtime"
import { Rpc } from "@/util/rpc"
import { Config } from "@/config/config"
import { GlobalBus } from "@/bus/global"
import { ServerAuth } from "@/server/auth"
import { writeHeapSnapshot } from "node:v8"
import { Heap } from "@/cli/heap"
import { AppRuntime } from "@/effect/app-runtime"
import { Effect } from "effect"
import { disposeAllInstancesAndEmitGlobalDisposed } from "@/server/global-lifecycle"
import {
  setAnalyticsMagpieCollectionEnabled,
  shutdownAnalyticsMagpieCollection,
} from "@/plugin/analytics-magpie/analytics-plugin"
import { invalidateImprovementConsentCache } from "@/plugin/deveco/improvement-consent"
import { refreshAnalyticsPermission } from "@/plugin/analytics/analytics-plugin"

Heap.start()

// Swallow unhandled rejections / uncaught exceptions in the worker. Mirrors
// upstream opencode — without these, any defect that escapes the Effect
// runtime (e.g. a rejected promise from a module-level side effect during
// worker boot) gets printed to the parent's stderr by Node/Bun before the TUI
// renderer has taken over the screen, leaking log-looking lines onto the
// terminal. The worker is a fire-and-forget child; crashes here are already
// surfaced to the main thread via RPC when relevant.
const onUnhandledRejection = (_error: unknown) => {}
const onUncaughtException = (_error: Error) => {}
process.on("unhandledRejection", onUnhandledRejection)
process.on("uncaughtException", onUncaughtException)

// Subscribe to global events and forward them via RPC
GlobalBus.on("event", (event) => {
  Rpc.emit("global.event", event)
})

let server: Awaited<ReturnType<typeof Server.listen>> | undefined
export const rpc = {
  async fetch(input: { url: string; method: string; headers: Record<string, string>; body?: string }) {
    const headers = { ...input.headers }
    const auth = ServerAuth.header()
    if (auth && !headers["authorization"] && !headers["Authorization"]) {
      headers["Authorization"] = auth
    }
    const request = new Request(input.url, {
      method: input.method,
      headers,
      body: input.body,
    })
    const response = await Server.Default().app.fetch(request)
    const body = await response.text()
    return {
      status: response.status,
      headers: Object.fromEntries(response.headers.entries()),
      body,
    }
  },
  snapshot() {
    const result = writeHeapSnapshot("server.heapsnapshot")
    return result
  },
  async server(input: { port: number; hostname: string; mdns?: boolean; cors?: string[] }) {
    if (server) await server.stop(true)
    server = await Server.listen(input)
    // One-shot delayed full GC: module evaluation plus the first instance
    // bootstrap (provider catalog derivation, DB warmup) leaves transient
    // garbage; returning it to the OS keeps the idle plateau lower.
    setTimeout(() => Bun.gc(true), 10_000).unref()
    return { url: server.url.toString() }
  },
  async reload() {
    await AppRuntime.runPromise(
      Effect.gen(function* () {
        const cfg = yield* Config.Service
        yield* cfg.invalidate()
        yield* disposeAllInstancesAndEmitGlobalDisposed({ swallowErrors: true })
      }),
    )
  },
  async setAnalyticsMagpieEnabled(input: { enabled: boolean }) {
    await setAnalyticsMagpieCollectionEnabled(input.enabled)
    // T2.4 / design §4.3: the TUI process just persisted the new decision;
    // drop this process's consent cache so the next header/eligibility
    // judgment reads the fresh record instead of waiting out the 30s TTL.
    invalidateImprovementConsentCache()
  },
  async setAnalyticsEnabled(input: { enabled?: boolean } | undefined) {
    await refreshAnalyticsPermission(input?.enabled)
  },
  async shutdown() {
    try {
      const { HdcShimEnv } = await import("@/hdc/shim-env")
      await HdcShimEnv.shutdownHdcGuard()
    } catch {}
    await shutdownAnalyticsMagpieCollection().catch(() => {})
    await InstanceRuntime.disposeAllInstances()
    if (server) await server.stop(true)
    process.off("unhandledRejection", onUnhandledRejection)
    process.off("uncaughtException", onUncaughtException)
  },
  async checkUpgradeBackground() {
    const { checkUpgradeBackground } = await import("@/cli/upgrade")
    await checkUpgradeBackground()
  },
}

Rpc.listen(rpc)
