import path from "path"
import { Flock } from "@opencode-ai/core/util/flock"
import { readJson, writeJsonAtomic } from "../util/persistence"
import { limitNotificationCache, mergeNotifications, type Notification, type NotificationCache } from "./model"

export function notificationCachePath(state: string) {
  return path.join(state, "notifications.json")
}

function lockKey(file: string) {
  return `tui-notifications:${file}`
}

function asRecord(value: unknown): Record<string, unknown> {
  return value && typeof value === "object" && !Array.isArray(value) ? (value as Record<string, unknown>) : {}
}

async function readCache(file: string): Promise<NotificationCache> {
  const entries = await readJson<unknown>(file).catch((error: unknown) => {
    if (error instanceof SyntaxError || asRecord(error).code === "ENOENT") return
    throw error
  })
  const cache = Object.fromEntries(
    Object.entries(asRecord(entries)).flatMap(([notificationId, value]) => {
      const item = asRecord(value)
      if (!notificationId.trim() || typeof item.read !== "boolean") return []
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
          notificationId,
          { publishTime: item.publishTime, read: item.read, translations: Object.fromEntries(translations) },
        ] as const,
      ]
    }),
  )
  const limited = limitNotificationCache(cache)
  if (Object.keys(cache).length > 100) await writeJsonAtomic(file, limited)
  return limited
}

export async function loadNotificationCache(file: string) {
  return Flock.withLock(lockKey(file), () => readCache(file))
}

export async function commitNotificationResponse(file: string, items: Notification[], language: string) {
  return Flock.withLock(lockKey(file), async () => {
    const next = mergeNotifications(await readCache(file), items, language)
    await writeJsonAtomic(file, next)
    return next
  })
}

export async function markNotificationRead(file: string, notificationId: string) {
  return Flock.withLock(lockKey(file), async () => {
    const cache = await readCache(file)
    const item = Object.hasOwn(cache, notificationId) ? cache[notificationId] : undefined
    if (!item) return false
    if (!item.read) {
      cache[notificationId] = { ...item, read: true }
      await writeJsonAtomic(file, cache)
    }
    return true
  })
}
