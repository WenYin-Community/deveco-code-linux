import path from "path"
import { Flock } from "@opencode-ai/core/util/flock"
import { readJson, writeJsonAtomic } from "../util/persistence"
import { limitAnnouncementCache, mergeAnnouncements, type Announcement, type AnnouncementCache } from "./model"

export function announcementCachePath(state: string) {
  return path.join(state, "announcements.json")
}

function lockKey(file: string) {
  return `tui-announcements:${file}`
}

function asRecord(value: unknown): Record<string, unknown> {
  return value && typeof value === "object" && !Array.isArray(value) ? (value as Record<string, unknown>) : {}
}

async function readCache(file: string): Promise<AnnouncementCache> {
  const entries = await readJson<unknown>(file).catch((error: unknown) => {
    if (error instanceof SyntaxError || asRecord(error).code === "ENOENT") return
    throw error
  })
  const cache = Object.fromEntries(
    Object.entries(asRecord(entries)).flatMap(([announcementId, value]) => {
      const item = asRecord(value)
      if (!announcementId.trim() || typeof item.read !== "boolean") return []
      if (typeof item.publishTime !== "number" || !Number.isSafeInteger(item.publishTime) || item.publishTime < 0)
        return []
      const translations = Object.entries(asRecord(item.translations)).flatMap(([language, value]) => {
        const translation = asRecord(value)
        if (typeof translation.title !== "string" || typeof translation.content !== "string") return []
        return [[language, { title: translation.title, content: translation.content }] as const]
      })
      if (!translations.length || translations.length !== Object.keys(asRecord(item.translations)).length) return []
      return [
        [
          announcementId,
          { publishTime: item.publishTime, read: item.read, translations: Object.fromEntries(translations) },
        ] as const,
      ]
    }),
  )
  const limited = limitAnnouncementCache(cache)
  if (Object.keys(cache).length > 100) await writeJsonAtomic(file, limited)
  return limited
}

export async function loadAnnouncementCache(file: string) {
  return Flock.withLock(lockKey(file), () => readCache(file))
}

export async function commitAnnouncementResponse(file: string, items: Announcement[], language: string) {
  return Flock.withLock(lockKey(file), async () => {
    const next = mergeAnnouncements(await readCache(file), items, language)
    await writeJsonAtomic(file, next)
    return next
  })
}

export async function markAnnouncementRead(file: string, announcementId: string) {
  return Flock.withLock(lockKey(file), async () => {
    const cache = await readCache(file)
    const item = Object.hasOwn(cache, announcementId) ? cache[announcementId] : undefined
    if (!item) return false
    if (!item.read) {
      cache[announcementId] = { ...item, read: true }
      await writeJsonAtomic(file, cache)
    }
    return true
  })
}
