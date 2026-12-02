export interface Announcement {
  announcementId: string
  title: string
  content: string
  publishTime: number
  read: boolean
}

export interface CachedAnnouncement {
  publishTime: number
  read: boolean
  translations: Record<string, Pick<Announcement, "title" | "content">>
}

export type AnnouncementCache = Record<string, CachedAnnouncement>

export function normalizeResponse(payload: unknown): Announcement[] | undefined {
  if (!payload || typeof payload !== "object") return
  const record = payload as Record<string, unknown>
  if (record.code !== 200 || !Array.isArray(record.body)) return
  const items = record.body.map(parseAnnouncement).filter((item) => item !== undefined)
  if (items.length !== record.body.length) return
  return items.map((item) => ({ ...item, read: false }))
}

export function mergeAnnouncements(current: AnnouncementCache, incoming: Announcement[], language: string) {
  const merged = new Map(Object.entries(current))
  incoming.forEach((item) => {
    const previous = merged.get(item.announcementId)
    merged.set(item.announcementId, {
      publishTime: item.publishTime,
      read: previous?.read === true || item.read,
      translations: {
        ...previous?.translations,
        [language]: { title: item.title, content: item.content },
      },
    })
  })
  return limitAnnouncementCache(Object.fromEntries(merged))
}

export function limitAnnouncementCache(cache: AnnouncementCache): AnnouncementCache {
  return Object.fromEntries(
    Object.entries(cache)
      .sort(([a, left], [b, right]) => right.publishTime - left.publishTime || (a < b ? -1 : a > b ? 1 : 0))
      .slice(0, 100),
  )
}

export function announcementsForLanguage(cache: AnnouncementCache, language: string) {
  return sortAnnouncements(
    Object.entries(cache).flatMap(([announcementId, item]) => {
      const translation = Object.hasOwn(item.translations, language) ? item.translations[language] : undefined
      return translation ? [{ announcementId, ...translation, publishTime: item.publishTime, read: item.read }] : []
    }),
  )
}

export function sortAnnouncements<T extends Pick<Announcement, "title" | "publishTime">>(items: T[]) {
  return [...items].sort(
    (a, b) => b.publishTime - a.publishTime || (a.title < b.title ? -1 : a.title > b.title ? 1 : 0),
  )
}

function parseAnnouncement(value: unknown) {
  if (!value || typeof value !== "object") return
  const record = value as Record<string, unknown>
  if (typeof record.announcementId !== "string" || !record.announcementId.trim()) return
  if (typeof record.title !== "string" || typeof record.content !== "string") return
  if (typeof record.publishTime !== "number" || !Number.isSafeInteger(record.publishTime) || record.publishTime < 0)
    return
  return {
    announcementId: record.announcementId,
    title: record.title,
    content: record.content,
    publishTime: record.publishTime,
  }
}
