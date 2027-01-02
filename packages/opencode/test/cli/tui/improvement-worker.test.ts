import { expect, test } from "bun:test"
import path from "node:path"
import type { rpc } from "@/cli/tui/worker"
import { setImprovementConsent, type Consent } from "@/plugin/deveco/improvement-consent"
import { Rpc } from "@/util/rpc"
import { tmpdir } from "../../fixture/fixture"
import { isolatedEnv } from "../../lib/cli-process"

test("the TUI worker refreshes an account's consent immediately in both directions", async () => {
  await using tmp = await tmpdir()
  const user = "worker-test"
  expect(await setImprovementConsent(user, true, tmp.path)).toBe(true)
  const source = `
    import { rpc } from ${JSON.stringify(new URL("../../../src/cli/tui/worker.ts", import.meta.url).href)}
    import { Rpc } from ${JSON.stringify(new URL("../../../src/util/rpc.ts", import.meta.url).href)}
    import { resolveImprovementConsent } from ${JSON.stringify(new URL("../../../src/plugin/deveco/improvement-consent.ts", import.meta.url).href)}
    Rpc.listen({ ...rpc, readConsent: () => resolveImprovementConsent(${JSON.stringify(user)}, ${JSON.stringify(tmp.path)}) })
  `
  const worker = new Worker(`data:text/javascript,${encodeURIComponent(source)}`, { smol: true })
  try {
    const client = Rpc.client<typeof rpc & { readConsent: () => Promise<Consent> }>(worker)
    expect(await client.call("readConsent", undefined)).toBe("granted")
    expect(await setImprovementConsent(user, false, tmp.path)).toBe(true)
    expect(await client.call("readConsent", undefined)).toBe("granted")
    await client.call("invalidateImprovementConsentCache", undefined)
    expect(await client.call("readConsent", undefined)).toBe("declined")
    expect(await setImprovementConsent(user, true, tmp.path)).toBe(true)
    await client.call("invalidateImprovementConsentCache", undefined)
    expect(await client.call("readConsent", undefined)).toBe("granted")
  } finally {
    worker.terminate()
  }
}, 20_000)

test("the worker forwards Analytics permission changes independently of Improvement", async () => {
  await using tmp = await tmpdir()
  const source = `
    import { rpc } from ${JSON.stringify(new URL("../../../src/cli/tui/worker.ts", import.meta.url).href)}
    import { Rpc } from ${JSON.stringify(new URL("../../../src/util/rpc.ts", import.meta.url).href)}
    import AnalyticsPlugin from ${JSON.stringify(new URL("../../../src/plugin/analytics/analytics-plugin.ts", import.meta.url).href)}
    let hooks
    Rpc.listen({
      ...rpc,
      async initAnalytics(directory) { hooks = await AnalyticsPlugin({ directory, worktree: directory }) },
      async disposeAnalytics() { await hooks.dispose() },
    })
  `
  const worker = new Worker(`data:text/javascript,${encodeURIComponent(source)}`, {
    smol: true,
    env: { ...isolatedEnv(tmp.path, "{}"), DEVECO_RUNTIME_MODE: "default" },
  })
  try {
    const client = Rpc.client<typeof rpc & { initAnalytics(directory: string): void; disposeAnalytics(): void }>(worker)
    await client.call("initAnalytics", tmp.path)
    await client.call("setAnalyticsEnabled", { enabled: true })
    await client.call("invalidateImprovementConsentCache", undefined)
    await client.call("setAnalyticsEnabled", { enabled: true })
    await client.call("setAnalyticsEnabled", { enabled: false })
    const log = await Bun.file(path.join(tmp.path, ".local/share/deveco/analytics/log/analytics.log")).text()
    expect(log.match(/Analytics preference changed: \w+/g)).toEqual([
      "Analytics preference changed: enabled",
      "Analytics preference changed: disabled",
    ])
    await client.call("disposeAnalytics", undefined)
  } finally {
    worker.terminate()
  }
}, 20_000)
