import { readlinkSync } from "node:fs"
import os from "node:os"
import { Option, Schema } from "effect"

// Containers can share the lock directory and hostname but see different PIDs.
export const pidNamespace = (() => {
  if (process.platform !== "linux") return
  try {
    return readlinkSync("/proc/self/ns/pid")
  } catch {
    return undefined
  }
})()

export const LockMetaJson = Schema.fromJsonString(
  Schema.Struct({
    token: Schema.String,
    pid: Schema.Number,
    hostname: Schema.String,
    createdAt: Schema.String,
    pidNamespace: Schema.optional(Schema.String),
  }),
)

const decode = Schema.decodeUnknownOption(LockMetaJson)

// Compare the full owner record and heartbeat again under the breaker.
export function deadOwnerKey(raw: string, heartbeat: number) {
  const owner = Option.getOrUndefined(decode(raw))
  if (!owner?.token || !owner.hostname || owner.hostname !== os.hostname()) return
  if (owner.pidNamespace !== pidNamespace || (process.platform === "linux" && !pidNamespace)) return
  if (!Number.isFinite(Date.parse(owner.createdAt))) return
  const pid = owner.pid
  if (!Number.isSafeInteger(pid) || pid <= 0 || pid > 0x7fffffff || pid === process.pid) return

  try {
    process.kill(pid, 0)
  } catch (error) {
    // EPERM and other errors do not establish that the owner exited.
    if (error instanceof Error && "code" in error && error.code === "ESRCH") return `${heartbeat}:${raw}`
  }
}
