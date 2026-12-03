export interface Notification {
  notificationId: string
  title: string
  content: string
  publishTime: number
  read: boolean
}

export interface CachedNotification {
  publishTime: number
  read: boolean
  translations: Record<string, Pick<Notification, "title" | "content">>
}

export type NotificationCache = Record<string, CachedNotification>

export function normalizeResponse(payload: unknown): Notification[] | undefined {
  if (!payload || typeof payload !== "object") return
  const record = payload as Record<string, unknown>
  if (record.code !== 200 || !Array.isArray(record.body)) return
  const items = record.body.map(parseNotification).filter((item) => item !== undefined)
  if (items.length !== record.body.length) return
  return items.map((item) => ({ ...item, read: false }))
}

export function mergeNotifications(current: NotificationCache, incoming: Notification[], language: string) {
  const merged = new Map(Object.entries(current))
  incoming.forEach((item) => {
    const previous = merged.get(item.notificationId)
    merged.set(item.notificationId, {
      publishTime: item.publishTime,
      read: previous?.read === true || item.read,
      translations: {
        ...previous?.translations,
        [language]: { title: item.title, content: item.content },
      },
    })
  })
  return limitNotificationCache(Object.fromEntries(merged))
}

export function limitNotificationCache(cache: NotificationCache): NotificationCache {
  return Object.fromEntries(
    Object.entries(cache)
      .sort(([a, left], [b, right]) => right.publishTime - left.publishTime || (a < b ? -1 : a > b ? 1 : 0))
      .slice(0, 100),
  )
}

export function notificationsForLanguage(cache: NotificationCache, language: string) {
  return sortNotifications(
    Object.entries(cache).flatMap(([notificationId, item]) => {
      const translation = Object.hasOwn(item.translations, language) ? item.translations[language] : undefined
      return translation ? [{ notificationId, ...translation, publishTime: item.publishTime, read: item.read }] : []
    }),
  )
}

export function sortNotifications<T extends Pick<Notification, "title" | "publishTime">>(items: T[]) {
  return [...items].sort(
    (a, b) => b.publishTime - a.publishTime || (a.title < b.title ? -1 : a.title > b.title ? 1 : 0),
  )
}

function parseNotification(value: unknown) {
  if (!value || typeof value !== "object") return
  const record = value as Record<string, unknown>
  if (typeof record.notificationId !== "string" || !record.notificationId.trim()) return
  if (typeof record.title !== "string" || typeof record.content !== "string") return
  if (typeof record.publishTime !== "number" || !Number.isSafeInteger(record.publishTime) || record.publishTime < 0)
    return
  return {
    notificationId: record.notificationId,
    title: record.title,
    content: record.content,
    publishTime: record.publishTime,
  }
}
