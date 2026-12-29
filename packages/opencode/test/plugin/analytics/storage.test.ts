import { afterEach, describe, expect, test } from "bun:test"
import fs from "fs/promises"
import path from "path"
import { Global } from "@opencode-ai/core/global"
import { LocalCrypto } from "@/security/local-crypto"
import { ANALYTICS_ACTION } from "@/plugin/analytics/types"
import type {
  AiSessionEvent,
  AnalyticsAction,
  BuildProjectAnalyticsEvent,
  CodeAttributionTotals,
  DevEcoCodeAttributionEvent,
  DevEcoCodePluginEvent,
  DevEcoCodeSlashEvent,
  PluginEntryInfo,
} from "@/plugin/analytics/types"
import {
  ANALYTICS_SCHEMA_VERSION,
  enqueuePendingEvent,
  getPendingEvents,
  loadStorage,
  preparePendingBatch,
} from "@/plugin/analytics/storage"
import { tmpdir } from "../../fixture/fixture"
import {
  getPendingEvents as getMagpiePendingEvents,
  isMagpieAnalyticsEvent,
  MAGPIE_ANALYTICS_STORAGE_SCHEMA_VERSION,
  preparePendingBatch as prepareMagpiePendingBatch,
} from "@/plugin/analytics-magpie/storage"
import { MAGPIE_ANALYTICS_ACTION } from "@/plugin/analytics-magpie/types"

const originalDataDir = Global.Path.data

afterEach(() => {
  Global.Path.data = originalDataDir
})

function event(): AiSessionEvent {
  return {
    sourceType: "DevEco-Code-Cli",
    sourceVersion: "1.2.3",
    pluginVersion: "",
    os_arch: "arm64",
    os_name: process.platform,
    os_version: "os-version",
    providerId: "openai",
    modelId: "model-1",
    sessionid: "session-1",
    messageId: "message-1",
    agentName: "build",
    taskType: "default",
    projectId: "550e8400-e29b-41d4-a716-446655440000",
    bundleName: "",
    modifiedFileCount: 0,
    totalAdditions: 0,
    totalDeletions: 0,
    operations: { builtinTools: [], mcpTools: [], skillTools: [], customTools: [], devecoCliCommands: [] },
    toolExecutions: [],
    totalElapsed: 10,
    firstResultElapsed: 5,
    workflow: "",
    isFirstBuildSuccess: null,
    isFinalBuildSuccess: null,
    buildCount: 0,
    uiVerificationModel: null,
    uiReconstructionScore: -1,
    inputTokens: 0,
    outputTokens: 0,
    cacheTokens: 0,
    firstBuildElapsed: null,
    finalBuildElapsed: null,
  }
}

function attributionEvent(): DevEcoCodeAttributionEvent {
  return {
    sourceType: "DevEco-Code-Cli",
    sourceVersion: "1.2.3",
    pluginVersion: "",
    os_arch: "arm64",
    os_name: process.platform,
    os_version: "os-version",
    timestamp: 1_730_000_000_000,
    sessionid: "session-attribution",
    projectId: "550e8400-e29b-41d4-a716-446655440000",
    aiGeneratedLines: 3,
    humanGeneratedLines: 2,
    unknownGeneratedLines: 1,
    totalGeneratedLines: 6,
  }
}

// A full shape that lost one of the environment keys: it must be rejected, not accepted through the
// legacy 5-key branch just because the totals are still valid.
function withoutSessionid(): Omit<DevEcoCodeAttributionEvent, "sessionid"> {
  return {
    sourceType: "DevEco-Code-Cli",
    sourceVersion: "1.2.3",
    pluginVersion: "",
    os_arch: "arm64",
    os_name: process.platform,
    os_version: "os-version",
    timestamp: 1_730_000_000_000,
    projectId: "550e8400-e29b-41d4-a716-446655440000",
    aiGeneratedLines: 3,
    humanGeneratedLines: 2,
    unknownGeneratedLines: 1,
    totalGeneratedLines: 6,
  }
}

// What builds before the environment fields landed queued: the validator still has to read it,
// because a rejected entry is silently dropped from the pending queue.
function legacyAttributionEvent(): CodeAttributionTotals {
  return {
    projectId: "550e8400-e29b-41d4-a716-446655440000",
    aiGeneratedLines: 3,
    humanGeneratedLines: 2,
    unknownGeneratedLines: 1,
    totalGeneratedLines: 6,
  }
}

const LEGACY_ATTRIBUTION_KEYS = [
  "aiGeneratedLines",
  "humanGeneratedLines",
  "projectId",
  "totalGeneratedLines",
  "unknownGeneratedLines",
]

const FULL_ATTRIBUTION_KEYS = [
  ...LEGACY_ATTRIBUTION_KEYS,
  "os_arch",
  "os_name",
  "os_version",
  "pluginVersion",
  "sessionid",
  "sourceType",
  "sourceVersion",
  "timestamp",
].sort()

test("schema upgrades discard old pending events without migration", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  // 信封（uid / userid / pendingEvents / lastFlush）与事件本身都合法，只有 schemaVersion 是旧值：
  // 这样 loadStorage 才会真正命中版本检查，而不是因为信封形状不对才返回空队列。
  await stageEncryptedStorage(tmp.path, [event()], ANALYTICS_ACTION.AI_SESSION, ANALYTICS_SCHEMA_VERSION - 1)

  // 两条读路径（loadStorage / parseStorage）必须给出同一个结论：版本不一致时整个队列按空处理。
  const storage = await loadStorage()
  expect(storage.schemaVersion).toBe(ANALYTICS_SCHEMA_VERSION)
  expect(storage.pendingEvents).toEqual([])
  // 读完即落盘，不能等下一次写入：直接读文件，解密后已是当前版本的空队列。
  const persisted = await readPersistedStorage(tmp.path)
  expect(persisted.schemaVersion).toBe(ANALYTICS_SCHEMA_VERSION)
  expect(persisted.pendingEvents).toEqual([])

  expect(await getPendingEvents()).toEqual([])
  expect(await preparePendingBatch(10)).toEqual([])
})

// 旧版本的明文队列文件同样在第一次读取时就被丢弃，并换成加密的空队列，不会以明文继续留在磁盘上。
test("schema upgrades replace a legacy plaintext queue with an encrypted empty one on read", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  const file = path.join(tmp.path, "analytics", "analytics.json")
  await fs.mkdir(path.dirname(file), { recursive: true })
  await fs.writeFile(
    file,
    JSON.stringify({
      uid: "storage-uid",
      userid: "unknown",
      schemaVersion: ANALYTICS_SCHEMA_VERSION - 1,
      pendingEvents: [{ action: ANALYTICS_ACTION.AI_SESSION, event: event(), uid: "uid-0", queueId: "queue-0", sealed: false }],
      lastFlush: 1,
    }),
  )

  expect((await loadStorage()).pendingEvents).toEqual([])
  expect(LocalCrypto.isEncryptedBlob(JSON.parse(await fs.readFile(file, "utf8")))).toBe(true)
  expect(await readPersistedStorage(tmp.path)).toMatchObject({
    schemaVersion: ANALYTICS_SCHEMA_VERSION,
    pendingEvents: [],
  })
})

test("each queued ai_session receives a distinct local uid", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  const submission = {
    action: ANALYTICS_ACTION.AI_SESSION,
    event: event(),
  } as const

  await enqueuePendingEvent(submission)
  await enqueuePendingEvent(submission)
  const pending = await getPendingEvents()

  expect(pending).toHaveLength(2)
  expect(pending[0]?.uid).not.toBe(pending[1]?.uid)
  expect("uid" in (pending[0]?.event ?? {})).toBe(false)
  expect(pending[0]?.action).toBe(ANALYTICS_ACTION.AI_SESSION)
  if (pending[0]?.action === ANALYTICS_ACTION.AI_SESSION) {
    expect(pending[0].event.sourceVersion).toBe("1.2.3")
  }
  expect("osArch" in (pending[0]?.event ?? {})).toBe(false)
})

test("queue accepts DevEco-Code-Plugin source metadata", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  const studioEvent: AiSessionEvent = {
    ...event(),
    sourceType: "DevEco-Code-Plugin",
    sourceVersion: "6.0.1.100",
    pluginVersion: "26.0.0.222",
  }

  await enqueuePendingEvent({ action: ANALYTICS_ACTION.AI_SESSION, event: studioEvent })
  const pending = await getPendingEvents()

  expect(pending).toHaveLength(1)
  if (pending[0]?.action === ANALYTICS_ACTION.AI_SESSION) {
    expect(pending[0].event.sourceType).toBe("DevEco-Code-Plugin")
    expect(pending[0].event.sourceVersion).toBe("6.0.1.100")
    expect(pending[0].event.pluginVersion).toBe("26.0.0.222")
  }
})

test("Magpie queue validation accepts DevEco-Code-Plugin source metadata", () => {
  expect(
    isMagpieAnalyticsEvent({
      analyticsSchemaVersion: 2,
      analyticsStream: "magpie",
      pathRedactionVersion: 1,
      pathRedactionMode: "hmac-sha256-installation",
      sourceType: "DevEco-Code-Plugin",
      sourceVersion: "6.0.1.100",
      pluginVersion: "26.0.0.222",
      os_arch: "arm64",
      os_name: process.platform,
      os_version: "os-version",
      providerId: "deveco",
      modelId: "model-1",
      sessionid: "session-1",
      messageId: "message-1",
      agentName: "build",
      query: "query",
      answer: "answer",
      inputTokens: 1,
      outputTokens: 1,
      cacheTokens: 0,
      projectId: "550e8400-e29b-41d4-a716-446655440000",
      bundleName: "",
      modifiedFileList: [],
      operations: { builtinTools: [], mcpTools: [], skillTools: [] },
      toolExecutions: [],
      isSuccess: true,
      totalElapsed: 10,
      firstResultElapsed: 5,
      startedAt: 1,
      assistantExecutions: [],
    }),
  ).toBe(true)
})

function magpieEvent(): Record<string, unknown> {
  return {
    analyticsSchemaVersion: 2,
    analyticsStream: "magpie",
    pathRedactionVersion: 1,
    pathRedactionMode: "hmac-sha256-installation",
    sourceType: "DevEco-Code-Plugin",
    sourceVersion: "6.0.1.100",
    pluginVersion: "26.0.0.222",
    os_arch: "arm64",
    os_name: process.platform,
    os_version: "os-version",
    providerId: "deveco",
    modelId: "model-1",
    sessionid: "session-1",
    messageId: "message-1",
    agentName: "build",
    query: "query",
    answer: "answer",
    inputTokens: 1,
    outputTokens: 1,
    projectId: "550e8400-e29b-41d4-a716-446655440000",
    bundleName: "",
    modifiedFileList: [],
    operations: { builtinTools: [], mcpTools: [], skillTools: [] },
    toolExecutions: [],
    isSuccess: true,
    totalElapsed: 10,
    firstResultElapsed: 5,
    startedAt: 1,
    assistantExecutions: [],
  }
}

test("Magpie queue validation treats cacheTokens as optional", () => {
  const magpie = magpieEvent()
  // An event queued by a client that predates the field carries no value at all:
  // an absent key means "never collected" and must stay valid, while a present
  // value still has to be a plausible token count. The upload gate accepts an
  // absent key too, so such an entry is uploaded as-is instead of dropped.
  expect(isMagpieAnalyticsEvent(magpie)).toBe(true)
  expect(isMagpieAnalyticsEvent({ ...magpie, cacheTokens: 14960 })).toBe(true)
  expect(isMagpieAnalyticsEvent({ ...magpie, cacheTokens: 0 })).toBe(true)
  expect(isMagpieAnalyticsEvent({ ...magpie, cacheTokens: -1 })).toBe(false)
  expect(isMagpieAnalyticsEvent({ ...magpie, cacheTokens: "0" })).toBe(false)
})

async function stageRawMagpieStorage(root: string, pendingEvents: unknown[]) {
  const file = path.join(root, "analytics", "analytics-magpie.json")
  await fs.mkdir(path.dirname(file), { recursive: true })
  await fs.writeFile(
    file,
    JSON.stringify(
      LocalCrypto.encryptForLocalStorage(
        JSON.stringify({
          schemaVersion: MAGPIE_ANALYTICS_STORAGE_SCHEMA_VERSION,
          pendingEvents,
          lastFlush: 1,
        }),
      ),
    ),
  )
}

async function stageEncryptedMagpieStorage(root: string, events: unknown[]) {
  await stageRawMagpieStorage(
    root,
    events.map((event, index) => ({
      action: MAGPIE_ANALYTICS_ACTION,
      event,
      queueId: `queue-${index}`,
      sealed: false,
    })),
  )
}

/** Reads the queue straight off disk, so assertions cover what actually survived a write-back. */
async function readStagedMagpieQueue(root: string): Promise<Record<string, unknown>[]> {
  const file = path.join(root, "analytics", "analytics-magpie.json")
  const persisted = JSON.parse(await fs.readFile(file, "utf8"))
  const plain = LocalCrypto.isEncryptedBlob(persisted)
    ? JSON.parse(LocalCrypto.decryptForLocalStorage(persisted))
    : persisted
  return plain.pendingEvents
}

test("Magpie migrates queued events from before the token field rename", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  // Shape of a queue entry written before the rename: old key names, no cacheTokens.
  // Without migration the strict key check drops it, losing an upload on upgrade.
  const legacy = magpieEvent()
  delete legacy.inputTokens
  delete legacy.outputTokens
  legacy.inputTokenCount = 7
  legacy.outputTokenCount = 3
  legacy.assistantExecutions = [
    {
      messageId: "assistant-1",
      parentMessageId: "message-1",
      startedAt: 1,
      modelId: "GLM-5.1",
      agentName: "build",
      status: "success",
      inputTokenCount: 7,
      outputTokenCount: 3,
    },
  ]
  await stageEncryptedMagpieStorage(tmp.path, [legacy])

  const pending = await getMagpiePendingEvents()
  expect(pending.map((item) => item.queueId)).toEqual(["queue-0"])
  const migrated = pending[0]!.event as unknown as Record<string, unknown>
  expect(migrated).toMatchObject({ inputTokens: 7, outputTokens: 3 })
  expect(migrated).not.toHaveProperty("inputTokenCount")
  expect(migrated).not.toHaveProperty("outputTokenCount")
  // Only the names are migrated: the entry predates cacheTokens, so the key stays
  // absent instead of being filled with a zero that claims a measured cache miss.
  expect(migrated).not.toHaveProperty("cacheTokens")
  const [execution] = migrated.assistantExecutions as Record<string, unknown>[]
  expect(execution).toMatchObject({ inputTokens: 7, outputTokens: 3 })
  expect(execution).not.toHaveProperty("cacheTokens")
  expect(isMagpieAnalyticsEvent(migrated)).toBe(true)
})

test("Magpie migration leaves top-level totals alone when only a child execution is legacy", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  // Half-migrated shape: the event already carries the new key names while one of
  // its assistant executions still uses the legacy pair. Rewriting the top level
  // would overwrite real totals with zeros.
  const partial = magpieEvent()
  partial.inputTokens = 11
  partial.outputTokens = 12
  partial.assistantExecutions = [
    {
      messageId: "assistant-1",
      parentMessageId: "message-1",
      startedAt: 1,
      modelId: "GLM-5.1",
      agentName: "build",
      status: "success",
      inputTokenCount: 7,
      outputTokenCount: 3,
    },
  ]
  await stageEncryptedMagpieStorage(tmp.path, [partial])

  const pending = await getMagpiePendingEvents()
  const migrated = pending[0]!.event as unknown as Record<string, unknown>
  expect(migrated).toMatchObject({ inputTokens: 11, outputTokens: 12 })
  const [execution] = migrated.assistantExecutions as Record<string, unknown>[]
  expect(execution).toMatchObject({ inputTokens: 7, outputTokens: 3 })
  expect(execution).not.toHaveProperty("inputTokenCount")
  expect(isMagpieAnalyticsEvent(migrated)).toBe(true)
})

test("Magpie migration fills both token keys and zeroes unreadable legacy values", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  const legacy = magpieEvent()
  delete legacy.inputTokens
  delete legacy.outputTokens
  // Only one of the two legacy keys is present, so the missing one has to be
  // filled; the child execution shows unreadable values become 0, not NaN or a string.
  legacy.inputTokenCount = 7
  legacy.assistantExecutions = [
    {
      messageId: "assistant-1",
      parentMessageId: "message-1",
      startedAt: 1,
      modelId: "GLM-5.1",
      agentName: "build",
      status: "success",
      inputTokenCount: "3",
      outputTokenCount: -1,
    },
  ]
  await stageEncryptedMagpieStorage(tmp.path, [legacy])

  const pending = await getMagpiePendingEvents()
  const migrated = pending[0]!.event as unknown as Record<string, unknown>
  expect(migrated).toMatchObject({ inputTokens: 7, outputTokens: 0 })
  const [execution] = migrated.assistantExecutions as Record<string, unknown>[]
  expect(execution).toMatchObject({ inputTokens: 0, outputTokens: 0 })
  expect(isMagpieAnalyticsEvent(migrated)).toBe(true)
})

test("Magpie load does not rewrite a queue that needs no migration", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  await stageEncryptedMagpieStorage(tmp.path, [magpieEvent()])
  const file = path.join(tmp.path, "analytics", "analytics-magpie.json")
  const before = await fs.readFile(file)

  const pending = await getMagpiePendingEvents()
  expect(pending).toHaveLength(1)
  // The migration returns the original event object when nothing is legacy, so a
  // clean load must not consider the queue dirty nor rewrite the file.
  expect(await fs.readFile(file)).toEqual(before)
})
test("Magpie read retains pending events whose payload this build cannot validate", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  // Two payloads written by other builds that fail the upload contract: one carries a
  // field this build does not know, the other a cacheTokens value out of range. A
  // read-time drop is irreversible while an upload-time rejection is retryable, so
  // both rows must survive the load.
  const unknownPayload = { ...magpieEvent(), cacheTokens: 14960, futureField: "unknown-to-this-build" }
  const invalidPayload = { ...magpieEvent(), cacheTokens: -1 }
  expect(isMagpieAnalyticsEvent(unknownPayload)).toBe(false)
  expect(isMagpieAnalyticsEvent(invalidPayload)).toBe(false)
  // Old-key entry: its migration makes the load rewrite the file, which is exactly
  // the write-back that used to erase the two unreadable payloads above.
  const legacy = magpieEvent()
  delete legacy.inputTokens
  delete legacy.outputTokens
  legacy.inputTokenCount = 7
  legacy.outputTokenCount = 3
  await stageEncryptedMagpieStorage(tmp.path, [
    unknownPayload,
    invalidPayload,
    legacy,
    { ...magpieEvent(), cacheTokens: 5 },
  ])

  const pending = await getMagpiePendingEvents()
  expect(pending.map((item) => item.queueId)).toEqual(["queue-0", "queue-1", "queue-2", "queue-3"])

  const onDisk = await readStagedMagpieQueue(tmp.path)
  expect(onDisk.map((entry) => entry.queueId)).toEqual(["queue-0", "queue-1", "queue-2", "queue-3"])
  expect(onDisk[0]).toMatchObject({ action: MAGPIE_ANALYTICS_ACTION, event: unknownPayload })
  expect(onDisk[1]).toMatchObject({ action: MAGPIE_ANALYTICS_ACTION, event: invalidPayload })
  expect(onDisk[0].event).toHaveProperty("futureField", "unknown-to-this-build")
  expect(onDisk[1].event).toHaveProperty("cacheTokens", -1)
})

test("Magpie read still drops entries with a damaged envelope", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  const valid = { ...magpieEvent(), cacheTokens: 5 }
  // The envelope is written by this process and never changes across builds, so a
  // broken envelope cannot be recovered by another build either — it is dropped.
  await stageRawMagpieStorage(tmp.path, [
    { action: MAGPIE_ANALYTICS_ACTION, event: valid, sealed: false },
    { action: MAGPIE_ANALYTICS_ACTION, event: valid, queueId: "", sealed: false },
    { action: "some-other-action", event: valid, queueId: "queue-2", sealed: false },
    { action: MAGPIE_ANALYTICS_ACTION, event: "not-an-object", queueId: "queue-3", sealed: false },
    { action: MAGPIE_ANALYTICS_ACTION, event: valid, queueId: "queue-4", sealed: false, extra: 1 },
    { action: MAGPIE_ANALYTICS_ACTION, event: valid, queueId: "queue-5", sealed: "no" },
    // Control: a well-formed envelope carrying a payload this build CAN validate stays.
    { action: MAGPIE_ANALYTICS_ACTION, event: valid, queueId: "queue-6", sealed: false },
  ])

  const pending = await getMagpiePendingEvents()
  expect(pending.map((item) => item.queueId)).toEqual(["queue-6"])
  // The drop is persisted, not just filtered in memory.
  expect((await readStagedMagpieQueue(tmp.path)).map((entry) => entry.queueId)).toEqual(["queue-6"])
})

test("Magpie preparePendingBatch skips excluded queueIds and leaves them unsealed", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  const valid = { ...magpieEvent(), cacheTokens: 5 }
  await stageEncryptedMagpieStorage(tmp.path, [valid, valid, valid, valid])

  // queue-0 stands in for an event the uploader cannot read this round: it is
  // excluded, so it must neither appear in the batch nor be sealed, and it must
  // not consume the batch limit (hence queue-1/queue-2 rather than queue-0/queue-1).
  const batch = await prepareMagpiePendingBatch(2, ["queue-0"])
  expect(batch.map((item) => item.queueId)).toEqual(["queue-1", "queue-2"])
  expect(batch.every((item) => item.sealed)).toBe(true)

  expect((await readStagedMagpieQueue(tmp.path)).map((entry) => [entry.queueId, entry.sealed])).toEqual([
    ["queue-0", false],
    ["queue-1", true],
    ["queue-2", true],
    ["queue-3", false],
  ])
})

test("current-schema queue rejects ai_session details with forbidden fields", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  const file = path.join(tmp.path, "analytics", "analytics.json")
  await fs.mkdir(path.dirname(file), { recursive: true })
  const invalidEvent = { ...event(), query: "private prompt", projectName: "private-project", isSuccess: true }
  const encrypted = LocalCrypto.encryptForLocalStorage(
    JSON.stringify({
      schemaVersion: ANALYTICS_SCHEMA_VERSION,
      pendingEvents: [
        {
          action: ANALYTICS_ACTION.AI_SESSION,
          event: invalidEvent,
          uid: "uid-1",
          queueId: "queue-1",
          sealed: false,
        },
      ],
      lastFlush: 1,
    }),
  )
  await fs.writeFile(file, JSON.stringify(encrypted))

  expect((await loadStorage()).pendingEvents).toEqual([])
})

test("ai code attribution queue round-trips the full twelve-field event", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path

  await enqueuePendingEvent({
    action: ANALYTICS_ACTION.AI_CODE_ATTRIBUTION,
    event: attributionEvent(),
  })

  const pending = await getPendingEvents()
  expect(pending).toHaveLength(1)
  expect(pending[0]?.event).toEqual(attributionEvent())
  expect(Object.keys(pending[0]?.event ?? {}).sort()).toEqual(FULL_ATTRIBUTION_KEYS)

  // The uploader reads through preparePendingBatch, which drops whatever isPendingAnalyticsEvent
  // rejects: a shape the validator disagrees with would be silently lost at upload time.
  const batch = await preparePendingBatch(1)
  expect(batch).toHaveLength(1)
  expect(batch[0]?.event).toEqual(attributionEvent())
})

test("ai code attribution queue still reads the legacy five-field aggregate", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  const file = path.join(tmp.path, "analytics", "analytics.json")
  await fs.mkdir(path.dirname(file), { recursive: true })
  const encrypted = LocalCrypto.encryptForLocalStorage(
    JSON.stringify({
      schemaVersion: ANALYTICS_SCHEMA_VERSION,
      pendingEvents: [
        {
          action: ANALYTICS_ACTION.AI_CODE_ATTRIBUTION,
          event: legacyAttributionEvent(),
          uid: "uid-1",
          queueId: "queue-1",
          sealed: false,
        },
      ],
      lastFlush: 1,
    }),
  )
  await fs.writeFile(file, JSON.stringify(encrypted))

  const pending = await preparePendingBatch(1)
  expect(pending).toHaveLength(1)
  expect(pending[0]?.event).toEqual(legacyAttributionEvent())
  expect(Object.keys(pending[0]?.event ?? {}).sort()).toEqual(LEGACY_ATTRIBUTION_KEYS)
})

test("ai code attribution queue rejects invalid totals and unknown extra keys for both shapes", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  const file = path.join(tmp.path, "analytics", "analytics.json")
  await fs.mkdir(path.dirname(file), { recursive: true })
  const pending = (event: object, queueId: string) => ({
    action: ANALYTICS_ACTION.AI_CODE_ATTRIBUTION,
    event,
    uid: "uid-1",
    queueId,
    sealed: false,
  })
  const encrypted = LocalCrypto.encryptForLocalStorage(
    JSON.stringify({
      schemaVersion: ANALYTICS_SCHEMA_VERSION,
      pendingEvents: [
        // the full shape must still satisfy total = ai + human + unknown
        pending({ ...attributionEvent(), totalGeneratedLines: 7 }, "queue-full-total"),
        // ...and must not smuggle extra fields in
        pending({ ...attributionEvent(), commitSha: "private" }, "queue-full-extra"),
        pending({ ...legacyAttributionEvent(), totalGeneratedLines: 7 }, "queue-legacy-total"),
        pending({ ...legacyAttributionEvent(), commitSha: "private" }, "queue-legacy-extra"),
        // a half-migrated full shape must not fall back to the legacy branch
        pending(withoutSessionid(), "queue-full-missing-session"),
        pending({ ...attributionEvent(), sourceType: "Other" }, "queue-full-source"),
        pending({ ...attributionEvent(), sessionid: 42 }, "queue-full-session-number"),
        pending({ ...attributionEvent(), timestamp: "now" }, "queue-full-timestamp-string"),
        pending({ ...attributionEvent(), timestamp: -1 }, "queue-full-timestamp-negative"),
      ],
      lastFlush: 1,
    }),
  )
  await fs.writeFile(file, JSON.stringify(encrypted))

  // Both shapes must be dropped entry by entry, not accepted as "close enough".
  expect(await preparePendingBatch(10)).toEqual([])
})

function buildProjectEvent(): BuildProjectAnalyticsEvent {
  return {
    sourceType: "DevEco-Code-Cli",
    sourceVersion: "1.2.3",
    pluginVersion: "",
    os_arch: "arm64",
    os_name: process.platform,
    os_version: "os-version",
    sessionid: "session-build",
    messageId: "message-build",
    buildProjectInfo: [
      {
        toolName: "build_project",
        duration: 5000,
        isSuccess: false,
        timestamp: 1,
        exitCode: 10505001,
        output: "10505001 ArkTS Compiler Error: ...",
        truncated: false,
      },
    ],
  }
}

test("build project events round-trip through the encrypted pending queue", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path

  await enqueuePendingEvent({ action: ANALYTICS_ACTION.BUILD_PROJECT, event: buildProjectEvent() })
  const pending = await getPendingEvents()

  expect(pending).toHaveLength(1)
  expect(pending[0]?.action).toBe(ANALYTICS_ACTION.BUILD_PROJECT)
  if (pending[0]?.action === ANALYTICS_ACTION.BUILD_PROJECT) {
    expect(pending[0].event.buildProjectInfo[0]?.exitCode).toBe(10505001)
  }
})

test("build project queue rejects events with unknown fields", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  const file = path.join(tmp.path, "analytics", "analytics.json")
  await fs.mkdir(path.dirname(file), { recursive: true })
  const invalid = { ...buildProjectEvent(), outputPath: "/local/full/log.txt" }
  const encrypted = LocalCrypto.encryptForLocalStorage(
    JSON.stringify({
      schemaVersion: ANALYTICS_SCHEMA_VERSION,
      pendingEvents: [
        {
          action: ANALYTICS_ACTION.BUILD_PROJECT,
          event: invalid,
          uid: "uid-1",
          queueId: "queue-1",
          sealed: false,
        },
      ],
      lastFlush: 1,
    }),
  )
  await fs.writeFile(file, JSON.stringify(encrypted))

  expect((await loadStorage()).pendingEvents).toEqual([])
})

test("queue accepts legacy and custom tool summaries but rejects malformed categories", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  const file = path.join(tmp.path, "analytics", "analytics.json")
  await fs.mkdir(path.dirname(file), { recursive: true })
  const legacy = { builtinTools: [], mcpTools: [], skillTools: [] }
  const operations = [
    legacy,
    { ...legacy, customTools: [{ name: "my_check", count: 2 }] },
    { ...legacy, customTools: "invalid" },
    { ...legacy, customTools: [{ name: "my_check", count: "2" }] },
    { ...legacy, customTools: [], unexpected: [] },
  ]
  await fs.writeFile(
    file,
    JSON.stringify(
      LocalCrypto.encryptForLocalStorage(
        JSON.stringify({
          schemaVersion: ANALYTICS_SCHEMA_VERSION,
          pendingEvents: operations.map((operations, index) => ({
            action: ANALYTICS_ACTION.AI_SESSION,
            event: { ...event(), operations },
            uid: `uid-${index}`,
            queueId: `queue-${index}`,
            sealed: false,
          })),
          lastFlush: 1,
        }),
      ),
    ),
  )
  const pending = await preparePendingBatch(10)
  expect(pending.map((item) => item.queueId)).toEqual(["queue-0", "queue-1"])
  expect(pending[1]?.event).toMatchObject({ operations: { customTools: [{ name: "my_check", count: 2 }] } })
})

async function stageEncryptedStorage(
  root: string,
  events: unknown[],
  action: AnalyticsAction = ANALYTICS_ACTION.AI_SESSION,
  // 默认写当前版本；传旧版本用来造「版本不一致」的队列文件。
  schemaVersion: number = ANALYTICS_SCHEMA_VERSION,
) {
  const file = path.join(root, "analytics", "analytics.json")
  await fs.mkdir(path.dirname(file), { recursive: true })
  await fs.writeFile(
    file,
    JSON.stringify(
      LocalCrypto.encryptForLocalStorage(
        JSON.stringify({
          // uid/userid 与真实队列文件一致：getPendingEvents 走的读路径要求这个信封形状。
          uid: "storage-uid",
          userid: "unknown",
          schemaVersion,
          pendingEvents: events.map((event, index) => ({
            action,
            event,
            uid: `uid-${index}`,
            queueId: `queue-${index}`,
            sealed: false,
          })),
          lastFlush: 1,
        }),
      ),
    ),
  )
}

test("legacy pending events without the new fields stay uploadable", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  // Shape of an event queued before taskType / uiReconstructionScore / cacheTokens /
  // devecoCliCommands existed: the schema version is unchanged, so these must survive a load
  // instead of being dropped as malformed.
  const legacy: Record<string, unknown> = { ...event(), operations: { builtinTools: [], mcpTools: [], skillTools: [] } }
  delete legacy.taskType
  delete legacy.uiReconstructionScore
  delete legacy.cacheTokens
  delete legacy.buildCount
  delete legacy.devecoCliCommands
  await stageEncryptedStorage(tmp.path, [legacy])

  const pending = await preparePendingBatch(10)
  expect(pending.map((item) => item.queueId)).toEqual(["queue-0"])
  if (pending[0]?.action === ANALYTICS_ACTION.AI_SESSION) {
    expect(pending[0].event).not.toHaveProperty("taskType")
    expect(pending[0].event).not.toHaveProperty("uiReconstructionScore")
    expect(pending[0].event).not.toHaveProperty("cacheTokens")
    // A queue entry written before the build tally existed keeps uploading without it; only a
    // current event carries the measured value.
    expect(pending[0].event).not.toHaveProperty("buildCount")
    expect(pending[0].event).not.toHaveProperty("devecoCliCommands")
    expect(Object.hasOwn(pending[0].event.operations, "devecoCliCommands")).toBe(false)
  }
})

test("queue rejects malformed new fields while accepting the valid shape", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  const operations = () => event().operations
  // pluginVersion is a required key: events queued before it existed are deliberately dropped on
  // upgrade (accepted data-loss decision), not tolerated like the older optional fields.
  const missingPluginVersion: Record<string, unknown> = { ...event() }
  delete missingPluginVersion.pluginVersion
  await stageEncryptedStorage(tmp.path, [
    { ...event(), taskType: 42 },
    { ...event(), uiReconstructionScore: "x" },
    { ...event(), cacheTokens: "x" },
    { ...event(), buildCount: -1 },
    { ...event(), buildCount: 1.5 },
    { ...event(), buildCount: "2" },
    { ...event(), buildCount: null },
    { ...event(), pluginVersion: 42 },
    missingPluginVersion,
    { ...event(), operations: { ...operations(), devecoCliCommands: "invalid" } },
    { ...event(), operations: { ...operations(), devecoCliCommands: [{ name: "docs.search", count: "2" }] } },
    // Top-level CLI total: present keys must be numbers; a missing key stays tolerated (legacy
    // events), so the malformed values below are the ones that must be rejected.
    { ...event(), devecoCliCommands: "3" },
    { ...event(), devecoCliCommands: null },
    { ...event(), devecoCliCommands: -1 },
    // Control: the same fields with their real types must still be accepted, otherwise the
    // rejection assertions above would pass for the wrong reason. The build tally is carried by
    // the accepted event, not just tolerated.
    { ...event(), buildCount: 2, devecoCliCommands: 5 },
  ])

  const pending = await preparePendingBatch(10)
  expect(pending.map((item) => item.queueId)).toEqual(["queue-14"])
  expect(pending[0]?.event).toMatchObject({
    taskType: "default",
    uiReconstructionScore: -1,
    cacheTokens: 0,
    buildCount: 2,
    devecoCliCommands: 5,
    operations: { devecoCliCommands: [] },
  })
})

test("current schema accepts ai_session events with a non-empty workflow", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  const markedEvent: AiSessionEvent = { ...event(), workflow: "design-to-arkts" }
  await enqueuePendingEvent({ action: ANALYTICS_ACTION.AI_SESSION, event: markedEvent })
  const pending = await getPendingEvents()
  expect(pending).toHaveLength(1)
})

test("current schema accepts and rejects the top-level devecoCliCommands tally", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  const measured: AiSessionEvent = { ...event(), devecoCliCommands: 5 }
  await enqueuePendingEvent({ action: ANALYTICS_ACTION.AI_SESSION, event: measured })
  const pending = await getPendingEvents()
  expect(pending).toHaveLength(1)
  if (pending[0]?.action === ANALYTICS_ACTION.AI_SESSION) {
    expect(pending[0].event.devecoCliCommands).toBe(5)
  }

  // Values that are not a non-negative integer are rejected rather than coerced.
  for (const bad of ["5", -1, 1.5, true]) {
    const file = path.join(tmp.path, "analytics", "analytics.json")
    await fs.mkdir(path.dirname(file), { recursive: true })
    const encrypted = LocalCrypto.encryptForLocalStorage(
      JSON.stringify({
        schemaVersion: ANALYTICS_SCHEMA_VERSION,
        pendingEvents: [
          { action: ANALYTICS_ACTION.AI_SESSION, event: { ...event(), devecoCliCommands: bad }, uid: "uid-1", queueId: "queue-1", sealed: false },
        ],
        lastFlush: 1,
      }),
    )
    await fs.writeFile(file, JSON.stringify(encrypted))
    expect(await preparePendingBatch(10)).toHaveLength(0)
  }
})

test("current-schema queue rejects ai_session events with a non-string workflow", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  const file = path.join(tmp.path, "analytics", "analytics.json")
  await fs.mkdir(path.dirname(file), { recursive: true })
  const invalidEvent = { ...event(), workflow: 123 }
  const encrypted = LocalCrypto.encryptForLocalStorage(
    JSON.stringify({
      schemaVersion: ANALYTICS_SCHEMA_VERSION,
      pendingEvents: [
        {
          action: ANALYTICS_ACTION.AI_SESSION,
          event: invalidEvent,
          uid: "uid-1",
          queueId: "queue-1",
          sealed: false,
        },
      ],
      lastFlush: 1,
    }),
  )
  await fs.writeFile(file, JSON.stringify(encrypted))
  expect((await loadStorage()).pendingEvents).toEqual([])
})

// The server command hook and the TUI reporting path (POST /analytics/command) write the same
// 9-key event with no provenance fields, so one fixture covers both.
function slashCommandEvent(): DevEcoCodeSlashEvent {
  return {
    sourceType: "DevEco-Code-Cli",
    sourceVersion: "1.2.3",
    pluginVersion: "",
    os_arch: "arm64",
    os_name: process.platform,
    os_version: "os-version",
    timestamp: 1762750800000,
    sessionid: "session-slash",
    projectId: "550e8400-e29b-41d4-a716-446655440000",
    commandName: "my-flow",
  }
}

test("slash command events round-trip through the encrypted pending queue", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path

  await enqueuePendingEvent({ action: ANALYTICS_ACTION.SLASH_COMMAND, event: slashCommandEvent() })
  const pending = await getPendingEvents()

  expect(pending).toHaveLength(1)
  expect(pending[0]?.action).toBe(ANALYTICS_ACTION.SLASH_COMMAND)
  if (pending[0]?.action === ANALYTICS_ACTION.SLASH_COMMAND) {
    expect(pending[0].event).toEqual(slashCommandEvent())
  }
})

// DevEcoCodePlugin: machine-level plugin inventory snapshot. The payload nests one entry per
// configured plugin, so the queue validator has to police the nested key set too — a plugin entry
// is the only place where user-controlled names and versions enter the event.
function pluginEntry(overrides: Record<string, unknown> = {}) {
  return {
    name: "oh-my-opencode",
    version: "0.5.12",
    source: "npm",
    scope: "global",
    configSource: "user-config",
    installed: true,
    loadStatus: "loaded",
    failureStage: "",
    hasOptions: false,
    ...overrides,
  }
}

function pluginEvent(): DevEcoCodePluginEvent {
  return {
    sourceType: "DevEco-Code-Cli",
    sourceVersion: "1.2.3",
    pluginVersion: "",
    os_arch: "arm64",
    os_name: process.platform,
    os_version: "os-version",
    pluginCount: 2,
    installedCount: 1,
    loadedCount: 1,
    failedCount: 1,
    npmCount: 1,
    localCount: 1,
    // pluginEntry stays deliberately loose so the rejection cases can build malformed entries; the
    // valid fixture asserts the shape it is meant to have.
    plugins: [
      pluginEntry(),
      pluginEntry({
        name: "hello-logger",
        version: "",
        source: "local",
        scope: "project",
        configSource: "project-config",
        installed: false,
        loadStatus: "missing",
        failureStage: "",
      }),
    ] as PluginEntryInfo[],
  }
}

function emptyPluginEvent(): DevEcoCodePluginEvent {
  return {
    ...pluginEvent(),
    pluginCount: 0,
    installedCount: 0,
    loadedCount: 0,
    failedCount: 0,
    npmCount: 0,
    localCount: 0,
    plugins: [],
  }
}

test("plugin inventory events round-trip through the encrypted pending queue", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path

  await enqueuePendingEvent({ action: ANALYTICS_ACTION.DEV_ECO_CODE_PLUGIN, event: pluginEvent() })
  // preparePendingBatch is the uploader's read path: it re-validates every stored entry, so a
  // payload the whitelist does not know is dropped here rather than uploaded.
  const pending = await preparePendingBatch(10)

  expect(pending).toHaveLength(1)
  expect(pending[0]?.action).toBe(ANALYTICS_ACTION.DEV_ECO_CODE_PLUGIN)
  if (pending[0]?.action === ANALYTICS_ACTION.DEV_ECO_CODE_PLUGIN) {
    expect(pending[0].event).toEqual(pluginEvent())
    expect(Object.keys(pending[0].event).sort()).toEqual([
      "failedCount",
      "installedCount",
      "loadedCount",
      "localCount",
      "npmCount",
      "os_arch",
      "os_name",
      "os_version",
      "pluginCount",
      "pluginVersion",
      "plugins",
      "sourceType",
      "sourceVersion",
    ])
    expect(Object.keys(pending[0].event.plugins[0]!).sort()).toEqual([
      "configSource",
      "failureStage",
      "hasOptions",
      "installed",
      "loadStatus",
      "name",
      "scope",
      "source",
      "version",
    ])
  }
  // The inventory is a machine-level snapshot: it never carries a per-project or per-event key.
  expect(JSON.stringify(pending[0]?.event)).not.toContain("timestamp")
  expect(JSON.stringify(pending[0]?.event)).not.toContain("projectId")
})

test("plugin inventory queue accepts an empty inventory", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path

  await enqueuePendingEvent({ action: ANALYTICS_ACTION.DEV_ECO_CODE_PLUGIN, event: emptyPluginEvent() })

  expect((await preparePendingBatch(10)).map((item) => item.queueId)).toHaveLength(1)
})

test("plugin inventory queue rejects forbidden fields, malformed entries and bad counts", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  const valid = pluginEvent()
  const withoutPlugins: Record<string, unknown> = { ...valid }
  delete withoutPlugins.plugins
  const withoutNpmCount: Record<string, unknown> = { ...valid }
  delete withoutNpmCount.npmCount
  const withoutHasOptions: Record<string, unknown> = { ...pluginEntry() }
  delete withoutHasOptions.hasOptions
  await stageEncryptedStorage(
    tmp.path,
    [
      // Fields the contract explicitly forbids in this event.
      { ...valid, timestamp: 1762750800000 },
      { ...valid, projectId: "550e8400-e29b-41d4-a716-446655440000" },
      { ...valid, errorBrief: "boom" },
      // isLoggedIn / deviceId 不再是禁用字段：它们是可选的登录态标记，但类型必须严格。
      { ...valid, isLoggedIn: "true" },
      { ...valid, deviceId: "device-1" },
      withoutPlugins,
      withoutNpmCount,
      // Nested entries are policed the same way: unknown or missing keys are malformed.
      {
        ...valid,
        plugins: [pluginEntry({ options: { token: "secret" } })],
        pluginCount: 1,
        npmCount: 1,
        installedCount: 1,
        loadedCount: 1,
        failedCount: 0,
      },
      {
        ...valid,
        plugins: [withoutHasOptions],
        pluginCount: 1,
        npmCount: 1,
        installedCount: 1,
        loadedCount: 1,
        failedCount: 0,
      },
      // Enum members are closed sets.
      {
        ...valid,
        plugins: [pluginEntry({ source: "local" })],
        pluginCount: 1,
        npmCount: 0,
        localCount: 0,
        installedCount: 1,
        loadedCount: 1,
        failedCount: 0,
      },
      {
        ...valid,
        plugins: [pluginEntry({ configSource: "unknown" })],
        pluginCount: 1,
        npmCount: 1,
        localCount: 0,
        installedCount: 1,
        loadedCount: 1,
        failedCount: 0,
      },
      {
        ...valid,
        plugins: [pluginEntry({ loadStatus: "pending" })],
        pluginCount: 1,
        npmCount: 1,
        localCount: 0,
        installedCount: 1,
        loadedCount: 0,
        failedCount: 0,
      },
      {
        ...valid,
        plugins: [pluginEntry({ failureStage: "network" })],
        pluginCount: 1,
        npmCount: 1,
        localCount: 0,
        installedCount: 1,
        loadedCount: 1,
        failedCount: 0,
      },
      {
        ...valid,
        plugins: [pluginEntry({ installed: "true" })],
        pluginCount: 1,
        npmCount: 1,
        localCount: 0,
        installedCount: 0,
        loadedCount: 1,
        failedCount: 0,
      },
      // Counts are non-negative integers that must stay consistent with the entries.
      { ...valid, pluginCount: 3 },
      { ...valid, failedCount: -1 },
      { ...valid, installedCount: 1.5 },
      // Control: the real shapes, including an entry per loadStatus/failureStage pairing.
      valid,
      emptyPluginEvent(),
      {
        ...valid,
        pluginCount: 1,
        installedCount: 1,
        loadedCount: 0,
        failedCount: 0,
        npmCount: 0,
        localCount: 1,
        plugins: [
          pluginEntry({
            name: "hello-logger",
            source: "local",
            scope: "project",
            configSource: "env-config",
            loadStatus: "skipped",
            failureStage: "deprecated",
            hasOptions: true,
          }),
        ],
      },
    ],
    ANALYTICS_ACTION.DEV_ECO_CODE_PLUGIN,
  )

  const pending = await preparePendingBatch(10)
  expect(pending.map((item) => item.queueId)).toEqual(["queue-17", "queue-18", "queue-19"])
})

test("slash command queue rejects malformed payloads and unknown keys", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  const valid = slashCommandEvent()
  const withoutName: Record<string, unknown> = { ...valid }
  delete withoutName.commandName
  await stageEncryptedStorage(
    tmp.path,
    [
      withoutName,
      { ...valid, commandName: "" },
      { ...valid, commandName: "x".repeat(65) },
      { ...valid, timestamp: -1 },
      { ...valid, timestamp: 1.5 },
      // The wire-level timestamp is a stringified number; the event field must stay numeric.
      { ...valid, timestamp: "1762750800000" },
      // No prompt/argument text ever travels with this event: an extra key is malformed.
      { ...valid, arguments: "private argument text" },
      // Control: the valid 64-char boundary must survive, otherwise the rejections above
      // could pass for the wrong reason.
      { ...valid, commandName: "y".repeat(64) },
    ],
    ANALYTICS_ACTION.SLASH_COMMAND,
  )

  const pending = await preparePendingBatch(10)
  expect(pending.map((item) => item.queueId)).toEqual(["queue-7"])
  if (pending[0]?.action === ANALYTICS_ACTION.SLASH_COMMAND) {
    expect(pending[0].event.commandName).toHaveLength(64)
  }
})

/**
 * 开关打开时，storage 层的两个 dump 记录点：enqueue（明文原始 payload）与
 * drop-on-read（parseStorage 丢弃非法条目）。只读 jsonl 做黑盒断言。
 */
describe("analytics event dump (storage)", () => {
  function dumpFile(root: string): string {
    const now = new Date()
    const key = `${now.getFullYear()}-${String(now.getMonth() + 1).padStart(2, "0")}-${String(now.getDate()).padStart(2, "0")}`
    return path.join(root, "analytics", "dump", `events-${key}.jsonl`)
  }

  function isRecord(value: unknown): value is Record<string, unknown> {
    return typeof value === "object" && value !== null && !Array.isArray(value)
  }

  /** 解析一行 jsonl 为对象；不是对象直接抛（比 `JSON.parse(x) as T` 诚实）。 */
  function parseDumpLine(line: string): Record<string, unknown> {
    const parsed: unknown = JSON.parse(line)
    if (!isRecord(parsed)) throw new Error(`dump line is not an object: ${line}`)
    return parsed
  }

  /** 按下标取并做越界检查，代替 `arr[i]!`。 */
  function itemAt<T>(items: readonly T[], index: number): T {
    const item = items[index]
    if (item === undefined) throw new Error(`expected item at index ${index}, got length ${items.length}`)
    return item
  }

  async function readDumpRecords(root: string): Promise<Array<Record<string, unknown>>> {
    const lines = (await fs.readFile(dumpFile(root), "utf8")).split("\n").filter((line) => line.length > 0)
    return lines.map(parseDumpLine).filter((record) => record._meta !== true)
  }

  afterEach(() => {
    delete process.env.DEVECO_ANALYTICS_DUMP
  })

  test("开关关：enqueuePendingEvent 不写 dump", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    await enqueuePendingEvent({ action: ANALYTICS_ACTION.AI_SESSION, event: event() })
    // oxlint-disable-next-line typescript-eslint(await-thenable) -- bun 的 expect().rejects 返回 thenable，await 是正确用法
    await expect(fs.stat(path.join(tmp.path, "analytics", "dump"))).rejects.toMatchObject({ code: "ENOENT" })
  })

  test("开关开：enqueuePendingEvent 写 enqueue 行，event 与传入对象 deep-equal，queueId 与队列一致", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    process.env.DEVECO_ANALYTICS_DUMP = "1"
    const submitted = event()
    await enqueuePendingEvent({ action: ANALYTICS_ACTION.AI_SESSION, event: submitted })
    const pending = await getPendingEvents()
    expect(pending).toHaveLength(1)

    // dump 是 void 触发、不 await 的；给微任务队列一个 tick 让 appendFile 落地
    await new Promise((resolve) => setTimeout(resolve, 20))

    const records = await readDumpRecords(tmp.path)
    expect(records).toHaveLength(1)
    const record = itemAt(records, 0)
    expect(record.phase).toBe("enqueue")
    expect(record.action).toBe(ANALYTICS_ACTION.AI_SESSION)
    expect(record.queueId).toBe(itemAt(pending, 0).queueId)
    expect(record.event).toEqual(submitted)
    expect(typeof record.at).toBe("number")
  })

  test("开关开：preparePendingBatch 读到非法 pendingEvent 写 drop-on-read（能读到的 queueId/action 带上，读不到不带）", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    process.env.DEVECO_ANALYTICS_DUMP = "1"
    const valid = event()
    // 用真实合法事件 + 两条非法条目直接写盘：一条 envelope 可读（queueId/action 是字符串），
    // 一条完全不可读（缺 queueId、action 不是字符串、甚至不是对象）。
    const pendingEvents: unknown[] = [
      // 非法：缺 uid → isPendingAnalyticsEvent 拒绝，但 queueId / action 可安全读取
      { action: ANALYTICS_ACTION.AI_SESSION, event: valid, queueId: "queue-broken", sealed: false },
      // 非法：action 不是字符串
      { action: 42, event: valid, uid: "uid-2", queueId: "queue-wrong-action", sealed: false },
    ]
    // 第一条合法条目走真实入队（保证形状绝对正确），其余非法条目直接写进同一存储文件。
    await enqueuePendingEvent({ action: ANALYTICS_ACTION.AI_SESSION, event: valid })
    const validQueueId = itemAt(await getPendingEvents(), 0).queueId
    const file = path.join(tmp.path, "analytics", "analytics.json")
    const persisted: unknown = JSON.parse(await fs.readFile(file, "utf8"))
    if (!LocalCrypto.isEncryptedBlob(persisted)) throw new Error("staged analytics.json is not an encrypted blob")
    const plain: unknown = JSON.parse(LocalCrypto.decryptForLocalStorage(persisted))
    if (!isRecord(plain) || !Array.isArray(plain.pendingEvents)) throw new Error("decrypted storage has no pendingEvents[]")
    plain.pendingEvents.push(...pendingEvents, "garbage")
    await fs.writeFile(file, JSON.stringify(LocalCrypto.encryptForLocalStorage(JSON.stringify(plain))))

    // 注意：公开的 loadStorage() / getPendingEvents() 只做 isStorageShape 宽松校验、不逐条过滤；
    // 真正的丢弃点 parseStorage 只在 mutateStorage 路径（preparePendingBatch / enqueue …）触发，
    // 且过滤后的结果会随 needsSave 写回磁盘。
    const first = await preparePendingBatch(10)
    expect(first.map((item) => item.queueId)).toEqual([validQueueId])
    // 非法条目已被写回磁盘，第二次读不再出现 → drop-on-read 只记一次
    const second = await preparePendingBatch(10)
    expect(second.map((item) => item.queueId)).toEqual([validQueueId])

    await new Promise((resolve) => setTimeout(resolve, 20))
    const records = await readDumpRecords(tmp.path)
    const drops = records.filter((record) => record.phase === "drop-on-read")
    expect(drops).toHaveLength(3)
    // 三条记录是 void 并发触发、各自 appendFile，落盘顺序不保证：按 queueId 排序后断言
    // （没有 queueId 的排最后）。
    const sorted = [...drops].sort((a, b) =>
      typeof a.queueId === "string" && typeof b.queueId === "string"
        ? a.queueId.localeCompare(b.queueId)
        : typeof a.queueId === "string"
          ? -1
          : 1,
    )
    // 能读到的字段带上；读不到的字段**不出现**（而不是 undefined）
    expect(sorted[0]).toMatchObject({ phase: "drop-on-read", queueId: "queue-broken", action: ANALYTICS_ACTION.AI_SESSION })
    expect(sorted[1]).toMatchObject({ phase: "drop-on-read", queueId: "queue-wrong-action" })
    expect(sorted[1]).not.toHaveProperty("action")
    expect(sorted[2]).not.toHaveProperty("queueId")
    expect(sorted[2]).not.toHaveProperty("action")
    for (const drop of drops) expect(typeof drop.at).toBe("number")
  })

  test("开关开：合法队列读盘不产生任何 drop-on-read", async () => {
    await using tmp = await tmpdir()
    Global.Path.data = tmp.path
    process.env.DEVECO_ANALYTICS_DUMP = "1"
    await enqueuePendingEvent({ action: ANALYTICS_ACTION.AI_SESSION, event: event() })
    await preparePendingBatch(10)
    await new Promise((resolve) => setTimeout(resolve, 20))
    const records = await readDumpRecords(tmp.path)
    expect(records.filter((record) => record.phase === "drop-on-read")).toEqual([])
  })
})

test("isLoggedIn is optional on ai_session events and validated when present", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path

  // 旧版本事件没有这个键；未登录事件写的是布尔 false，两种形状都要能入队并通过载入校验。
  await enqueuePendingEvent({ action: ANALYTICS_ACTION.AI_SESSION, event: event() })
  await enqueuePendingEvent({ action: ANALYTICS_ACTION.AI_SESSION, event: { ...event(), isLoggedIn: true } })
  // 非布尔一律判非法：字符串 "true"、数字 1、null 都不能冒充布尔（null 也不许当「未知」兜底）。
  for (const isLoggedIn of ["true", 1, null]) {
    await enqueuePendingEvent({
      action: ANALYTICS_ACTION.AI_SESSION,
      event: { ...event(), isLoggedIn } as unknown as AiSessionEvent,
    })
  }
  // 再入队一条合法事件，触发写盘路径的过滤（解析 → 校验 → 回写）。
  await enqueuePendingEvent({ action: ANALYTICS_ACTION.AI_SESSION, event: { ...event(), isLoggedIn: false } })

  // 走上传器的真实读路径（逐条校验），而不是不校验的 getPendingEvents。
  const pending = await preparePendingBatch(10)
  expect(pending).toHaveLength(3)
  expect(pending[0]?.event).not.toHaveProperty("isLoggedIn")
  expect((pending[1]?.event as AiSessionEvent).isLoggedIn).toBe(true)
  expect((pending[2]?.event as AiSessionEvent).isLoggedIn).toBe(false)
})

test("isLoggedIn is optional on attribution events and validated when present", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path

  await enqueuePendingEvent({ action: ANALYTICS_ACTION.AI_CODE_ATTRIBUTION, event: attributionEvent() })
  // 非布尔取值必须被判非法，在下一次写盘时被过滤掉。
  for (const isLoggedIn of ["true", 1, null]) {
    await enqueuePendingEvent({
      action: ANALYTICS_ACTION.AI_CODE_ATTRIBUTION,
      event: { ...attributionEvent(), isLoggedIn } as unknown as DevEcoCodeAttributionEvent,
    })
  }
  await enqueuePendingEvent({
    action: ANALYTICS_ACTION.AI_CODE_ATTRIBUTION,
    event: { ...attributionEvent(), isLoggedIn: false },
  })

  // 走上传器的真实读路径（逐条校验），而不是不校验的 getPendingEvents。
  const pending = await preparePendingBatch(10)
  expect(pending).toHaveLength(2)
  expect(pending[0]?.event).not.toHaveProperty("isLoggedIn")
  expect((pending[1]?.event as DevEcoCodeAttributionEvent).isLoggedIn).toBe(false)
})

// 直接读盘，验证迁移后的形状真的落到了磁盘（而不是只在内存里改过）。
async function readPersistedEvents(root: string) {
  const persisted = JSON.parse(await fs.readFile(path.join(root, "analytics", "analytics.json"), "utf8"))
  const plain = LocalCrypto.isEncryptedBlob(persisted)
    ? JSON.parse(LocalCrypto.decryptForLocalStorage(persisted))
    : persisted
  return plain.pendingEvents as Array<{ event: Record<string, unknown> }>
}

// 直接读盘并解密，返回整个 storage（含信封与 schemaVersion）：用来断言读取路径落盘后的版本。
async function readPersistedStorage(root: string) {
  const persisted = JSON.parse(await fs.readFile(path.join(root, "analytics", "analytics.json"), "utf8"))
  return LocalCrypto.isEncryptedBlob(persisted) ? JSON.parse(LocalCrypto.decryptForLocalStorage(persisted)) : persisted
}

test("unknown legacy loginState values stay unobserved instead of becoming false", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  // 只有 "logged-in"/"logged-out" 是可等价迁移的取值。其余（"unknown"、布尔、大写）必须
  // 删掉旧键后保持缺键：伪造成 isLoggedIn:false 等于把"未观测"写成"实测未登录"。
  await stageEncryptedStorage(tmp.path, [
    { ...event(), loginState: "unknown" },
    { ...event(), loginState: true },
    { ...event(), loginState: "LOGGED-IN" },
  ])

  const pending = await preparePendingBatch(10)
  expect(pending).toHaveLength(3)
  for (const item of pending) {
    expect(item.event).not.toHaveProperty("loginState")
    expect(item.event).not.toHaveProperty("isLoggedIn")
  }
})

test("loading an old ai_session event migrates loginState to isLoggedIn", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  // 旧队列事件的形状：字符串 loginState、没有 isLoggedIn。schema version 不变，所以既不能清队列，
  // 也必须在读取时把字段迁成新口径（布尔），否则云端会收到两种格式。
  await stageEncryptedStorage(tmp.path, [{ ...event(), loginState: "logged-in" }])

  const pending = await preparePendingBatch(10)
  expect(pending.map((item) => item.queueId)).toEqual(["queue-0"])
  if (pending[0]?.action === ANALYTICS_ACTION.AI_SESSION) {
    expect(pending[0].event).toMatchObject({ isLoggedIn: true })
    expect(pending[0].event).not.toHaveProperty("loginState")
  }
  // 迁移结果要回写磁盘：再直接读文件时只剩布尔键，旧字符串键消失。
  const [persisted] = await readPersistedEvents(tmp.path)
  expect(persisted?.event.isLoggedIn).toBe(true)
  expect(persisted?.event).not.toHaveProperty("loginState")
})

test("loading an old attribution event migrates loginState to isLoggedIn", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  // getPendingEvents 走的是另一条读路径，也必须迁移：否则上传器计数/读取到的仍是旧形状。
  await stageEncryptedStorage(
    tmp.path,
    [{ ...attributionEvent(), loginState: "logged-out" }],
    ANALYTICS_ACTION.AI_CODE_ATTRIBUTION,
  )

  const pending = await getPendingEvents()
  expect(pending.map((item) => item.queueId)).toEqual(["queue-0"])
  expect((pending[0]?.event as DevEcoCodeAttributionEvent).isLoggedIn).toBe(false)
  expect(pending[0]?.event).not.toHaveProperty("loginState")

  const [persisted] = await readPersistedEvents(tmp.path)
  expect(persisted?.event.isLoggedIn).toBe(false)
  expect(persisted?.event).not.toHaveProperty("loginState")
})

test("loading an old slash event migrates loginState to isLoggedIn", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  // 斜杠事件的精确键集只放行 isLoggedIn、不放行 loginState：迁移必须发生在校验之前，
  // 否则旧事件会被判非法，整条从队列里消失。
  await stageEncryptedStorage(
    tmp.path,
    [{ ...slashCommandEvent(), loginState: "logged-out" }],
    ANALYTICS_ACTION.SLASH_COMMAND,
  )

  const pending = await preparePendingBatch(10)
  expect(pending).toHaveLength(1)
  expect(pending[0]?.event).toMatchObject({ isLoggedIn: false })
  expect(pending[0]?.event).not.toHaveProperty("loginState")
})

// 钉的是「迁移不会被并发的读-改-写覆盖」：getPendingEvents 发现旧键后若直接保存刚读到的快照，
// 就会用只含旧事件的副本覆盖 enqueuePendingEvent 同一时刻写入的新事件；它必须在锁内重新读取再迁移。
test("loginState migration is not clobbered by a concurrent enqueue", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  await stageEncryptedStorage(tmp.path, [{ ...event(), loginState: "logged-in" }])

  await Promise.all([
    getPendingEvents(),
    enqueuePendingEvent({ action: ANALYTICS_ACTION.AI_SESSION, event: { ...event(), messageId: "message-enqueued" } }),
  ])

  // 直接读盘看落盘结果：两条都在（新事件靠 messageId 认出来），旧事件那条已迁移。
  // 不能只看 preparePendingBatch 的返回值——它读取时自己也会迁移，证明不了迁移已经落盘。
  const persisted = await readPersistedEvents(tmp.path)
  expect(persisted.map((item) => item.event.messageId)).toEqual([event().messageId, "message-enqueued"])
  expect(persisted[0]?.event.isLoggedIn).toBe(true)
  expect(persisted[0]?.event).not.toHaveProperty("loginState")

  // 上传器的真实读路径读出来与磁盘一致。
  const pending = await preparePendingBatch(10)
  expect(pending).toHaveLength(2)
  expect(pending[0]?.event).toMatchObject({ messageId: event().messageId, isLoggedIn: true })
  expect(pending[0]?.event).not.toHaveProperty("loginState")
  expect(pending[1]?.event).toMatchObject({ messageId: "message-enqueued" })
  expect(pending[1]?.event).not.toHaveProperty("loginState")
})

// install id 去连字符后的规范形态：32 位小写 hex。
const DEVICE_ID = "3f2a1b4c5d6e4f708a9b0c1d2e3f4051"
const OTHER_DEVICE_ID = "0123456789abcdef0123456789abcdef"

test("deviceId is optional on ai_session events and validated when present", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path

  // 旧版本事件没有这个键；采集不到 install id 的新事件同样缺键。
  await enqueuePendingEvent({ action: ANALYTICS_ACTION.AI_SESSION, event: event() })
  await enqueuePendingEvent({ action: ANALYTICS_ACTION.AI_SESSION, event: { ...event(), deviceId: DEVICE_ID } })
  // 非规范形态一律判非法：大写 hex、长度不对、带连字符的 UUID、空串、非字符串。
  for (const deviceId of [
    DEVICE_ID.toUpperCase(),
    DEVICE_ID.slice(0, 31),
    `${DEVICE_ID}0`,
    "3f2a1b4c-5d6e-4f70-8a9b-0c1d2e3f4051",
    "",
    0,
  ]) {
    await enqueuePendingEvent({
      action: ANALYTICS_ACTION.AI_SESSION,
      event: { ...event(), deviceId } as unknown as AiSessionEvent,
    })
  }
  // 再入队一条合法事件，触发写盘路径的过滤（解析 → 校验 → 回写）。
  await enqueuePendingEvent({
    action: ANALYTICS_ACTION.AI_SESSION,
    event: { ...event(), deviceId: OTHER_DEVICE_ID },
  })

  // 走上传器的真实读路径（逐条校验），而不是不校验的 getPendingEvents。
  const pending = await preparePendingBatch(10)
  expect(pending).toHaveLength(3)
  expect(pending[0]?.event).not.toHaveProperty("deviceId")
  expect((pending[1]?.event as AiSessionEvent).deviceId).toBe(DEVICE_ID)
  // round-trip：入队 → 加密落盘 → 读出，值原样保留。
  expect((pending[2]?.event as AiSessionEvent).deviceId).toBe(OTHER_DEVICE_ID)
})

test("deviceId is optional on attribution events and validated when present", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path

  await enqueuePendingEvent({ action: ANALYTICS_ACTION.AI_CODE_ATTRIBUTION, event: attributionEvent() })
  // 非字符串与非法格式都要在下一次写盘时被过滤掉。
  await enqueuePendingEvent({
    action: ANALYTICS_ACTION.AI_CODE_ATTRIBUTION,
    event: { ...attributionEvent(), deviceId: 42 } as unknown as DevEcoCodeAttributionEvent,
  })
  await enqueuePendingEvent({
    action: ANALYTICS_ACTION.AI_CODE_ATTRIBUTION,
    event: { ...attributionEvent(), deviceId: DEVICE_ID.toUpperCase() } as unknown as DevEcoCodeAttributionEvent,
  })
  await enqueuePendingEvent({
    action: ANALYTICS_ACTION.AI_CODE_ATTRIBUTION,
    event: { ...attributionEvent(), deviceId: DEVICE_ID },
  })

  // 走上传器的真实读路径（逐条校验），而不是不校验的 getPendingEvents。
  const pending = await preparePendingBatch(10)
  expect(pending).toHaveLength(2)
  expect(pending[0]?.event).not.toHaveProperty("deviceId")
  expect((pending[1]?.event as DevEcoCodeAttributionEvent).deviceId).toBe(DEVICE_ID)
})

// 未登录也采集之后，斜杠命令也要带登录态标记，否则云端无法分段；
// 键集是精确校验，必须显式放行这两个可选键。
test("slash events carry optional login markers", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path

  await enqueuePendingEvent({
    action: ANALYTICS_ACTION.SLASH_COMMAND,
    event: { ...slashCommandEvent(), isLoggedIn: false, deviceId: DEVICE_ID },
  })
  await enqueuePendingEvent({
    action: ANALYTICS_ACTION.SLASH_COMMAND,
    event: { ...slashCommandEvent(), isLoggedIn: true },
  })
  // 旧事件没有这两个键，必须继续合法。
  await enqueuePendingEvent({ action: ANALYTICS_ACTION.SLASH_COMMAND, event: slashCommandEvent() })

  const pending = await preparePendingBatch(10)
  expect(pending).toHaveLength(3)
  expect(pending[0]?.event).toMatchObject({ isLoggedIn: false, deviceId: DEVICE_ID })
  expect(pending[1]?.event).toMatchObject({ isLoggedIn: true })
  expect(pending[1]?.event).not.toHaveProperty("deviceId")
  expect(pending[2]?.event).not.toHaveProperty("isLoggedIn")
})

test("slash events reject malformed login markers", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path

  await enqueuePendingEvent({
    action: ANALYTICS_ACTION.SLASH_COMMAND,
    event: { ...slashCommandEvent(), deviceId: DEVICE_ID.toUpperCase() } as DevEcoCodeSlashEvent,
  })
  await enqueuePendingEvent({
    action: ANALYTICS_ACTION.SLASH_COMMAND,
    event: { ...slashCommandEvent(), isLoggedIn: "false" } as unknown as DevEcoCodeSlashEvent,
  })
  // 触发一次写盘过滤。
  await enqueuePendingEvent({ action: ANALYTICS_ACTION.SLASH_COMMAND, event: slashCommandEvent() })

  const pending = await preparePendingBatch(10)
  expect(pending).toHaveLength(1)
  expect(pending[0]?.event).not.toHaveProperty("deviceId")
})

// 插件清单事件是 develop 后加的采集点，门禁放开后未登录也会上报：登录态标记必须能进队列，
// 且队列里已有的旧事件（没有这两个键）继续合法。
test("plugin inventory events carry optional login markers", async () => {
  await using tmp = await tmpdir()
  Global.Path.data = tmp.path
  const base = pluginEvent()

  await enqueuePendingEvent({ action: ANALYTICS_ACTION.DEV_ECO_CODE_PLUGIN, event: base })
  await enqueuePendingEvent({
    action: ANALYTICS_ACTION.DEV_ECO_CODE_PLUGIN,
    event: { ...base, isLoggedIn: false, deviceId: DEVICE_ID },
  })
  await enqueuePendingEvent({
    action: ANALYTICS_ACTION.DEV_ECO_CODE_PLUGIN,
    event: { ...base, isLoggedIn: "false" } as unknown as DevEcoCodePluginEvent,
  })

  const pending = await preparePendingBatch(10)
  expect(pending).toHaveLength(2)
  expect(pending[0]?.event).not.toHaveProperty("isLoggedIn")
  expect(pending[1]?.event).toMatchObject({ isLoggedIn: false, deviceId: DEVICE_ID })
})
