import { Global } from "@opencode-ai/core/global"
import { Flock } from "@opencode-ai/core/util/flock"
import type { TuiPluginApi } from "@opencode-ai/plugin/tui"
import { createTestRenderer } from "@opentui/core/testing"
import { expect, jest, test } from "bun:test"
import { Effect } from "effect"
import path from "node:path"
import { createEffect, createSignal } from "solid-js"
import type { Notification, CachedNotification } from "../../src/notifications/model"
import { notificationCachePath } from "../../src/notifications/store"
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
  read: false,
  translations: { en: { title: "NOTIFICATION_DIALOG", content: "notification body" } },
}
const nextNotification = {
  ...notification,
  notificationId: "next",
  title: "Next notification",
  content: "next body",
  publishTime: 2,
  translations: { en: { title: "Next notification", content: "next body" } },
}

async function startApp(
  state: string,
  options: {
    cached?: (Notification & Pick<CachedNotification, "translations">)[]
    blocked?: boolean
    signed?: boolean
    crash?: boolean
  } = {},
) {
  Flock.setGlobal({ state })
  await Bun.write(path.join(state, "kv.json"), JSON.stringify({ language: "en" }))
  await Bun.write(
    notificationCachePath(state),
    JSON.stringify(
      Object.fromEntries(
        (options.cached ?? []).map((item) => [
          item.notificationId,
          {
            publishTime: item.publishTime,
            read: item.read,
            translations: item.translations,
          },
        ]),
      ),
    ),
  )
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
    expect(app.items().some((item) => item.read)).toBe(false)
    app.api()?.ui.dialog.clear()
    await app.waitForFrame("notification body")
  } finally {
    await app.finish()
  }
})

test("a new notification arriving while details are open does not reopen the dialog after close", async () => {
  await using tmp = await tmpdir()
  const app = await startApp(tmp.path, { cached: [notification] })
  try {
    await app.waitForFrame("notification body")

    app.reply([nextNotification])
    await app.waitFor(() => app.items().some((item) => item.title === nextNotification.title))
    await app.setup.flush()
    expect(app.setup.captureCharFrame()).toContain("notification body")
    expect(app.items().find((item) => item.title === nextNotification.title)?.read).toBe(false)
    app.api()?.ui.dialog.clear()
    await app.setup.flush()
    await Bun.sleep(50)
    await app.setup.flush()
    expect(app.setup.captureCharFrame()).not.toContain("next body")
    expect(app.items().find((item) => item.title === nextNotification.title)?.read).toBe(false)
  } finally {
    await app.finish()
  }
})

test("the only unread notification is queried after signing and opens after inline startup releases", async () => {
  await using tmp = await tmpdir()
  const seen = {
    ...notification,
    notificationId: "seen",
    title: "Seen notification",
    content: "seen body",
    read: true,
    translations: { en: { title: "Seen notification", content: "seen body" } },
  }
  const app = await startApp(tmp.path, { blocked: true, cached: [seen], signed: false })
  try {
    await app.waitForFrame("SYNC_DONE")
    app.api()?.keymap.dispatchCommand("notification.open")
    await app.setup.flush()
    expect(app.requests()).toBe(0)
    expect(app.items()).toEqual([])
    expect(app.setup.captureCharFrame()).not.toContain("NOTIFICATION_DIALOG")

    app.setAgreement({ accepted: true, upload: { state: "review_required" } })
    await app.setup.flush()
    expect(app.requests()).toBe(0)
    app.setAgreement({ accepted: true, upload: { state: "pending" } })
    await app.waitFor(() => app.requests() === 1)
    app.reply([notification])
    await app.waitFor(() => app.items().length === 2)
    await app.setup.flush()
    expect(app.setup.captureCharFrame()).not.toContain("NOTIFICATION_DIALOG")
    expect(app.items().find((item) => item.title === notification.title)?.read).toBe(false)

    app.setBlocking(false)
    await app.waitForFrame("notification body")
    await app.waitFor(() => app.items().find((item) => item.title === notification.title)?.read === true)
    app.setup.mockInput.pressArrow("left")
    await app.waitForFrame("Seen notification")
    expect(app.setup.captureCharFrame()).not.toContain("notification body")

    app.setAgreement({ accepted: true, upload: { state: "review_required" } })
    await app.waitForFrame("SYNC_DONE")
    expect(app.setup.captureCharFrame()).not.toContain("Seen notification")
    expect(app.items()).toEqual([])
    expect(app.requests()).toBe(1)
  } finally {
    await app.finish()
  }
})

test("multiple unread notifications open the notification list", async () => {
  await using tmp = await tmpdir()
  const another = { ...notification, notificationId: "second", title: "Second unread" }
  const app = await startApp(tmp.path)
  try {
    await app.waitForFrame("SYNC_DONE")
    app.reply([notification, another])
    await app.waitForFrame("Second unread")
    expect(app.setup.captureCharFrame()).not.toContain("notification body")
    expect(app.items().some((item) => item.read)).toBe(false)
  } finally {
    await app.finish()
  }
})

test("language switching closes the old list and shows read and unread notifications in the current language", async () => {
  await using tmp = await tmpdir()
  const shared = {
    ...notification,
    read: true,
    translations: {
      en: { title: "NOTIFICATION_DIALOG", content: "English body" },
      zh: { title: "中文通知", content: "中文正文" },
    },
  }
  const english = {
    ...notification,
    notificationId: "english",
    title: "ENGLISH_ONLY",
    translations: { en: { title: "ENGLISH_ONLY", content: "English only" } },
  }
  const chinese = {
    ...notification,
    notificationId: "chinese",
    title: "CHINESE_ONLY",
    translations: { zh: { title: "CHINESE_ONLY", content: "仅中文" } },
  }
  const app = await startApp(tmp.path, { blocked: true, cached: [shared, english, chinese] })
  try {
    await app.waitFor(() => app.items().length === 2)
    app.reply([])
    app.api()?.keymap.dispatchCommand("notification.open")
    const englishList = await app.waitForFrame("ENGLISH_ONLY")
    expect(englishList).not.toContain("CHINESE_ONLY")
    expect(englishList).toContain("○ NOTIFICATION_DIALOG")
    await changeLanguage("zh")
    await app.waitFor(() => app.items().some((item) => item.title === "CHINESE_ONLY"))
    await app.setup.flush()
    expect(app.setup.captureCharFrame()).not.toContain("ENGLISH_ONLY")
    app.api()?.keymap.dispatchCommand("notification.open")
    const chineseList = await app.waitForFrame("CHINESE_ONLY")
    expect(chineseList).not.toContain("ENGLISH_ONLY")
    expect(chineseList).toContain("○ 中文通知")
    expect(app.items().find((item) => item.notificationId === shared.notificationId)?.read).toBe(true)
    await changeLanguage("en")
    await app.waitFor(() => app.items().some((item) => item.title === "ENGLISH_ONLY"))
    app.api()?.keymap.dispatchCommand("notification.open")
    expect(await app.waitForFrame("ENGLISH_ONLY")).toContain("○ NOTIFICATION_DIALOG")
  } finally {
    await app.finish()
    await changeLanguage("en")
  }
})

test("language switching preserves an in-progress read without querying again", async () => {
  await using tmp = await tmpdir()
  const cached = {
    ...notification,
    translations: {
      en: { title: "NOTIFICATION_DIALOG", content: "English detail" },
      zh: { title: "NOTIFICATION_DIALOG", content: "中文详情" },
    },
  }
  const app = await startApp(tmp.path, { blocked: true, cached: [cached] })
  try {
    await app.waitFor(() => app.items().length === 1)
    app.reply([])
    app.api()?.keymap.dispatchCommand("notification.open")
    await app.waitForFrame("NOTIFICATION_DIALOG")
    await Flock.withLock(`tui-notifications:${notificationCachePath(tmp.path)}`, async () => {
      app.setup.mockInput.pressEnter()
      await app.waitForFrame("English detail")
      await changeLanguage("zh")
      await app.setup.flush()
      expect(app.setup.captureCharFrame()).not.toContain("English detail")
      expect(app.items().map((item) => item.content)).toEqual(["中文详情"])
      expect(app.requests()).toBe(1)
    })
    await app.waitFor(() => app.items().some((item) => item.read))
    app.api()?.keymap.dispatchCommand("notification.open")
    const frame = await app.waitForFrame("○ NOTIFICATION_DIALOG")
    expect(frame).not.toContain("中文详情")
  } finally {
    await app.finish()
    await changeLanguage("en")
  }
})

test("notification command opens the list and allows automatic reminders after closing", async () => {
  await using tmp = await tmpdir()
  const app = await startApp(tmp.path, { cached: [notification], blocked: true })
  try {
    await app.waitForFrame("SYNC_DONE")
    await app.waitFor(() => app.items().length === 1)
    const command = app
      .api()
      ?.keymap.getCommands()
      .find((entry) => entry.name === "notification.open")
    expect(command?.title).toBe("View DevEco Code notifications")
    expect(command?.slashName).toBe("notification")
    expect(command?.slashAliases ?? []).toEqual([])
    app.api()?.keymap.dispatchCommand("notification.open")
    const list = await app.waitForFrame("NOTIFICATION_DIALOG")
    expect(list).not.toContain("notification body")
    expect(app.items().some((item) => item.read)).toBe(false)

    app.setup.mockInput.pressEnter()
    await app.waitForFrame("notification body")

    app.api()?.keymap.dispatchCommand("notification.open")
    await app.setup.flush()
    expect(app.setup.captureCharFrame()).toContain("notification body")

    app.setup.mockInput.pressArrow("left")
    await app.waitForFrame("○ NOTIFICATION_DIALOG")
    app.api()?.ui.dialog.clear()
    app.setBlocking(false)
    app.reply([nextNotification])
    await app.waitForFrame("next body")
    await app.waitFor(() => app.items().find((item) => item.title === nextNotification.title)?.read === true)
  } finally {
    await app.finish()
  }
})
