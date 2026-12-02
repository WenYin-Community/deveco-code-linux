import { fetchAnnouncements } from "./client"
import { announcementsForLanguage, type Announcement, type AnnouncementCache } from "./model"
import { announcementCachePath, commitAnnouncementResponse, loadAnnouncementCache, markAnnouncementRead } from "./store"

export interface AnnouncementState {
  items: Announcement[]
  promptVersion: number
}

const backoff = [30_000, 60_000, 120_000, 300_000]

export function createAnnouncementService(input: {
  stateDir: string
  language: string
  onChange: (state: AnnouncementState) => void
  fetcher?: (signal: AbortSignal, language: string) => Promise<Announcement[]>
}) {
  const cacheFile = announcementCachePath(input.stateDir)
  const fetcher = input.fetcher ?? fetchAnnouncements
  let language = input.language
  let cache: AnnouncementCache = {}
  const prompted = new Set<string>()
  let state: AnnouncementState = { items: [], promptVersion: 0 }
  let inflight: Promise<void> | undefined
  let timer: ReturnType<typeof setTimeout> | undefined
  let controller: AbortController | undefined
  let failures = 0
  let disposed = false

  function publish(next: AnnouncementState) {
    if (disposed) return
    state = next
    input.onChange(next)
  }

  function promptUnread(items: Announcement[]) {
    const fresh = items.filter((item) => {
      if (item.read || prompted.has(item.announcementId)) return false
      prompted.add(item.announcementId)
      return true
    })
    if (fresh.length === 0) return
    publish({ ...state, promptVersion: state.promptVersion + 1 })
  }

  function schedule() {
    if (disposed) return
    if (timer) {
      clearTimeout(timer)
      timer = undefined
    }
    const delay = failures > 0 ? backoff[Math.min(failures - 1, backoff.length - 1)]! : 30 * 60_000
    timer = setTimeout(
      () => {
        timer = undefined
        void refresh()
      },
      delay + Math.random() * 1000,
    )
  }

  async function start() {
    const loaded = await loadAnnouncementCache(cacheFile)
    if (disposed) return
    cache = loaded
    publish({
      items: announcementsForLanguage(cache, language),
      promptVersion: 0,
    })
    promptUnread(state.items)
  }

  function refresh() {
    if (disposed) return Promise.resolve()
    if (inflight) return inflight
    const active = new AbortController()
    const requestedLanguage = language
    controller = active
    const timeout = setTimeout(() => active.abort(), 10_000)
    inflight = Promise.resolve()
      .then(async () => {
        if (disposed) return
        const items = await fetcher(active.signal, requestedLanguage)
        if (disposed) return
        const persisted = await commitAnnouncementResponse(cacheFile, items, requestedLanguage)
        if (disposed) return
        failures = 0
        // A read can reach the UI while a refresh is resuming after releasing the file lock.
        cache = Object.fromEntries(
          Object.entries(persisted).map(([announcementId, item]) => [
            announcementId,
            cache[announcementId]?.read ? { ...item, read: true } : item,
          ]),
        )
        prompted.forEach((announcementId) => {
          if (!Object.hasOwn(cache, announcementId)) prompted.delete(announcementId)
        })
        const merged = announcementsForLanguage(cache, language)
        publish({
          ...state,
          items: merged,
        })
        promptUnread(merged)
      })
      .catch(() => {
        if (!disposed) failures++
      })
      .finally(() => {
        clearTimeout(timeout)
        controller = undefined
        inflight = undefined
        schedule()
      })
    return inflight
  }

  async function markRead(announcementId: string) {
    if (disposed || cache[announcementId]?.read) return
    if (!(await markAnnouncementRead(cacheFile, announcementId)) || disposed) return
    if (Object.hasOwn(cache, announcementId)) cache[announcementId] = { ...cache[announcementId]!, read: true }
    publish({
      ...state,
      items: announcementsForLanguage(cache, language),
    })
  }

  function ackPrompt(version: number) {
    if (disposed || state.promptVersion !== version) return
    publish({ ...state, promptVersion: 0 })
  }

  function stop() {
    disposed = true
    if (timer) clearTimeout(timer)
    controller?.abort()
  }

  function setLanguage(next: string) {
    if (disposed || language === next) return
    language = next
    publish({ items: announcementsForLanguage(cache, language), promptVersion: 0 })
  }

  return {
    start,
    refresh,
    markRead,
    ackPrompt,
    stop,
    setLanguage,
    get state() {
      return state
    },
  }
}
