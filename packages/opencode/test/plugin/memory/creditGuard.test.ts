import { afterAll, afterEach, describe, expect, it } from "bun:test"
import { existsSync } from "node:fs"
import { mkdtemp, rm, utimes } from "node:fs/promises"
import { tmpdir } from "node:os"
import { join } from "node:path"
import type { PluginInput } from "@opencode-ai/plugin"
import type { OpencodeClient } from "@opencode-ai/sdk"
import {
  automaticSkipReason,
  HANDLED_FORK_TTL_MS,
  getBackgroundTaskStatus,
  isCreditPaused,
  isFinishedFork,
  markBackgroundFailed,
  markBackgroundRunning,
  markBackgroundSucceeded,
  pauseForCredit,
  recordTurnError,
  resetBackgroundGuard,
  resumeAutomaticTasks,
  markForkHandled,
  TURN_ERROR_TTL_MS,
  takeTurnError,
} from "../../../src/plugin/memory/util/backgroundGuard"
import {
  getThresholdState,
  resetExtractionThresholdState,
  updateThresholdState,
} from "../../../src/plugin/memory/memory/extractionThreshold"
import { getExtractionLockPath, tryAcquireExtractionLock } from "../../../src/plugin/memory/memory/extractionLock"
import { getLockFilePath, tryAcquireConsolidationLock } from "../../../src/plugin/memory/autoDream/consolidationLock"
import { DEFAULT_DREAM_STATE, readDreamState, writeDreamState } from "../../../src/plugin/memory/autoDream/dreamState"
import { registerForkSession, unregisterForkSession } from "../../../src/plugin/memory/util/forkManager"
import { acquireSkillReviewLock, getSkillReviewLockPath } from "../../../src/plugin/memory/skills/reviewAgent"
import { executeAutoDream } from "../../../src/plugin/memory/autoDream/autoDream"
import { MemoryStorage } from "../../../src/plugin/memory/memory/storage"
import { DEFAULT_MEMORY_CONFIG } from "../../../src/plugin/memory/memory/types"
import { MemoryPlugin } from "../../../src/plugin/memory/index"
import { Global } from "@opencode-ai/core/global"

const tmpDirs: string[] = []

afterAll(async () => {
  await Promise.all(tmpDirs.map((dir) => rm(dir, { recursive: true, force: true })))
})

afterEach(() => {
  resetBackgroundGuard()
  resetExtractionThresholdState()
})

describe("backgroundGuard — state machine", () => {
  it("pauses on a non-retryable credit failure and only resume clears it", () => {
    const root = "/guard/pause"
    expect(isCreditPaused(root)).toBe(false)

    pauseForCredit(root, "CreditInsufficient")
    expect(isCreditPaused(root)).toBe(true)
    expect(automaticSkipReason(root)).toBe("credit_paused")

    // A background run that finishes (or starts) while paused must not flap the breaker.
    markBackgroundSucceeded(root)
    markBackgroundRunning(root)
    pauseForCredit(root, "CreditInsufficient")
    expect(isCreditPaused(root)).toBe(true)
    expect(getBackgroundTaskStatus(root).reason).toBe("CreditInsufficient")

    expect(resumeAutomaticTasks(root, "user_turn_succeeded")).toBe(true)
    expect(isCreditPaused(root)).toBe(false)
    expect(automaticSkipReason(root)).toBeUndefined()
    // Resuming a closed breaker is a no-op.
    expect(resumeAutomaticTasks(root)).toBe(false)
  })

  it("records a failure without blocking automatic triggers", () => {
    const root = "/guard/failure"
    markBackgroundFailed(root, "extraction_failed", 1_000)

    // The failure is kept for logs/observability only: no cooldown, no backoff, and the
    // next natural trigger is allowed to try again immediately.
    expect(getBackgroundTaskStatus(root)).toEqual({
      state: "failed",
      updatedAt: 1_000,
      reason: "extraction_failed",
    })
    expect(automaticSkipReason(root)).toBeUndefined()

    markBackgroundSucceeded(root)
    expect(getBackgroundTaskStatus(root).state).toBe("succeeded")
    expect(automaticSkipReason(root)).toBeUndefined()
  })

  it("keeps the credit pause open when a later task fails", () => {
    const root = "/guard/pause-wins"
    pauseForCredit(root, "CreditInsufficient")
    markBackgroundFailed(root, "dream_failed", 5_000)
    expect(isCreditPaused(root)).toBe(true)
    expect(getBackgroundTaskStatus(root).state).toBe("credit_paused")
  })

  it("records a turn error once for the idle that follows it", () => {
    recordTurnError("ses-recorded", { name: "APIError" })
    expect(takeTurnError("ses-recorded")).toEqual({ failed: true, error: { name: "APIError" } })
    // Consumed: the next idle for the same session has no recorded failure.
    expect(takeTurnError("ses-recorded")).toEqual({ failed: false })
  })

  it("expires the handled-fork record instead of ignoring the session forever", () => {
    const sid = "ses_handled_fork"
    markForkHandled(sid, 1_000)
    expect(isFinishedFork(sid, 1_000)).toBe(true)
    expect(isFinishedFork(sid, 1_000 + HANDLED_FORK_TTL_MS)).toBe(true)
    // Past the TTL the handled-fork record is dropped (a real reused session id keeps working).
    expect(isFinishedFork(sid, 1_001 + HANDLED_FORK_TTL_MS)).toBe(false)
    expect(isFinishedFork(sid, 1_001 + HANDLED_FORK_TTL_MS)).toBe(false)
  })

  it("drops a turn error older than the TTL instead of pinning the next turn", () => {
    recordTurnError("ses-stale", { name: "APIError" }, 1_000)
    expect(takeTurnError("ses-stale", 1_000 + TURN_ERROR_TTL_MS + 1)).toEqual({ failed: false })

    recordTurnError("ses-fresh", { name: "APIError" }, 1_000)
    expect(takeTurnError("ses-fresh", 1_000 + TURN_ERROR_TTL_MS)).toEqual({
      failed: true,
      error: { name: "APIError" },
    })
  })
})

// ── Plugin-level behaviour ────────────────────────────────────────────

interface StubTurn {
  role: "assistant" | "user"
  error?: unknown
}

interface StubOptions {
  turn?: StubTurn | null
  messagesError?: boolean
  /** When set, session.get/fork succeed and hand back this child session id. */
  forkSessionID?: string
}

type StubToast = { message: string; variant?: string; title?: string }

function newStubCalls() {
  return {
    messages: 0,
    get: 0,
    fork: 0,
    create: 0,
    promptAsync: 0,
    delete: 0,
    update: 0,
    // Capture the actual client calls so tests can prove no error toast is shown.
    toasts: [] as StubToast[],
  }
}

function captureToast(toasts: StubToast[]) {
  return async (input: { body: StubToast }) => {
    toasts.push(input.body)
  }
}

function stubClient(options: StubOptions = {}) {
  const calls = newStubCalls()
  const client = {
    session: {
      messages: async () => {
        calls.messages++
        if (options.messagesError) return { error: { name: "NotFoundError" } }
        return { data: options.turn ? [{ info: options.turn, parts: [] }] : [] }
      },
      get: async () => {
        calls.get++
        if (options.forkSessionID) {
          return { data: { id: options.forkSessionID, title: "parent", model: { id: "model", providerID: "provider" } } }
        }
        return { error: { name: "NotFoundError" } }
      },
      fork: async () => {
        calls.fork++
        if (options.forkSessionID) return { data: { id: options.forkSessionID } }
        return { error: { name: "NotFoundError" } }
      },
      update: async () => {
        calls.update++
        return { data: {} }
      },
      create: async () => {
        calls.create++
        return { error: { name: "NotFoundError" } }
      },
      delete: async () => {
        calls.delete++
        return { data: true }
      },
      promptAsync: async () => {
        calls.promptAsync++
        return { data: {} }
      },
    },
    tui: { showToast: captureToast(calls.toasts) },
  } as unknown as OpencodeClient
  return { client, calls }
}

/** A turn that failed with a non-retryable credit error (SDK envelope shape). */
const creditTurn: StubTurn = {
  role: "assistant",
  error: {
    name: "APIError",
    data: {
      message: "Credits exhausted",
      statusCode: 403,
      isRetryable: false,
      responseBody: '{"error":{"type":"CreditInsufficient","code":"403","message":"Cloud credits exhausted"}}',
    },
  },
}

/** A turn that failed without a credit marker — only the failure cleanup applies. */
const upstreamTurnError = {
  name: "APIError",
  data: { message: "upstream failure", statusCode: 500, isRetryable: false },
}

/**
 * Isolate `Global.Path.config` for tests that exercise the memory-config reload branch.
 * The plugin captures `state.configPath` during init, so this must run before `makePlugin`;
 * the developer's real config directory is never read or written.
 */
async function isolateMemoryConfig(): Promise<{ configPath: string; restore: () => Promise<void> }> {
  const prior = Global.Path.config
  const configDir = await mkdtemp(join(tmpdir(), "credit-guard-config-"))
  tmpDirs.push(configDir)
  Global.Path.config = configDir
  const configPath = join(configDir, "memory-config.json")
  await Bun.write(configPath, "{}")
  return {
    configPath,
    restore: async () => {
      Global.Path.config = prior
    },
  }
}

/** Bump memory-config.json's mtime so the next event takes refreshConfig's reload branch. */
async function bumpMemoryConfig(configPath: string): Promise<void> {
  const stamp = new Date(Date.now() + 60_000)
  await utimes(configPath, stamp, stamp)
}

async function makePlugin(
  client: OpencodeClient,
  options: Record<string, unknown> = {},
): Promise<{ hooks: Awaited<ReturnType<typeof MemoryPlugin>>; memoryDir: string }> {
  const dir = await mkdtemp(join(tmpdir(), "credit-guard-"))
  tmpDirs.push(dir)
  const memoryDir = join(dir, "memory")
  const hooks = await MemoryPlugin({ client, directory: dir } as unknown as PluginInput, {
    autoMemory: { enabled: true, customMemoryDir: memoryDir },
    autoDream: { enabled: true, minHours: 0, minSessions: 0 },
    extraction: { enabled: true, minMessages: 1, throttle: 0 },
    skills: { enabled: true, autoTrigger: true, skillReviewInterval: 1 },
    slashCommands: { enabled: false },
    logLevel: "off",
    ...options,
  })
  return { hooks, memoryDir }
}

type EventHook = (input: { event: { type: string; properties?: Record<string, unknown> } }) => Promise<void>

function eventOf(hooks: Awaited<ReturnType<typeof MemoryPlugin>>): EventHook {
  return hooks.event as unknown as EventHook
}

async function waitFor(predicate: () => boolean | Promise<boolean>, timeoutMs = 2_000): Promise<void> {
  const start = Date.now()
  while (!(await predicate())) {
    if (Date.now() - start > timeoutMs) throw new Error("waitFor timed out")
    await new Promise((resolve) => setTimeout(resolve, 10))
  }
}

describe("memory credit breaker — automatic triggers", () => {
  it("control: an idle turn without a pause fetches the session to extract", async () => {
    const { client, calls } = stubClient({ turn: null })
    const { hooks } = await makePlugin(client)
    try {
      await eventOf(hooks)({ event: { type: "session.idle", properties: { sessionID: "ses-user" } } })
      await waitFor(() => calls.messages > 0)
      expect(calls.get).toBe(0)
    } finally {
      await hooks.dispose?.()
    }
  })

  it("a failed extraction launch stays silent — no user-facing error toast", async () => {
    // fork fails (the stub has no forkSessionID), so the launch itself fails. The product
    // decision is that background memory failures are log-only: a toast here would be the
    // raw-error channel this fix exists to remove.
    const { client, calls } = stubClient({ turn: { role: "assistant" } })
    const { hooks, memoryDir } = await makePlugin(client)
    try {
      await eventOf(hooks)({ event: { type: "session.idle", properties: { sessionID: "ses-user" } } })
      // createForkedChildSession reads the parent first (after its 3s cleanup delay), so a
      // missing parent fails the launch before session.fork is ever attempted.
      await waitFor(() => calls.get > 0, 15_000)
      await waitFor(() => getBackgroundTaskStatus(memoryDir).state === "failed", 15_000)

      // Proves the capture is wired to the real showToast path: the "extraction started"
      // info toast is not a failure channel and stays.
      expect(calls.toasts.some((toast) => toast.variant === "info")).toBe(true)
      expect(calls.toasts.filter((toast) => toast.variant === "error")).toEqual([])
    } finally {
      await hooks.dispose?.()
    }
  }, 30_000)

  it("credit_paused skips automatic extraction and keeps the breaker open", async () => {
    const { client, calls } = stubClient({ turn: creditTurn })
    const { hooks, memoryDir } = await makePlugin(client, { extraction: { enabled: false } })
    try {
      await eventOf(hooks)({
        event: { type: "session.error", properties: { sessionID: "ses-user", error: creditTurn.error } },
      })
      expect(isCreditPaused(memoryDir)).toBe(true)

      // The failed turn's own idle must not lift the pause (and must not read the session).
      await eventOf(hooks)({ event: { type: "session.idle", properties: { sessionID: "ses-user" } } })
      expect(isCreditPaused(memoryDir)).toBe(true)
      expect(calls.messages).toBe(0)
      expect(calls.get).toBe(0)
      expect(calls.fork).toBe(0)
      expect(calls.promptAsync).toBe(0)
    } finally {
      await hooks.dispose?.()
    }
  })

  it("a retryable credit failure does not pause the pipeline", async () => {
    const { client } = stubClient()
    const { hooks, memoryDir } = await makePlugin(client)
    try {
      await eventOf(hooks)({
        event: {
          type: "session.error",
          properties: {
            sessionID: "ses-user",
            error: {
              name: "APIError",
              data: {
                message: "AI credit service is unavailable",
                isRetryable: true,
                responseBody: '{"error":{"type":"CreditServiceUnavailable"}}',
              },
            },
          },
        },
      })
      expect(isCreditPaused(memoryDir)).toBe(false)
    } finally {
      await hooks.dispose?.()
    }
  })

  it("a successful user turn lifts the pause", async () => {
    const { client } = stubClient({ turn: { role: "assistant" } })
    const { hooks, memoryDir } = await makePlugin(client, { extraction: { enabled: false } })
    try {
      pauseForCredit(memoryDir, "CreditInsufficient")
      // The assistant message read at idle carries no error → the turn succeeded.
      await eventOf(hooks)({ event: { type: "session.idle", properties: { sessionID: "ses-user" } } })
      expect(isCreditPaused(memoryDir)).toBe(false)
      expect(automaticSkipReason(memoryDir)).toBeUndefined()
    } finally {
      await hooks.dispose?.()
    }
  })

  it("skips automatic dream consolidation while paused", async () => {
    const { client, calls } = stubClient()
    const { hooks, memoryDir } = await makePlugin(client, {
      autoDream: { enabled: true, minHours: 0, minSessions: 5 },
    })
    try {
      pauseForCredit(memoryDir, "CreditInsufficient")
      await hooks["chat.message"]!({ sessionID: "ses-user" }, { message: {}, parts: [] } as never)
      // Gated before incrementSessionCount: no session was counted for this turn.
      expect((await readDreamState(memoryDir)).sessionCount).toBe(0)
      expect(calls.fork).toBe(0)
    } finally {
      await hooks.dispose?.()
    }
  })

  it("control: an automatic dream trigger counts the session when not paused", async () => {
    const { client } = stubClient()
    const { hooks, memoryDir } = await makePlugin(client, {
      autoDream: { enabled: true, minHours: 0, minSessions: 5 },
    })
    try {
      await hooks["chat.message"]!({ sessionID: "ses-user" }, { message: {}, parts: [] } as never)
      // The session gate blocks the launch, but the trigger itself ran (fire-and-forget).
      await waitFor(async () => (await readDreamState(memoryDir)).sessionCount === 1)
      expect((await readDreamState(memoryDir)).sessionCount).toBe(1)
    } finally {
      await hooks.dispose?.()
    }
  })
})

describe("memory failure-aware cleanup", () => {
  it("a failed extraction releases the lock but never advances the cursor", async () => {
    const { client, calls } = stubClient({ turn: creditTurn })
    const { hooks, memoryDir } = await makePlugin(client)
    const forkID = "ses_fork_extraction_failed"
    try {
      registerForkSession(forkID, "extraction")
      expect(await tryAcquireExtractionLock(memoryDir, "ses-parent")).toBe(true)
      updateThresholdState({
        ...getThresholdState(),
        inProgress: true,
        pendingLastMessageUuid: "msg-pending",
        lastExtractionMessageUuid: "msg-before",
      })

      await eventOf(hooks)({ event: { type: "session.idle", properties: { sessionID: forkID } } })

      const state = getThresholdState()
      expect(state.inProgress).toBe(false)
      expect(state.pendingLastMessageUuid).toBeUndefined()
      // The cursor stays where it was — the same range must be retried.
      expect(state.lastExtractionMessageUuid).toBe("msg-before")
      expect(existsSync(getExtractionLockPath(memoryDir))).toBe(false)
      expect(calls.delete).toBe(1)
      // No cooldown: the failure is recorded, but automatic triggers stay open.
      expect(automaticSkipReason(memoryDir)).toBeUndefined()
      expect(getBackgroundTaskStatus(memoryDir).state).toBe("failed")
    } finally {
      unregisterForkSession(forkID)
      await hooks.dispose?.()
    }
  })

  it("a successful extraction keeps advancing the cursor", async () => {
    const { client } = stubClient({ turn: { role: "assistant" } })
    const { hooks, memoryDir } = await makePlugin(client)
    const forkID = "ses_fork_extraction_ok"
    try {
      registerForkSession(forkID, "extraction")
      expect(await tryAcquireExtractionLock(memoryDir, "ses-parent")).toBe(true)
      updateThresholdState({
        ...getThresholdState(),
        inProgress: true,
        pendingLastMessageUuid: "msg-pending",
        lastExtractionMessageUuid: "msg-before",
      })

      await eventOf(hooks)({ event: { type: "session.idle", properties: { sessionID: forkID } } })

      const state = getThresholdState()
      expect(state.inProgress).toBe(false)
      expect(state.pendingLastMessageUuid).toBeUndefined()
      expect(state.lastExtractionMessageUuid).toBe("msg-pending")
      expect(getBackgroundTaskStatus(memoryDir).state).toBe("succeeded")
    } finally {
      unregisterForkSession(forkID)
      await hooks.dispose?.()
    }
  })

  it("a failed dream records no success and keeps the session count", async () => {
    const forkID = "ses_fork_dream_failed"
    const options: StubOptions = { forkSessionID: forkID }
    const { client } = stubClient(options)
    const { hooks, memoryDir } = await makePlugin(client)
    try {
      await writeDreamState(memoryDir, {
        ...DEFAULT_DREAM_STATE,
        lastConsolidationAt: 12_345,
        sessionCount: 7,
      })
      const storage = new MemoryStorage("guard-dream-failed", memoryDir, {
        ...DEFAULT_MEMORY_CONFIG,
        customMemoryDir: memoryDir,
      })

      // A real attempt, so `priorConsolidationAt` is populated and the marker really moved.
      const result = await executeAutoDream({
        sessionID: "ses-user",
        projectID: "guard-dream-failed",
        memoryRoot: memoryDir,
        directory: memoryDir,
        skipGateCheck: true,
        storage,
      })
      expect(result.success).toBe(true)
      expect((await readDreamState(memoryDir)).lastConsolidationAt).not.toBe(12_345)

      options.turn = creditTurn
      await eventOf(hooks)({ event: { type: "session.idle", properties: { sessionID: forkID } } })

      const state = await readDreamState(memoryDir)
      // The rollback is real: the marker goes back to the pre-attempt value, the count is kept.
      expect(state.lastConsolidationAt).toBe(12_345)
      expect(state.sessionCount).toBe(7)
      expect(existsSync(getLockFilePath(memoryDir))).toBe(false)
      expect(getBackgroundTaskStatus(memoryDir).state).toBe("failed")
      // No cooldown: the failure is recorded, but automatic triggers stay open.
      expect(automaticSkipReason(memoryDir)).toBeUndefined()
    } finally {
      unregisterForkSession(forkID)
      await hooks.dispose?.()
    }
  }, 20_000)

  it("a successful dream records the consolidation and stamps the pending expiry", async () => {
    const forkID = "ses_fork_dream_success"
    const options: StubOptions = { forkSessionID: forkID, turn: { role: "assistant" } }
    const { client } = stubClient(options)
    const { hooks, memoryDir } = await makePlugin(client)
    try {
      await writeDreamState(memoryDir, {
        ...DEFAULT_DREAM_STATE,
        lastConsolidationAt: 12_345,
        sessionCount: 7,
      })
      const storage = new MemoryStorage("guard-dream-success", memoryDir, {
        ...DEFAULT_MEMORY_CONFIG,
        customMemoryDir: memoryDir,
      })
      // The dream agent writes the file itself but usually omits the session id.
      await storage.writePendingExpiry({ pendingDeletions: [], generatedAt: Date.now(), dreamSessionID: "" })

      const result = await executeAutoDream({
        sessionID: "ses-user",
        projectID: "guard-dream-success",
        memoryRoot: memoryDir,
        directory: memoryDir,
        skipGateCheck: true,
        storage,
      })
      expect(result.success).toBe(true)

      await eventOf(hooks)({ event: { type: "session.idle", properties: { sessionID: forkID } } })

      const state = await readDreamState(memoryDir)
      expect(state.lastConsolidationAt).toBeGreaterThan(12_345)
      // Success uses markConsolidationComplete: the counter is reset, not "kept".
      expect(state.sessionCount).toBe(0)
      expect(existsSync(getLockFilePath(memoryDir))).toBe(false)
      expect((await storage.readPendingExpiry())?.dreamSessionID).toBe(forkID)
      expect(getBackgroundTaskStatus(memoryDir).state).toBe("succeeded")
    } finally {
      unregisterForkSession(forkID)
      await hooks.dispose?.()
    }
  }, 20_000)

  it("a dream launch failure restores the pre-attempt consolidation marker", async () => {
    const { client } = stubClient()
    const { hooks, memoryDir } = await makePlugin(client)
    try {
      await writeDreamState(memoryDir, {
        ...DEFAULT_DREAM_STATE,
        lastConsolidationAt: 12_345,
        sessionCount: 7,
      })
      const storage = new MemoryStorage("guard-dream", memoryDir, {
        ...DEFAULT_MEMORY_CONFIG,
        customMemoryDir: memoryDir,
      })

      const result = await executeAutoDream({
        sessionID: "ses-user",
        projectID: "guard-dream",
        memoryRoot: memoryDir,
        directory: memoryDir,
        skipGateCheck: true,
        storage,
      })

      expect(result.success).toBe(false)
      const state = await readDreamState(memoryDir)
      expect(state.lastConsolidationAt).toBe(12_345)
      expect(state.sessionCount).toBe(7)
      expect(existsSync(getLockFilePath(memoryDir))).toBe(false)
    } finally {
      await hooks.dispose?.()
    }
  }, 20_000)

  it("memory tools still work while the credit pause is open", async () => {
    const { client } = stubClient()
    const { hooks, memoryDir } = await makePlugin(client)
    try {
      pauseForCredit(memoryDir, "CreditInsufficient")
      const execute = hooks.tool!["memory-write"]!.execute as unknown as (
        args: unknown,
        ctx: unknown,
      ) => Promise<{ output: string } | string>
      const written = await execute(
        { name: "Guard test", description: "manual writes are unaffected", type: "project", content: "manual" },
        { sessionID: "ses-user" },
      )
      expect(typeof written === "string" ? written : written.output).toContain("created")
      expect(isCreditPaused(memoryDir)).toBe(true)
    } finally {
      await hooks.dispose?.()
    }
  })
})

describe("memory turn-outcome tri-state", () => {
  it("a stale recorded error does not keep the credit pause open", async () => {
    const { client } = stubClient({ turn: { role: "assistant" } })
    const { hooks, memoryDir } = await makePlugin(client, { extraction: { enabled: false } })
    try {
      pauseForCredit(memoryDir, "CreditInsufficient")
      // An error whose idle never arrived, long ago: it must not be attributed to this turn.
      recordTurnError("ses-user", { name: "APIError" }, Date.now() - TURN_ERROR_TTL_MS - 1)

      await eventOf(hooks)({ event: { type: "session.idle", properties: { sessionID: "ses-user" } } })

      expect(isCreditPaused(memoryDir)).toBe(false)
    } finally {
      await hooks.dispose?.()
    }
  })

  it("an unreadable extraction outcome releases the lock and records nothing", async () => {
    const { client } = stubClient({ messagesError: true })
    const { hooks, memoryDir } = await makePlugin(client)
    const forkID = "ses_fork_extraction_unknown"
    try {
      registerForkSession(forkID, "extraction")
      expect(await tryAcquireExtractionLock(memoryDir, "ses-parent")).toBe(true)
      updateThresholdState({
        ...getThresholdState(),
        inProgress: true,
        pendingLastMessageUuid: "msg-pending",
        lastExtractionMessageUuid: "msg-before",
      })

      await eventOf(hooks)({ event: { type: "session.idle", properties: { sessionID: forkID } } })

      const state = getThresholdState()
      // Nothing proven: the cursor and the pending cursor stay exactly as they were, and no
      // failure is recorded. inProgress self-heals in checkExtractionPreconditions
      // now that the lock is gone.
      expect(state.lastExtractionMessageUuid).toBe("msg-before")
      expect(state.pendingLastMessageUuid).toBe("msg-pending")
      expect(state.inProgress).toBe(true)
      expect(existsSync(getExtractionLockPath(memoryDir))).toBe(false)
      expect(automaticSkipReason(memoryDir)).toBeUndefined()
      expect(getBackgroundTaskStatus(memoryDir).state).toBe("succeeded")
    } finally {
      unregisterForkSession(forkID)
      await hooks.dispose?.()
    }
  })

  it("an extraction idle with no assistant message is unknown, not failed", async () => {
    const { client } = stubClient({ turn: { role: "user" } })
    const { hooks, memoryDir } = await makePlugin(client)
    const forkID = "ses_fork_extraction_empty"
    try {
      registerForkSession(forkID, "extraction")
      expect(await tryAcquireExtractionLock(memoryDir, "ses-parent")).toBe(true)
      updateThresholdState({
        ...getThresholdState(),
        inProgress: true,
        pendingLastMessageUuid: "msg-pending",
        lastExtractionMessageUuid: "msg-before",
      })

      await eventOf(hooks)({ event: { type: "session.idle", properties: { sessionID: forkID } } })

      expect(getThresholdState().lastExtractionMessageUuid).toBe("msg-before")
      expect(getThresholdState().pendingLastMessageUuid).toBe("msg-pending")
      expect(automaticSkipReason(memoryDir)).toBeUndefined()
    } finally {
      unregisterForkSession(forkID)
      await hooks.dispose?.()
    }
  })

  it("an unreadable dream outcome rolls the time gate back to the pre-attempt value", async () => {
    const forkID = "ses_fork_dream_unknown"
    const options: StubOptions = { forkSessionID: forkID }
    const { client } = stubClient(options)
    const { hooks, memoryDir } = await makePlugin(client)
    try {
      await writeDreamState(memoryDir, {
        ...DEFAULT_DREAM_STATE,
        lastConsolidationAt: 12_345,
        sessionCount: 7,
      })
      const storage = new MemoryStorage("guard-dream-unknown", memoryDir, {
        ...DEFAULT_MEMORY_CONFIG,
        customMemoryDir: memoryDir,
      })

      // A real attempt: beginDreamConsolidation advances the time gate before forking.
      const result = await executeAutoDream({
        sessionID: "ses-user",
        projectID: "guard-dream-unknown",
        memoryRoot: memoryDir,
        directory: memoryDir,
        skipGateCheck: true,
        storage,
      })
      expect(result.success).toBe(true)
      expect((await readDreamState(memoryDir)).lastConsolidationAt).not.toBe(12_345)

      // cleanup() never persisted the assistant message, so the fork's idle reads nothing.
      options.messagesError = true
      await eventOf(hooks)({ event: { type: "session.idle", properties: { sessionID: forkID } } })

      const state = await readDreamState(memoryDir)
      // No success recorded (sessionCount untouched), but the time gate is rolled back so the
      // next natural trigger can consolidate instead of waiting minHours.
      expect(state.lastConsolidationAt).toBe(12_345)
      expect(state.sessionCount).toBe(7)
      expect(existsSync(getLockFilePath(memoryDir))).toBe(false)
      expect(automaticSkipReason(memoryDir)).toBeUndefined()
    } finally {
      unregisterForkSession(forkID)
      await hooks.dispose?.()
    }
  }, 20_000)
})

describe("memory event ordering — session.error before session.idle", () => {
  it("opens the credit breaker before its first await", async () => {
    const { client } = stubClient({ messagesError: true })
    const { hooks, memoryDir } = await makePlugin(client)
    try {
      // Fire and do NOT await: if the error branch sat behind an `await` (e.g. refreshConfig),
      // the pause would not be observable until a later tick.
      const pending = eventOf(hooks)({
        event: { type: "session.error", properties: { sessionID: "ses-user", error: creditTurn.error } },
      })
      expect(isCreditPaused(memoryDir)).toBe(true)
      await pending
    } finally {
      await hooks.dispose?.()
    }
  })

  it("an error recorded before idle wins over a successful message read (extraction)", async () => {
    // SessionProcessor.cleanup() persists the failed assistant message AFTER session.idle, so
    // the message read at idle looks successful. The in-process record must win.
    const { client } = stubClient({ turn: { role: "assistant" } })
    const { hooks, memoryDir } = await makePlugin(client)
    const forkID = "ses_fork_extraction_race"
    try {
      registerForkSession(forkID, "extraction")
      expect(await tryAcquireExtractionLock(memoryDir, "ses-parent")).toBe(true)
      updateThresholdState({
        ...getThresholdState(),
        inProgress: true,
        pendingLastMessageUuid: "msg-pending",
        lastExtractionMessageUuid: "msg-before",
      })

      // Fire the error WITHOUT awaiting it: the idle below must see the failure only because
      // the error branch recorded it synchronously, before its first await.
      const errorHook = eventOf(hooks)({
        event: { type: "session.error", properties: { sessionID: forkID, error: upstreamTurnError } },
      })
      await eventOf(hooks)({ event: { type: "session.idle", properties: { sessionID: forkID } } })
      await errorHook

      const state = getThresholdState()
      expect(state.lastExtractionMessageUuid).toBe("msg-before")
      expect(state.pendingLastMessageUuid).toBeUndefined()
      expect(state.inProgress).toBe(false)
      expect(existsSync(getExtractionLockPath(memoryDir))).toBe(false)
      expect(getBackgroundTaskStatus(memoryDir).state).toBe("failed")
      // No cooldown: the failure is recorded, but automatic triggers stay open.
      expect(automaticSkipReason(memoryDir)).toBeUndefined()
    } finally {
      unregisterForkSession(forkID)
      await hooks.dispose?.()
    }
  })

  it("an error recorded before idle is not overwritten by a successful read (dream)", async () => {
    const { client } = stubClient({ turn: { role: "assistant" } })
    const { hooks, memoryDir } = await makePlugin(client)
    const forkID = "ses_fork_dream_race"
    try {
      registerForkSession(forkID, "dream")
      await writeDreamState(memoryDir, {
        ...DEFAULT_DREAM_STATE,
        lastConsolidationAt: 12_345,
        sessionCount: 7,
      })
      expect(await tryAcquireConsolidationLock(memoryDir, "ses-parent")).not.toBeNull()

      // Same as above: the error hook is fired and left pending while the idle runs.
      const errorHook = eventOf(hooks)({
        event: { type: "session.error", properties: { sessionID: forkID, error: upstreamTurnError } },
      })
      await eventOf(hooks)({ event: { type: "session.idle", properties: { sessionID: forkID } } })
      await errorHook

      const state = await readDreamState(memoryDir)
      expect(state.lastConsolidationAt).toBe(12_345)
      expect(state.sessionCount).toBe(7)
      expect(existsSync(getLockFilePath(memoryDir))).toBe(false)
      expect(getBackgroundTaskStatus(memoryDir).state).toBe("failed")
      // No cooldown: the failure is recorded, but automatic triggers stay open.
      expect(automaticSkipReason(memoryDir)).toBeUndefined()
    } finally {
      unregisterForkSession(forkID)
      await hooks.dispose?.()
    }
  })

  it("ordering survives the memory-config reload branch", async () => {
    const isolated = await isolateMemoryConfig()
    const { client } = stubClient({ turn: { role: "assistant" } })
    const { hooks, memoryDir } = await makePlugin(client)
    const forkID = "ses_fork_extraction_reload"
    try {
      registerForkSession(forkID, "extraction")
      expect(await tryAcquireExtractionLock(memoryDir, "ses-parent")).toBe(true)
      updateThresholdState({
        ...getThresholdState(),
        inProgress: true,
        pendingLastMessageUuid: "msg-pending",
        lastExtractionMessageUuid: "msg-before",
      })

      // Force the next event through refreshConfig's async reload branch.
      await bumpMemoryConfig(isolated.configPath)

      const errorHook = eventOf(hooks)({
        event: { type: "session.error", properties: { sessionID: forkID, error: upstreamTurnError } },
      })
      await eventOf(hooks)({ event: { type: "session.idle", properties: { sessionID: forkID } } })
      await errorHook

      expect(getThresholdState().lastExtractionMessageUuid).toBe("msg-before")
      expect(getThresholdState().pendingLastMessageUuid).toBeUndefined()
      // No cooldown: the failure is recorded, but automatic triggers stay open.
      expect(automaticSkipReason(memoryDir)).toBeUndefined()
    } finally {
      unregisterForkSession(forkID)
      await hooks.dispose?.()
      await isolated.restore()
    }
  })

  it("a non-terminal error does not fail the turn that follows it", async () => {
    const { client } = stubClient({ turn: { role: "assistant" } })
    const { hooks, memoryDir } = await makePlugin(client)
    const forkID = "ses_fork_extraction_nonterminal"
    try {
      registerForkSession(forkID, "extraction")
      expect(await tryAcquireExtractionLock(memoryDir, "ses-parent")).toBe(true)
      updateThresholdState({
        ...getThresholdState(),
        inProgress: true,
        pendingLastMessageUuid: "msg-pending",
        lastExtractionMessageUuid: "msg-before",
      })

      // Context overflow with auto-compaction enabled: the turn continues after the
      // error, so it is reported as non-terminal. Recording it would make the later
      // idle look failed, stalling the cursor and re-extracting the same messages.
      const errorHook = eventOf(hooks)({
        event: {
          type: "session.error",
          properties: { sessionID: forkID, terminal: false, error: upstreamTurnError },
        },
      })
      await eventOf(hooks)({ event: { type: "session.idle", properties: { sessionID: forkID } } })
      await errorHook

      const state = getThresholdState()
      expect(state.inProgress).toBe(false)
      expect(state.lastExtractionMessageUuid).toBe("msg-pending")
      expect(getBackgroundTaskStatus(memoryDir).state).toBe("succeeded")
    } finally {
      unregisterForkSession(forkID)
      await hooks.dispose?.()
    }
  })
})

describe("memory failure retry policy — no cooldown", () => {
  it("a failed extraction lets the next turn's idle attempt again", async () => {
    const { client, calls } = stubClient({ turn: creditTurn })
    // Extraction disabled: the next idle still reaches the runner (that is the observable),
    // but no fork is attempted, so the test stays fast.
    const { hooks, memoryDir } = await makePlugin(client, { extraction: { enabled: false } })
    const forkID = "ses_fork_extraction_retry"
    try {
      registerForkSession(forkID, "extraction")
      expect(await tryAcquireExtractionLock(memoryDir, "ses-parent")).toBe(true)
      updateThresholdState({
        ...getThresholdState(),
        inProgress: true,
        pendingLastMessageUuid: "msg-pending",
        lastExtractionMessageUuid: "msg-before",
      })

      await eventOf(hooks)({ event: { type: "session.idle", properties: { sessionID: forkID } } })
      expect(getBackgroundTaskStatus(memoryDir).state).toBe("failed")

      // No cooldown window: the next turn's idle reaches the extraction runner again.
      const before = calls.messages
      await eventOf(hooks)({ event: { type: "session.idle", properties: { sessionID: "ses-user" } } })
      await waitFor(() => calls.messages > before)
      expect(calls.fork).toBe(0)
    } finally {
      unregisterForkSession(forkID)
      await hooks.dispose?.()
    }
  })

  it("a failed dream lets the next chat.message trigger again", async () => {
    const { client } = stubClient({ turn: creditTurn })
    // Time gate closed: the trigger counts the session without launching a 3s fork.
    const { hooks, memoryDir } = await makePlugin(client, {
      autoDream: { enabled: true, minHours: 10_000_000, minSessions: 5 },
    })
    const forkID = "ses_fork_dream_retry"
    try {
      registerForkSession(forkID, "dream")
      await writeDreamState(memoryDir, {
        ...DEFAULT_DREAM_STATE,
        lastConsolidationAt: 12_345,
        sessionCount: 7,
      })
      expect(await tryAcquireConsolidationLock(memoryDir, "ses-parent")).not.toBeNull()

      await eventOf(hooks)({ event: { type: "session.idle", properties: { sessionID: forkID } } })
      expect(getBackgroundTaskStatus(memoryDir).state).toBe("failed")
      expect((await readDreamState(memoryDir)).sessionCount).toBe(7)

      // No cooldown: the next natural trigger runs (and counts this session).
      await hooks["chat.message"]!({ sessionID: "ses-user" }, { message: {}, parts: [] } as never)
      await waitFor(async () => (await readDreamState(memoryDir)).sessionCount === 8)
      expect((await readDreamState(memoryDir)).sessionCount).toBe(8)
    } finally {
      unregisterForkSession(forkID)
      await hooks.dispose?.()
    }
  })

  it("credit_paused still blocks automatic extraction", async () => {
    const { client, calls } = stubClient({ messagesError: true })
    const { hooks, memoryDir } = await makePlugin(client)
    try {
      pauseForCredit(memoryDir, "CreditInsufficient")

      await eventOf(hooks)({ event: { type: "session.idle", properties: { sessionID: "ses-user" } } })

      // Only the resume read happens: the extraction runner is never reached.
      expect(calls.messages).toBe(1)
      expect(calls.get).toBe(0)
      expect(getBackgroundTaskStatus(memoryDir).state).toBe("credit_paused")
    } finally {
      await hooks.dispose?.()
    }
  })
})

describe("memory pause bookkeeping", () => {
  it("a paused turn still consumes the memory-tool marker", async () => {
    const options: StubOptions = { messagesError: true }
    const { client, calls } = stubClient(options)
    const { hooks, memoryDir } = await makePlugin(client, { extraction: { enabled: false } })
    try {
      pauseForCredit(memoryDir, "CreditInsufficient")
      const writeMemory = hooks.tool!["memory-write"]!.execute as unknown as (
        args: unknown,
        ctx: unknown,
      ) => Promise<unknown>
      await writeMemory(
        { name: "Marker", description: "marker", type: "project", content: "x" },
        { sessionID: "ses-user" },
      )

      // Paused idle: extraction is skipped, but the turn's marker is consumed (not left to
      // swallow the next un-paused turn).
      await eventOf(hooks)({ event: { type: "session.idle", properties: { sessionID: "ses-user" } } })
      expect(calls.messages).toBe(1)

      // The next successful turn lifts the pause and extraction runs; a leaked marker would
      // have short-circuited it before the session was even fetched.
      options.messagesError = false
      options.turn = { role: "assistant" }
      await eventOf(hooks)({ event: { type: "session.idle", properties: { sessionID: "ses-user" } } })
      await waitFor(() => calls.messages >= 3)
      expect(isCreditPaused(memoryDir)).toBe(false)
    } finally {
      await hooks.dispose?.()
    }
  })
})

describe("memory skill review — pause and failure cleanup", () => {
  it("credit_paused skips the automatic skill review trigger", async () => {
    const { client, calls } = stubClient()
    const { hooks, memoryDir } = await makePlugin(client)
    try {
      pauseForCredit(memoryDir, "CreditInsufficient")
      const afterTool = hooks["tool.execute.after"] as unknown as (
        input: unknown,
        output: unknown,
      ) => Promise<void>
      await afterTool(
        { tool: "read", sessionID: "ses-user", callID: "call-1", args: {} },
        { title: "", output: "", metadata: {} },
      )
      expect(calls.fork).toBe(0)
      expect(calls.promptAsync).toBe(0)
      expect(isCreditPaused(memoryDir)).toBe(true)
    } finally {
      await hooks.dispose?.()
    }
  })

  it("a failed skill review keeps the skill counter and releases the lock", async () => {
    const { client } = stubClient({ turn: creditTurn })
    const { hooks, memoryDir } = await makePlugin(client)
    const forkID = "ses_fork_skill_review_failed"
    try {
      registerForkSession(forkID, "skill-review")
      expect(await acquireSkillReviewLock(memoryDir, "ses-parent")).toBe(true)
      expect(existsSync(getSkillReviewLockPath(memoryDir))).toBe(true)
      updateThresholdState({ ...getThresholdState(), skill_iters_since_review: 5 })

      await eventOf(hooks)({ event: { type: "session.idle", properties: { sessionID: forkID } } })

      // Failure cleanup: lock released, counter NOT reset (resetting is success semantics).
      expect(existsSync(getSkillReviewLockPath(memoryDir))).toBe(false)
      expect(getThresholdState().skill_iters_since_review).toBe(5)
      expect(getBackgroundTaskStatus(memoryDir).state).toBe("failed")
    } finally {
      unregisterForkSession(forkID)
      await hooks.dispose?.()
    }
  })
})

describe("memory handled-fork idle suppression", () => {
  it("a second idle from a cleaned fork neither lifts the pause nor starts extraction", async () => {
    const { client, calls } = stubClient({ turn: { role: "assistant" } })
    const { hooks, memoryDir } = await makePlugin(client)
    const forkID = "ses_fork_extraction_double_idle"
    try {
      registerForkSession(forkID, "extraction")
      expect(await tryAcquireExtractionLock(memoryDir, "ses-parent")).toBe(true)
      updateThresholdState({
        ...getThresholdState(),
        inProgress: true,
        pendingLastMessageUuid: "msg-pending",
        lastExtractionMessageUuid: "msg-before",
      })

      // The fork failed with a non-retryable credit error, which opens the breaker.
      await eventOf(hooks)({
        event: { type: "session.error", properties: { sessionID: forkID, error: creditTurn.error } },
      })
      expect(isCreditPaused(memoryDir)).toBe(true)

      // idle#1: fork cleanup (the recorded error wins over the successful message read), then the
      // session is unregistered.
      await eventOf(hooks)({ event: { type: "session.idle", properties: { sessionID: forkID } } })
      expect(getThresholdState().lastExtractionMessageUuid).toBe("msg-before")
      expect(isCreditPaused(memoryDir)).toBe(true)

      // idle#2: halt publishes one idle and the turn runner publishes another. Without the
      // handled-fork record this reads as a successful user turn and lifts the pause / starts extraction.
      const readsBefore = calls.messages
      await eventOf(hooks)({ event: { type: "session.idle", properties: { sessionID: forkID } } })
      expect(isCreditPaused(memoryDir)).toBe(true)
      expect(calls.messages).toBe(readsBefore)
      expect(calls.fork).toBe(0)
    } finally {
      unregisterForkSession(forkID)
      await hooks.dispose?.()
    }
  })
})
