import fs from "fs/promises"

export interface RetryOptions {
  attempts?: number
  delay?: number
  factor?: number
  maxDelay?: number
  retryIf?: (error: unknown) => boolean
}

const TRANSIENT_MESSAGES = [
  "load failed",
  "network connection was lost",
  "network request failed",
  "failed to fetch",
  "econnreset",
  "econnrefused",
  "etimedout",
  "socket hang up",
]

function isTransientError(error: unknown): boolean {
  if (!error) return false
  // oxlint-disable-next-line no-base-to-string -- error is unknown, intentional coercion for message matching
  const message = String(error instanceof Error ? error.message : error).toLowerCase()
  return TRANSIENT_MESSAGES.some((m) => message.includes(m))
}

export async function retry<T>(fn: () => Promise<T>, options: RetryOptions = {}): Promise<T> {
  const { attempts = 3, delay = 500, factor = 2, maxDelay = 10000, retryIf = isTransientError } = options

  let lastError: unknown
  for (let attempt = 0; attempt < attempts; attempt++) {
    try {
      return await fn()
    } catch (error) {
      lastError = error
      if (attempt === attempts - 1 || !retryIf(error)) throw error
      const wait = Math.min(delay * Math.pow(factor, attempt), maxDelay)
      await new Promise((resolve) => setTimeout(resolve, wait))
    }
  }
  throw lastError
}

/**
 * Atomically publish a fully written file, tolerating transient Windows sharing violations.
 * A lock-free reader can briefly hold the destination open; bounded retry keeps the writer
 * from failing the whole privacy/update operation while preserving the original on errors.
 */
export async function renameWithRetry(source: string, destination: string): Promise<void> {
  await retry(() => fs.rename(source, destination), {
    attempts: 25,
    delay: 2,
    factor: 1.25,
    maxDelay: 20,
    retryIf: (error) => {
      if (process.platform !== "win32") return false
      const code = typeof error === "object" && error !== null && "code" in error ? (error as { code?: unknown }).code : undefined
      return code === "EPERM" || code === "EACCES" || code === "EBUSY"
    },
  })
}
