import path from "path"
import { Flock } from "@opencode-ai/core/util/flock"
import { readJson, writeJsonAtomic } from "../util/persistence"

export function notificationCachePath(state: string) {
  return path.join(state, "notifications.json")
}

function lockKey(file: string) {
  return `tui-notifications:${file}`
}

async function readReadIds(file: string) {
  const document = await readJson<unknown>(file).catch((error: unknown) => {
    if (error instanceof Error && "code" in error && error.code === "ENOENT") return
    if (error instanceof SyntaxError) return
    throw error
  })
  if (!Array.isArray(document)) return new Set<string>()
  return new Set(document.filter((id): id is string => typeof id === "string" && id.trim().length > 0))
}

export async function loadNotificationReadIds(file: string) {
  return Flock.withLock(lockKey(file), () => readReadIds(file))
}

export async function markNotificationRead(file: string, notificationId: string) {
  return Flock.withLock(lockKey(file), async () => {
    const ids = await readReadIds(file)
    if (ids.has(notificationId)) return
    ids.add(notificationId)
    await writeJsonAtomic(file, [...ids])
  })
}
