import { fetchNotifications } from "./client"
import { unreadNotifications, type Notification } from "./model"
import { notificationCachePath, loadNotificationReadIds, markNotificationRead } from "./store"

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
  const readIds = new Set<string>()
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
      if (prompted.has(item.notificationId)) return false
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
        const saved = await loadNotificationReadIds(cacheFile)
        if (disposed) return
        failures = 0
        saved.forEach((id) => readIds.add(id))
        if (requestedLanguage !== language) return
        const unread = unreadNotifications(items, readIds)
        publish({ ...state, items: unread })
        promptUnread(unread)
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
    if (disposed || readIds.has(notificationId)) return
    await markNotificationRead(cacheFile, notificationId)
    if (disposed) return
    readIds.add(notificationId)
    publish({ ...state, items: state.items.filter((item) => !readIds.has(item.notificationId)) })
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
    publish({ items: [], promptVersion: 0 })
  }

  return {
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
