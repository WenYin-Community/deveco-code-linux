import { beforeEach, describe, expect, jest, test } from "bun:test"
import { mkdtemp } from "fs/promises"
import os from "os"
import path from "path"
import { Flock } from "@opencode-ai/core/util/flock"
import { announcementsForLanguage, type Announcement } from "../../src/announcements/model"
import { createAnnouncementService } from "../../src/announcements/service"
import { announcementCachePath, loadAnnouncementCache } from "../../src/announcements/store"

let scenario = "single"
let requests = 0
const firstAnnouncement = { announcementId: "one", title: "one", content: "first", publishTime: 1, read: false }

beforeEach(() => {
  scenario = "single"
  requests = 0
})

async function setup() {
  const dir = await mkdtemp(path.join(os.tmpdir(), "ann-service-"))
  Flock.setGlobal({ state: dir })
  const cacheFile = announcementCachePath(dir)
  const changes: number[] = []
  const service = createAnnouncementService({
    stateDir: dir,
    language: "en",
    onChange: (state) => changes.push(state.promptVersion),
    fetcher: async () => {
      requests++
      if (scenario === "failure") throw new Error("Announcement request failed")
      if (scenario === "update") return [{ ...firstAnnouncement, content: "new body" }]
      if (scenario === "batch")
        return [{ ...firstAnnouncement, announcementId: "two", content: "second", publishTime: 2 }]
      return [firstAnnouncement]
    },
  })
  await service.start()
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
  const result = deferred<Announcement[]>()
  return {
    started: started.promise,
    resolve: result.resolve,
    fetcher: async () => {
      started.resolve()
      return result.promise
    },
  }
}

describe("announcement service", () => {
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
    const service = createAnnouncementService({
      stateDir: dir,
      language: "en",
      onChange: (state) => {
        if (state.items.some((item) => item.content === "中文")) translated.resolve()
      },
      fetcher: async (_signal, language) => {
        languages.push(language)
        return [{ ...firstAnnouncement, content: language === "zh" ? "中文" : "first" }]
      },
    })
    try {
      await service.start()
      await service.refresh()
      await service.markRead(firstAnnouncement.announcementId)
      expect(scheduled).toHaveLength(1)
      service.setLanguage("zh")
      expect(languages).toEqual(["en"])
      expect(scheduled).toHaveLength(1)
      expect(service.state.items).toEqual([])
      scheduled[0]!()
      await translated.promise
      expect(languages).toEqual(["en", "zh"])
      expect(service.state.items).toEqual([{ ...firstAnnouncement, content: "中文", read: true }])
      expect(service.state.promptVersion).toBe(0)
      expect(await loadAnnouncementCache(announcementCachePath(dir))).toEqual({
        one: {
          publishTime: 1,
          read: true,
          translations: { en: { title: "one", content: "first" }, zh: { title: "one", content: "中文" } },
        },
      })
    } finally {
      service.stop()
      timeoutSpy.mockRestore()
    }
  })

  test("an in-flight query keeps its request language when the displayed language changes", async () => {
    const dir = await mkdtemp(path.join(os.tmpdir(), "ann-language-flight-"))
    Flock.setGlobal({ state: dir })
    const pending = controllableFetcher()
    const service = createAnnouncementService({
      stateDir: dir,
      language: "en",
      onChange: () => {},
      fetcher: pending.fetcher,
    })
    try {
      await service.start()
      const refresh = service.refresh()
      await pending.started
      service.setLanguage("zh")
      pending.resolve([firstAnnouncement])
      await refresh
      expect(service.state.items).toEqual([])
      expect(await loadAnnouncementCache(announcementCachePath(dir))).toEqual({
        one: { publishTime: 1, read: false, translations: { en: { title: "one", content: "first" } } },
      })
    } finally {
      service.stop()
    }
  })
  test("updates content without prompting for a read announcementId and prompts for a new announcementId", async () => {
    const { service, cacheFile } = await setup()
    await service.refresh()
    const original = service.state.items[0]!
    await service.markRead(original.announcementId)
    service.ackPrompt(service.state.promptVersion)

    scenario = "update"
    await service.refresh()
    expect(service.state.items).toEqual([{ ...original, content: "new body", read: true }])
    expect(service.state.promptVersion).toBe(0)

    scenario = "batch"
    await service.refresh()
    expect(service.state.items.map((item) => item.publishTime)).toEqual([2, 1])
    expect(service.state.items[1]).toEqual({ ...original, content: "new body", read: true })
    expect(service.state.items[0]?.read).toBe(false)
    expect(service.state.promptVersion).toBeGreaterThan(0)
    const saved = await loadAnnouncementCache(cacheFile)
    expect(announcementsForLanguage(saved, "en")).toEqual(service.state.items)
    service.stop()
  })

  test("coalesces concurrent refreshes into one request", async () => {
    const { service } = await setup()
    await Promise.all([service.refresh(), service.refresh(), service.refresh()])
    expect(requests).toBe(1)
    service.stop()
  })

  test("keeps the last successful cache when the request fails", async () => {
    const { service, cacheFile, changes } = await setup()
    await service.refresh()
    const cached = await loadAnnouncementCache(cacheFile)
    const previousChanges = changes.length
    scenario = "failure"
    await service.refresh()
    expect(changes).toHaveLength(previousChanges)
    expect(service.state.items).toEqual(announcementsForLanguage(cached, "en"))
    expect(await loadAnnouncementCache(cacheFile)).toEqual(cached)
    service.stop()
  })

  test("does not prompt again for an announcement already shown in this session", async () => {
    const { service } = await setup()
    await service.refresh()
    const first = service.state.promptVersion
    expect(first).toBeGreaterThan(0)
    service.ackPrompt(first)
    await service.refresh()
    expect(service.state.promptVersion).toBe(0)
    service.stop()
  })

  test("does not persist a response that resolves after stop", async () => {
    const dir = await mkdtemp(path.join(os.tmpdir(), "ann-service-"))
    Flock.setGlobal({ state: dir })
    const cacheFile = announcementCachePath(dir)
    const fetch = controllableFetcher()
    const service = createAnnouncementService({
      stateDir: dir,
      language: "en",
      onChange: () => {},
      fetcher: fetch.fetcher,
    })
    await service.start()
    const refresh = service.refresh()
    await fetch.started
    service.stop()
    fetch.resolve([firstAnnouncement])
    await refresh
    expect(await loadAnnouncementCache(cacheFile)).toEqual({})
  })
})
