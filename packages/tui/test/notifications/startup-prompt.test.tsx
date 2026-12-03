import { Global } from "@opencode-ai/core/global"
import { Flock } from "@opencode-ai/core/util/flock"
import type { TuiPluginApi } from "@opencode-ai/plugin/tui"
import { createTestRenderer } from "@opentui/core/testing"
import { expect, jest, test } from "bun:test"
import { Effect } from "effect"
import path from "node:path"
import { createEffect, createSignal } from "solid-js"
import type { Notification } from "../../src/notifications/model"
import { loadNotificationReadIds, notificationCachePath } from "../../src/notifications/store"
import { useNotifications } from "../../src/context/notifications"
import { changeLanguage } from "../../src/i18n"
import { registerDevEcoExtensions, resetDevEcoExtensions } from "../../src/deveco-extensions"
import { tmpdir } from "../fixture/fixture"
import { createTuiResolvedConfig } from "../fixture/tui-runtime"
import { createEventSource, createFetch, directory, json } from "../fixture/tui-sdk"

const notification = {
  notificationId: "one",
  title: "NOTIFICATION_DIALOG",
  content: "notification body",
  publishTime: 1,
}
const nextNotification = {
  ...notification,
  notificationId: "next",
  title: "Next notification",
  content: "next body",
  publishTime: 2,
}

async function startApp(
  state: string,
  options: {
    readIds?: string[]
    blocked?: boolean
    signed?: boolean
    crash?: boolean
  } = {},
) {
  Flock.setGlobal({ state })
  await Bun.write(path.join(state, "kv.json"), JSON.stringify({ language: "en" }))
  if (options.readIds?.length) {
    await Bun.write(notificationCachePath(state), JSON.stringify(options.readIds))
  }
  const [agreement, setAgreement] = createSignal(
    options.signed === false ? undefined : { accepted: true, upload: { state: "local" } },
  )
  const [blocking, setBlocking] = createSignal(options.blocked ?? false)
  const setup = await createTestRenderer({ width: 100, height: 30, useThread: false })
  const core = await import("@opentui/core")
  const { CrashDialog, StartupHomeBody } = await import("./startup-dialogs")

  const ready = Promise.withResolvers<void>()
  let api: TuiPluginApi | undefined
  let notifications: ReturnType<typeof useNotifications> | undefined
  let onArrival: (() => void) | undefined
  const calls = createFetch((url) => {
    if (url.pathname === "/skill")
      return json({ location: { directory, project: { id: "proj_test", directory } }, data: [] })
  })
  const events = createEventSource()
  const renderer = jest.spyOn(core, "createCliRenderer").mockResolvedValue(setup.renderer)
  const cloud = mockNotificationRequest()

  resetDevEcoExtensions()
  registerDevEcoExtensions({
    collectDialog: CrashDialog,
    consumeCrashInfo: () => options.crash === true,
    agreementGate: (props) => {
      const context = useNotifications()
      notifications = context
      createEffect(() => context.setAgreement(agreement()))
      createEffect(() => {
        if (context.items().length === 0 || !onArrival) return
        const callback = onArrival
        onArrival = undefined
        // Run after the prompt starts its lazy import and before the import resolves.
        queueMicrotask(callback)
      })
      return props.children
    },
    homeBody: (props) => StartupHomeBody({ sync: props.sync, blocking }),
  })

  const { run } = await import("../../src/app")
  const task = Effect.runPromise(
    run({
      url: "http://test",
      directory,
      config: createTuiResolvedConfig({ plugin_enabled: {} }),
      fetch: calls.fetch,
      events: events.source,
      args: {},
      pluginHost: {
        async start(next) {
          api = next.api
          ready.resolve()
        },
        async dispose() {},
      },
    }).pipe(Effect.provide(Global.layerWith({ state }))),
  )

  const finish = async () => {
    try {
      if (!setup.renderer.isDestroyed) setup.renderer.destroy()
      await task
    } finally {
      renderer.mockRestore()
      cloud.restore()
      resetDevEcoExtensions()
    }
  }
  try {
    await Promise.race([ready.promise, task.then(() => Promise.reject(new Error("TUI exited during startup")))])
    await setup.flush()
  } catch (error) {
    await finish().catch(() => undefined)
    throw error
  }

  return {
    setup,
    api: () => api,
    setAgreement,
    setBlocking,
    items: () => notifications?.items() ?? [],
    requests: cloud.requests,
    reply(items: Notification[], onItems?: () => void) {
      onArrival = onItems
      cloud.reply(items)
    },
    waitFor: (predicate: () => boolean) => waitFor(() => (predicate() ? true : undefined), "notification state"),
    waitForFrame: (text: string) =>
      waitFor(async () => {
        await setup.flush()
        const frame = setup.captureCharFrame()
        return frame.includes(text) ? frame : undefined
      }, text),
    finish,
  }
}

function mockNotificationRequest() {
  const response = Promise.withResolvers<Response>()
  let requests = 0
  const originalFetch = globalThis.fetch
  const fetch = jest.spyOn(globalThis, "fetch").mockImplementation(
    Object.assign(
      (input: RequestInfo | URL, init?: RequestInit) => {
        const url = new URL(input instanceof Request ? input.url : String(input))
        if (url.pathname !== "/sse/codeGenie/notification") return originalFetch(input, init)
        requests++
        return response.promise
      },
      { preconnect: originalFetch.preconnect },
    ),
  )
  return {
    requests: () => requests,
    reply: (items: Notification[]) => response.resolve(json({ code: 200, body: items })),
    restore() {
      response.resolve(new Response(null, { status: 503 }))
      fetch.mockRestore()
    },
  }
}

// Disk I/O can complete after the renderer becomes idle.
async function waitFor<T>(read: () => T | undefined | Promise<T | undefined>, description: string) {
  const deadline = Date.now() + 3000
  do {
    const value = await read()
    if (value !== undefined) return value
    await Bun.sleep(10)
  } while (Date.now() < deadline)
  throw new Error(`Timed out waiting for ${description}`)
}

test("startup crash modal defers notification prompt until it closes", async () => {
  await using tmp = await tmpdir()
  const app = await startApp(tmp.path, { crash: true })
  try {
    await app.waitForFrame("SYNC_DONE")
    await app.waitForFrame("CRASH_DIALOG")
    app.reply([notification])
    await app.waitFor(() => app.items().length === 1)
    await app.setup.flush()
    const frame = app.setup.captureCharFrame()
    expect(frame).toContain("CRASH_DIALOG")
    expect(frame).not.toContain("NOTIFICATION_DIALOG")

    app.api()?.ui.dialog.clear()
    await app.waitForFrame("notification body")
    expect(app.setup.captureCharFrame()).not.toContain("CRASH_DIALOG")
  } finally {
    await app.finish()
  }
})

test("new modal arriving during notification import is not overwritten", async () => {
  await using tmp = await tmpdir()
  const app = await startApp(tmp.path)
  try {
    await app.waitForFrame("SYNC_DONE")
    app.reply([notification], () => app.api()?.keymap.dispatchCommand("model.list"))
    await app.waitForFrame("Select model")
    await import("../../src/component/dialog-notifications")
    expect(app.setup.captureCharFrame()).not.toContain("NOTIFICATION_DIALOG")
    expect(app.items()).toEqual([notification])
    app.api()?.ui.dialog.clear()
    await app.waitForFrame("notification body")
  } finally {
    await app.finish()
  }
})

test("the only unread notification is queried after signing and opens after inline startup releases", async () => {
  await using tmp = await tmpdir()
  const app = await startApp(tmp.path, { blocked: true, readIds: [nextNotification.notificationId], signed: false })
  try {
    await app.waitForFrame("SYNC_DONE")
    expect(app.requests()).toBe(0)
    expect(app.items()).toEqual([])

    app.setAgreement({ accepted: true, upload: { state: "review_required" } })
    await app.setup.flush()
    expect(app.requests()).toBe(0)
    app.setAgreement({ accepted: true, upload: { state: "pending" } })
    await app.waitFor(() => app.requests() === 1)
    app.reply([notification, nextNotification])
    await app.waitFor(() => app.items().length === 1)
    await app.setup.flush()
    expect(app.setup.captureCharFrame()).not.toContain("NOTIFICATION_DIALOG")
    expect(app.items()).toEqual([notification])

    app.setBlocking(false)
    await app.waitForFrame("notification body")
    await app.waitFor(() => app.items().length === 0)
    expect((await Bun.file(notificationCachePath(tmp.path)).json()).toSorted()).toEqual(["next", "one"])

    app.setAgreement({ accepted: true, upload: { state: "review_required" } })
    await app.waitForFrame("SYNC_DONE")
    expect(app.items()).toEqual([])
    expect(app.requests()).toBe(1)
  } finally {
    await app.finish()
  }
})

test("automatically opens the unread list without a notification command", async () => {
  await using tmp = await tmpdir()
  const seen = { ...notification, notificationId: "seen", title: "Seen notification" }
  const app = await startApp(tmp.path, { readIds: [seen.notificationId] })
  try {
    await app.waitForFrame("SYNC_DONE")
    const commands = app.api()?.keymap.getCommands() ?? []
    expect(commands.some((entry) => entry.name === "notification.open" || entry.slashName === "notification")).toBe(
      false,
    )
    app.reply([notification, nextNotification, seen])
    const list = await app.waitForFrame("2 unread")
    expect(list).toContain(notification.title)
    expect(list).toContain(nextNotification.title)
    expect(list).not.toContain(seen.title)
    expect(list).not.toContain(notification.content)
  } finally {
    await app.finish()
  }
})

test("language switching closes an open list without requesting notifications", async () => {
  await using tmp = await tmpdir()
  const app = await startApp(tmp.path)
  try {
    await app.waitForFrame("SYNC_DONE")
    app.reply([notification, nextNotification])
    await app.waitForFrame("2 unread")
    await changeLanguage("zh")
    await app.waitForFrame("SYNC_DONE")
    expect(app.setup.captureCharFrame()).not.toContain(notification.title)
    expect(app.items()).toEqual([])
    expect(app.requests()).toBe(1)
  } finally {
    await app.finish()
    await changeLanguage("en")
  }
})

test("language switching preserves an in-progress read", async () => {
  await using tmp = await tmpdir()
  const app = await startApp(tmp.path)
  const file = notificationCachePath(tmp.path)
  try {
    await app.waitForFrame("SYNC_DONE")
    app.reply([notification, nextNotification])
    await app.waitForFrame("2 unread")
    await Flock.withLock(`tui-notifications:${file}`, async () => {
      app.setup.mockInput.pressEnter()
      await app.waitForFrame(nextNotification.content)
      await changeLanguage("zh")
      await app.waitForFrame("SYNC_DONE")
      expect(app.items()).toEqual([])
      expect(app.requests()).toBe(1)
    })
    await waitFor(
      async () => (await loadNotificationReadIds(file)).has(nextNotification.notificationId) || undefined,
      "read state",
    )
    expect(await Bun.file(file).json()).toEqual(["next"])
  } finally {
    await app.finish()
    await changeLanguage("en")
  }
})
