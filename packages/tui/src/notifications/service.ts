import { fetchNotifications } from "./client"
import { notificationsForLanguage, type Notification, type NotificationCache } from "./model"
import { notificationCachePath, commitNotificationResponse, loadNotificationCache, markNotificationRead } from "./store"

export interface NotificationState {
  items: Notification[]
  promptVersion: number
}

const backoff = [30_000, 60_000, 120_000, 300_000]

export function createNotificationService(input: {
  stateDir: string
  language: string
  onChange: (state: NotificationState) => void
  fetcher?: (signal: AbortSignal, language: string) => Promise<Notification[]>
}) {
  const cacheFile = notificationCachePath(input.stateDir)
  const fetcher = input.fetcher ?? fetchNotifications
  let language = input.language
  let cache: NotificationCache = {}
  const prompted = new Set<string>()
  let state: NotificationState = { items: [], promptVersion: 0 }
  let inflight: Promise<void> | undefined
  let timer: ReturnType<typeof setTimeout> | undefined
  let controller: AbortController | undefined
  let failures = 0
  let disposed = false

  function publish(next: NotificationState) {
    if (disposed) return
    state = next
    input.onChange(next)
  }

  function promptUnread(items: Notification[]) {
    const fresh = items.filter((item) => {
      if (item.read || prompted.has(item.notificationId)) return false
      prompted.add(item.notificationId)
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
    const loaded = await loadNotificationCache(cacheFile)
    if (disposed) return
    cache = loaded
    publish({
      items: notificationsForLanguage(cache, language),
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
        const persisted = await commitNotificationResponse(cacheFile, items, requestedLanguage)
        if (disposed) return
        failures = 0
        // A read can reach the UI while a refresh is resuming after releasing the file lock.
        cache = Object.fromEntries(
          Object.entries(persisted).map(([notificationId, item]) => [
            notificationId,
            cache[notificationId]?.read ? { ...item, read: true } : item,
          ]),
        )
        prompted.forEach((notificationId) => {
          if (!Object.hasOwn(cache, notificationId)) prompted.delete(notificationId)
        })
        const merged = notificationsForLanguage(cache, language)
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

  async function markRead(notificationId: string) {
    if (disposed || cache[notificationId]?.read) return
    if (!(await markNotificationRead(cacheFile, notificationId)) || disposed) return
    if (Object.hasOwn(cache, notificationId)) cache[notificationId] = { ...cache[notificationId]!, read: true }
    publish({
      ...state,
      items: notificationsForLanguage(cache, language),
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
    publish({ items: notificationsForLanguage(cache, language), promptVersion: 0 })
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
