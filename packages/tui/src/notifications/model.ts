export interface Notification {
  notificationId: string
  title: string
  content: string
  publishTime: number
}

export function normalizeResponse(payload: unknown): Notification[] | undefined {
  if (!payload || typeof payload !== "object") return
  const record = payload as Record<string, unknown>
  if (record.code !== 200 || !Array.isArray(record.body)) return
  const items = record.body.map(parseNotification).filter((item) => item !== undefined)
  if (items.length !== record.body.length) return
  return items
}

export function unreadNotifications(items: Notification[], readIds: ReadonlySet<string>) {
  const unread = new Map(
    items.filter((item) => !readIds.has(item.notificationId)).map((item) => [item.notificationId, item]),
  )
  return [...unread.values()]
    .sort((a, b) => b.publishTime - a.publishTime || (a.title < b.title ? -1 : a.title > b.title ? 1 : 0))
    .slice(0, 100)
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
