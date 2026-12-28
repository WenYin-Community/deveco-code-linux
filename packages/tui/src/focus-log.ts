import { appendFileSync, mkdirSync } from "node:fs"
import path from "node:path"
import { Global } from "@opencode-ai/core/global"

export type FocusState = "unknown" | "focused" | "blurred"

export interface FocusLog {
  record(focus: FocusState, detail: string): void
  // Log each delivery attempt, even when focus is unchanged.
  diagnostic?(detail: string): void
  note?(detail: string): void
}

// Limit bursts from rapid focus changes and report dropped entries on the next write.
export const FOCUS_LOG_MAX_PER_WINDOW = 20
export const FOCUS_LOG_WINDOW_MS = 10_000
export const FOCUS_LOG_MAX_LINES = 2000

export function createFocusLog(options: { file?: string; now?: () => number } = {}): FocusLog {
  const file = options.file ?? path.join(Global.Path.log, "deveco.log")
  const now = options.now ?? Date.now
  let last: FocusState | undefined
  let windowStart = Number.NEGATIVE_INFINITY
  let windowCount = 0
  let written = 0
  let suppressed = 0
  let muted = false
  let directoryReady = false

  function write(at: number, line: string) {
    try {
      ensureDirectory()
      appendFileSync(file, line)
    } catch {
      // Diagnostics must never break notification delivery.
    }
  }

  function ensureDirectory() {
    if (directoryReady) return
    mkdirSync(path.dirname(file), { recursive: true })
    directoryReady = true
  }

  // Focus, delivery and registration logs share both limits.
  function reserve(at: number) {
    if (at - windowStart >= FOCUS_LOG_WINDOW_MS) {
      windowStart = at
      windowCount = 0
    }
    const suffix = suppressed > 0 ? ` suppressed=${suppressed}` : ""
    if (written >= FOCUS_LOG_MAX_LINES) {
      muteOnce(at)
      return { allowed: false, suffix }
    }
    if (windowCount >= FOCUS_LOG_MAX_PER_WINDOW) {
      suppressed++
      return { allowed: false, suffix }
    }
    windowCount++
    written++
    suppressed = 0
    return { allowed: true, suffix }
  }

  function recordFocus(focus: FocusState, detail: string) {
    if (focus === last) return
    last = focus
    const at = now()
    const { allowed, suffix } = reserve(at)
    if (!allowed) return
    write(at, `${prefix(at)} message="attention focus" focus=${focus}${suffix} ${detail}\n`)
  }

  function recordDiagnostic(detail: string) {
    const at = now()
    const { allowed, suffix } = reserve(at)
    if (!allowed) return
    write(at, `${prefix(at)} message="attention delivery"${suffix} ${detail}\n`)
  }

  function recordNote(detail: string) {
    const at = now()
    const { allowed, suffix } = reserve(at)
    if (!allowed) return
    write(at, `${prefix(at)} message="attention aumid"${suffix} ${detail}\n`)
  }

  function muteOnce(at: number) {
    if (muted) return
    muted = true
    write(at, `${prefix(at)} message="attention log muted" suppressed=${suppressed}\n`)
  }

  return { record: recordFocus, diagnostic: recordDiagnostic, note: recordNote }
}

function prefix(at: number) {
  return `timestamp="${formatTimestamp(at)}" level=INFO run=tui pid=${process.pid}`
}

// Matches the server logger's "YYYY-MM-DD HH:mm:ss" local-time format.
function formatTimestamp(at: number) {
  const date = new Date(at)
  const pad = (value: number) => String(value).padStart(2, "0")
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} ${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`
}
