/**
 * Guard for the automatic memory background tasks (extraction, dream, skill review).
 *
 * Those tasks are fire-and-forget: `session.promptAsync` only accepts the request, so
 * the real outcome arrives later as a `session.error` / `session.idle` pair on the
 * forked child session. Tracking that outcome keeps two failure modes out of the user's
 * way:
 *
 * - When the account is out of credits every automatic request is bound to fail, so the
 *   pipeline pauses (`credit_paused`) instead of spending one doomed request per turn.
 *   Only a successful user turn clears the pause — a manual /dream that succeeds while
 *   paused must not, or the pause would flap on every background run.
 * - A failed task stays failed: the next idle must not treat it as a successful
 *   completion. It is not retried either — there is no cooldown and no backoff; the
 *   failure is recorded for logs/observability and the next natural trigger (the next
 *   turn's idle) decides again.
 *
 * State is in memory and keyed by memory root (one per project): after a restart the
 * pipeline starts from "succeeded" and schedules normally.
 */
import { logger } from "./logger"

export type BackgroundTaskState = "running" | "succeeded" | "failed" | "credit_paused"

export interface BackgroundTaskStatus {
  state: BackgroundTaskState
  /** When the state last changed (epoch ms). */
  updatedAt: number
  /** Why the task failed / why the breaker opened. Log-only, never user-facing. */
  reason?: string
}

const statusByMemoryRoot = new Map<string, BackgroundTaskStatus>()

const SUCCEEDED: BackgroundTaskStatus = { state: "succeeded", updatedAt: 0 }

export function getBackgroundTaskStatus(memoryRoot: string): BackgroundTaskStatus {
  return statusByMemoryRoot.get(memoryRoot) ?? SUCCEEDED
}

export function isCreditPaused(memoryRoot: string): boolean {
  return getBackgroundTaskStatus(memoryRoot).state === "credit_paused"
}

/**
 * Non-retryable credit failure: every automatic memory request would fail the same way,
 * so stop scheduling them until a user turn succeeds.
 */
export function pauseForCredit(memoryRoot: string, reason: string): void {
  if (isCreditPaused(memoryRoot)) return
  statusByMemoryRoot.set(memoryRoot, { state: "credit_paused", updatedAt: Date.now(), reason })
  logger.warn("[BackgroundGuard]", "Automatic memory tasks paused — credit failure:", reason)
}

/**
 * Explicit resume entry point; production resumes from the next successful user turn.
 * Returns whether the breaker was open.
 */
export function resumeAutomaticTasks(memoryRoot: string, reason = "user_turn_succeeded"): boolean {
  if (!isCreditPaused(memoryRoot)) return false
  statusByMemoryRoot.set(memoryRoot, { state: "succeeded", updatedAt: Date.now() })
  logger.info("[BackgroundGuard]", "Automatic memory tasks resumed:", reason)
  return true
}

/** A background task started. Never downgrades an open breaker. */
export function markBackgroundRunning(memoryRoot: string): void {
  if (isCreditPaused(memoryRoot)) return
  statusByMemoryRoot.set(memoryRoot, { state: "running", updatedAt: Date.now() })
}

/** A background task finished successfully. */
export function markBackgroundSucceeded(memoryRoot: string): void {
  if (isCreditPaused(memoryRoot)) return
  statusByMemoryRoot.set(memoryRoot, { state: "succeeded", updatedAt: Date.now() })
}

/**
 * A background task failed: record why, for logs and observability only. A failure does
 * not block automatic triggers — no cooldown, no backoff (user decision: a failed task
 * simply waits for the next natural trigger).
 */
export function markBackgroundFailed(memoryRoot: string, reason: string, now = Date.now()): void {
  if (isCreditPaused(memoryRoot)) return
  statusByMemoryRoot.set(memoryRoot, { state: "failed", updatedAt: now, reason })
  logger.warn("[BackgroundGuard]", "Automatic memory task failed:", reason)
}

/**
 * Why automatic triggers must stay closed right now, or undefined when they may run.
 * Only the credit breaker blocks; a recorded failure never does.
 */
export function automaticSkipReason(memoryRoot: string): "credit_paused" | undefined {
  return isCreditPaused(memoryRoot) ? "credit_paused" : undefined
}

// A finished fork can emit a SECOND `session.idle`: `SessionProcessor.halt` publishes one, and
// the turn runner publishes another when it ends. The fork is unregistered after the first idle,
// so the second would be handled as a user turn — it would start an extraction and could even
// lift the credit pause (its turn read looks successful). Keep a short-lived handled-fork record for
// handled forks and ignore their later idles.
export const HANDLED_FORK_TTL_MS = 10 * 60_000

const finishedForks = new Map<string, number>()

export function markForkHandled(sessionID: string, now = Date.now()): void {
  finishedForks.set(sessionID, now)
  // Bound the map: a long-lived process must not accumulate one entry per fork forever.
  if (finishedForks.size > 200) {
    const oldest = finishedForks.keys().next().value
    if (oldest !== undefined) finishedForks.delete(oldest)
  }
}

/** Whether this session is a fork whose idle was already handled (TTL-bounded). */
export function isFinishedFork(sessionID: string, now = Date.now()): boolean {
  const at = finishedForks.get(sessionID)
  if (at === undefined) return false
  if (now - at > HANDLED_FORK_TTL_MS) {
    finishedForks.delete(sessionID)
    return false
  }
  return true
}

export function clearHandledFork(sessionID: string): void {
  finishedForks.delete(sessionID)
}

// `session.error` is published from SessionProcessor.halt BEFORE SessionProcessor.cleanup()
// persists the assistant message, so the message read at idle can miss the error this
// process already saw. Record it here as the race-free half of the turn outcome.
//
// The record is a hint for the NEXT idle of the same session, never a durable fact: an
// error whose idle never arrives (aborted turn, deleted session, process hiccup) must not
// pin the following turn as failed, so entries older than the TTL are dropped on read.
export const TURN_ERROR_TTL_MS = 120_000

const turnErrors = new Map<string, { error: unknown; at: number }>()

export function recordTurnError(sessionID: string, error: unknown, now = Date.now()): void {
  turnErrors.set(sessionID, { error, at: now })
  if (turnErrors.size > 200) {
    const oldest = turnErrors.keys().next().value
    if (oldest !== undefined) turnErrors.delete(oldest)
  }
}

/**
 * Consume the error recorded for the turn that just went idle (if any).
 * A stale record is dropped: it belongs to a turn whose idle never came, so attributing
 * it to this turn would keep the credit breaker open one turn too long.
 */
export function takeTurnError(sessionID: string, now = Date.now()): { failed: boolean; error?: unknown } {
  const record = turnErrors.get(sessionID)
  if (!record) return { failed: false }
  turnErrors.delete(sessionID)
  if (now - record.at > TURN_ERROR_TTL_MS) return { failed: false }
  return { failed: true, error: record.error }
}

export function forgetTurnError(sessionID: string): void {
  turnErrors.delete(sessionID)
}

/** Test hook: drop every bit of in-memory guard state. */
export function resetBackgroundGuard(): void {
  statusByMemoryRoot.clear()
  turnErrors.clear()
  finishedForks.clear()
}
