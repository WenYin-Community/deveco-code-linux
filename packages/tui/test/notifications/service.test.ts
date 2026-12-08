import { beforeEach, describe, expect, jest, test } from "bun:test"
import { mkdtemp } from "fs/promises"
import os from "os"
import path from "path"
import { Flock } from "@opencode-ai/core/util/flock"
import type { Notification } from "../../src/notifications/model"
import { createNotificationService } from "../../src/notifications/service"
import { notificationCachePath, loadNotificationReadIds } from "../../src/notifications/store"

let scenario = "single"
let requests = 0
const firstNotification = { notificationId: "one", title: "one", content: "first", publishTime: 1 }

beforeEach(() => {
  scenario = "single"
  requests = 0
})

async function setup() {
  const dir = await mkdtemp(path.join(os.tmpdir(), "ann-service-"))
  Flock.setGlobal({ state: dir })
  const cacheFile = notificationCachePath(dir)
  const changes: number[] = []
  const service = createNotificationService({
    stateDir: dir,
    language: "en",
    onChange: (state) => changes.push(state.promptVersion),
    fetcher: async () => {
      requests++
      if (scenario === "failure") throw new Error("Notification request failed")
      if (scenario === "update") return [{ ...firstNotification, content: "new body" }]
      if (scenario === "batch")
        return [{ ...firstNotification, notificationId: "two", content: "second", publishTime: 2 }]
      return [firstNotification]
    },
  })
  return { service, cacheFile, changes }
}

function deferred<T>() {
  let resolve!: (value: T) => void
  const promise = new Promise<T>((done) => {
    resolve = done
  })
  return { promise, resolve }
}

function controllableFetcher() {
  const started = deferred<void>()
  const result = deferred<Notification[]>()
  return {
    started: started.promise,
    resolve: result.resolve,
    fetcher: async () => {
      started.resolve()
      return result.promise
    },
  }
}

describe("notification service", () => {
  test("language changes preserve the scheduled query and use the new language on its next run", async () => {
    const dir = await mkdtemp(path.join(os.tmpdir(), "ann-language-timer-"))
    Flock.setGlobal({ state: dir })
    const scheduled: (() => void)[] = []
    const languages: string[] = []
    const translated = deferred<void>()
    const originalSetTimeout = globalThis.setTimeout
    const timeoutSpy = jest.spyOn(globalThis, "setTimeout").mockImplementation(((
      handler: (...args: unknown[]) => void,
      timeout?: number,
      ...args: unknown[]
    ) => {
      const handle = Reflect.apply(originalSetTimeout, globalThis, [handler, timeout, ...args]) as ReturnType<
        typeof setTimeout
      >
      if (typeof timeout === "number" && timeout >= 30_000)
        scheduled.push(() => {
          clearTimeout(handle)
          handler(...args)
        })
      return handle
    }) as unknown as typeof setTimeout)
    const service = createNotificationService({
      stateDir: dir,
      language: "en",
      onChange: (state) => {
        if (state.items.some((item) => item.notificationId === "zh-only")) translated.resolve()
      },
      fetcher: async (_signal, language) => {
        languages.push(language)
        if (language === "en") return [firstNotification]
        return [
          { ...firstNotification, title: "已读通知", content: "已读正文" },
          { ...firstNotification, notificationId: "zh-only", title: "新通知", content: "中文" },
        ]
      },
    })
    try {
      await service.refresh()
      await service.markRead(firstNotification.notificationId)
      expect(scheduled).toHaveLength(1)
      service.setLanguage("zh")
      expect(languages).toEqual(["en"])
      expect(scheduled).toHaveLength(1)
      expect(service.state.items).toEqual([])
      scheduled[0]!()
      await translated.promise
      expect(languages).toEqual(["en", "zh"])
      expect(service.state.items.map((item) => item.notificationId)).toEqual(["zh-only"])
      expect(await Bun.file(notificationCachePath(dir)).json()).toEqual(["one"])
    } finally {
      service.stop()
      timeoutSpy.mockRestore()
    }
  })

  test("an in-flight query keeps its request language when the displayed language changes", async () => {
    const dir = await mkdtemp(path.join(os.tmpdir(), "ann-language-flight-"))
    Flock.setGlobal({ state: dir })
    const pending = controllableFetcher()
    const service = createNotificationService({
      stateDir: dir,
      language: "en",
      onChange: () => {},
      fetcher: pending.fetcher,
    })
    try {
      const refresh = service.refresh()
      await pending.started
      service.setLanguage("zh")
      pending.resolve([firstNotification])
      await refresh
      expect(service.state.items).toEqual([])
      expect(await Bun.file(notificationCachePath(dir)).exists()).toBe(false)
    } finally {
      service.stop()
    }
  })
  test("hides read notifications on refresh and prompts for a new notification", async () => {
    const { service, cacheFile } = await setup()
    await service.refresh()
    const original = service.state.items[0]!
    await service.markRead(original.notificationId)
    service.ackPrompt(service.state.promptVersion)

    scenario = "update"
    await service.refresh()
    expect(service.state.items).toEqual([])
    expect(service.state.promptVersion).toBe(0)

    scenario = "batch"
    await service.refresh()
    expect(service.state.items.map((item) => item.notificationId)).toEqual(["two"])
    expect(service.state.promptVersion).toBeGreaterThan(0)
    expect(await loadNotificationReadIds(cacheFile)).toEqual(new Set([original.notificationId]))
    service.stop()
  })

  test("coalesces concurrent refreshes into one request", async () => {
    const { service } = await setup()
    await Promise.all([service.refresh(), service.refresh(), service.refresh()])
    expect(requests).toBe(1)
    service.stop()
  })

  test("keeps the last successful result in memory when the request fails", async () => {
    const { service, cacheFile, changes } = await setup()
    await service.refresh()
    const items = service.state.items
    const previousChanges = changes.length
    scenario = "failure"
    await service.refresh()
    expect(changes).toHaveLength(previousChanges)
    expect(service.state.items).toEqual(items)
    expect(await Bun.file(cacheFile).exists()).toBe(false)
    service.stop()
  })

  test("does not prompt again for a notification already shown in this session", async () => {
    const { service } = await setup()
    await service.refresh()
    const first = service.state.promptVersion
    expect(first).toBeGreaterThan(0)
    service.ackPrompt(first)
    await service.refresh()
    expect(service.state.promptVersion).toBe(0)
    service.stop()
  })

  test("discards a response that resolves after stop", async () => {
    const dir = await mkdtemp(path.join(os.tmpdir(), "ann-service-"))
    Flock.setGlobal({ state: dir })
    const cacheFile = notificationCachePath(dir)
    const fetch = controllableFetcher()
    const service = createNotificationService({
      stateDir: dir,
      language: "en",
      onChange: () => {},
      fetcher: fetch.fetcher,
    })
    const refresh = service.refresh()
    await fetch.started
    service.stop()
    fetch.resolve([firstNotification])
    await refresh
    expect(service.state.items).toEqual([])
    expect(await Bun.file(cacheFile).exists()).toBe(false)
  })
})
