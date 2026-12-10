import { describe, expect, test } from "bun:test"
import path from "node:path"
import type { OpencodeClient } from "@opencode-ai/sdk"
import { tmpdir } from "../../fixture/fixture"
import { executeAutoDream, initAutoDream, markDreamDone } from "../../../src/plugin/memory/autoDream/autoDream"
import { EnhancedMemoryRetrieval } from "../../../src/plugin/memory/memory/enhanced-retrieval"
import { runExtractionAgent } from "../../../src/plugin/memory/memory/extractionAgent"
import { MemoryStorage } from "../../../src/plugin/memory/memory/storage"
import {
  DEFAULT_AUTO_DREAM_CONFIG,
  DEFAULT_EXTRACTION_CONFIG,
  DEFAULT_MEMORY_CONFIG,
  DEFAULT_SKILL_CONFIG,
} from "../../../src/plugin/memory/memory/types"
import { releaseSkillReviewLock, spawnSkillReviewAgent } from "../../../src/plugin/memory/skills/reviewAgent"
import { unregisterForkSession } from "../../../src/plugin/memory/util/forkManager"

type AsyncPromptInput = Parameters<OpencodeClient["session"]["promptAsync"]>[0]
type SyncPromptInput = Parameters<OpencodeClient["session"]["prompt"]>[0]
type CreateInput = Parameters<OpencodeClient["session"]["create"]>[0]

function captureClient() {
  const asyncPrompts: AsyncPromptInput[] = []
  const syncPrompts: SyncPromptInput[] = []
  const creates: CreateInput[] = []
  const forkIDs: string[] = []
  const createIDs: string[] = []
  let sequence = 0
  const client = {
    session: {
      get: async (input: { path: { id: string } }) => ({
        data: {
          id: input.path.id,
          title: "Parent session",
          // Only the parent carries a model, so a lookup against the child session
          // cannot silently satisfy the model pin.
          ...(input.path.id === "ses_parent" ? { model: { providerID: "test", id: "test-model" } } : {}),
        },
      }),
      fork: async () => {
        const id = `ses_memory_fork_${++sequence}`
        forkIDs.push(id)
        return { data: { id } }
      },
      create: async (input: CreateInput) => {
        creates.push(input)
        const id = `ses_memory_create_${++sequence}`
        createIDs.push(id)
        return { data: { id } }
      },
      update: async () => ({ data: {} }),
      delete: async () => ({ data: {} }),
      promptAsync: async (input: AsyncPromptInput) => {
        asyncPrompts.push(input)
        return { data: {} }
      },
      prompt: async (input: SyncPromptInput) => {
        syncPrompts.push(input)
        return {
          data: {
            parts: [{ type: "text", text: '[{"name":"deploy runbook","relevance":0.9}]' }],
          },
        }
      },
    },
  } as unknown as OpencodeClient
  return { client, asyncPrompts, syncPrompts, creates, forkIDs, createIDs }
}

function expectMemoryAgent(input: AsyncPromptInput | SyncPromptInput | undefined) {
  expect(input?.body?.agent).toBe("memory")
}

function expectMemoryChildPrompt(input: AsyncPromptInput | SyncPromptInput | undefined, childID: string | undefined) {
  expectMemoryAgent(input)
  expect(childID).toBeDefined()
  expect(input?.path.id).toBe(childID)
  expect(input?.path.id).not.toBe("ses_parent")
}

async function storageWithMemory(directory: string) {
  const storage = new MemoryStorage("prj_memory", directory, {
    customMemoryDir: path.join(directory, "memory"),
  })
  await storage.init()
  await storage.write({
    name: "deploy runbook",
    description: "Deployment verification steps",
    type: "project",
    content: "Run the deployment checks before release.",
  })
  return storage
}

describe("memory child session prompt bodies", () => {
  test("extraction uses memory even when extractionAgent names another executor", async () => {
    await using tmp = await tmpdir()
    const capture = captureClient()
    try {
      const result = await runExtractionAgent({
        client: capture.client,
        sessionID: "ses_parent",
        directory: tmp.path,
        pendingContext: {
          messages: [],
          sessionID: "ses_parent",
          capturedAt: Date.now(),
          projectID: "prj_memory",
        },
        config: { ...DEFAULT_EXTRACTION_CONFIG, extractionAgent: "custom-extractor" },
        memoryRoot: tmp.path,
        prompt: "Extract durable memories",
      })

      expect(result.success).toBe(true)
      expect(capture.asyncPrompts).toHaveLength(1)
      expect(capture.forkIDs).toHaveLength(1)
      expectMemoryChildPrompt(capture.asyncPrompts[0], capture.forkIDs[0])
    } finally {
      // Always drop the registered fork sessions so a failed assertion cannot
      // leak Memory identity into the tests that run after this one.
      for (const id of capture.forkIDs) unregisterForkSession(id)
    }
  }, 15_000)

  test("auto dream sends its first prompt as memory", async () => {
    await using tmp = await tmpdir()
    const storage = await storageWithMemory(tmp.path)
    const capture = captureClient()
    initAutoDream(capture.client, storage, { ...DEFAULT_AUTO_DREAM_CONFIG, enabled: true })
    const memoryRoot = storage.getMemoryPath()
    try {
      const result = await executeAutoDream({
        sessionID: "ses_parent",
        projectID: "prj_memory",
        memoryRoot,
        directory: tmp.path,
        storage,
        skipGateCheck: true,
      })

      expect(result.success).toBe(true)
      expect(capture.asyncPrompts).toHaveLength(1)
      expect(capture.forkIDs).toHaveLength(1)
      expectMemoryChildPrompt(capture.asyncPrompts[0], capture.forkIDs[0])
    } finally {
      for (const id of capture.forkIDs) unregisterForkSession(id)
      await markDreamDone(memoryRoot)
    }
  }, 15_000)

  test("skill review sends its first prompt as memory", async () => {
    await using tmp = await tmpdir()
    const capture = captureClient()
    try {
      const result = await spawnSkillReviewAgent({
        client: capture.client,
        sessionID: "ses_parent",
        projectID: "prj_memory",
        directory: tmp.path,
        skillsRoot: path.join(tmp.path, "skills"),
        memoryRoot: tmp.path,
        messages: [],
        skillConfig: { ...DEFAULT_SKILL_CONFIG, enabled: true },
        reviewMode: "skill-only",
      })

      expect(result.success).toBe(true)
      expect(capture.asyncPrompts).toHaveLength(1)
      expect(capture.forkIDs).toHaveLength(1)
      expectMemoryChildPrompt(capture.asyncPrompts[0], capture.forkIDs[0])
    } finally {
      for (const id of capture.forkIDs) unregisterForkSession(id)
      await releaseSkillReviewLock(path.join(tmp.path, ".skill-review-lock"))
    }
  }, 15_000)

  for (const recallStrategy of ["semantic", "hybrid"] as const) {
    test(`${recallStrategy} retrieval uses the shared memory selection executor`, async () => {
      await using tmp = await tmpdir()
      const storage = await storageWithMemory(tmp.path)
      const capture = captureClient()
      const retrieval = new EnhancedMemoryRetrieval(
        storage,
        DEFAULT_MEMORY_CONFIG,
        { recallStrategy },
        { enabled: true, timeoutMs: 2_000, fallbackToKeyword: false },
        capture.client,
      )

      const selected = await retrieval.findRelevant("deployment", { sessionID: "ses_parent" })

      expect(selected.map((memory) => memory.name)).toEqual(["deploy runbook"])
      expect(capture.syncPrompts).toHaveLength(1)
      expect(capture.asyncPrompts).toHaveLength(0)
      expect(capture.creates).toHaveLength(1)
      expect(capture.createIDs).toHaveLength(1)
      expectMemoryChildPrompt(capture.syncPrompts[0], capture.createIDs[0])
      // The memory agent declares no model, so the selection must pin the parent
      // session model instead of drifting to the provider default.
      expect(capture.syncPrompts[0]?.body?.model).toEqual({ providerID: "test", modelID: "test-model" })
    })
  }

  test("keyword retrieval does not create a session or send an LLM prompt", async () => {
    await using tmp = await tmpdir()
    const storage = await storageWithMemory(tmp.path)
    const capture = captureClient()
    const retrieval = new EnhancedMemoryRetrieval(
      storage,
      DEFAULT_MEMORY_CONFIG,
      { recallStrategy: "keyword" },
      { enabled: true },
      capture.client,
    )

    const selected = await retrieval.findRelevant("deployment", { sessionID: "ses_parent" })

    expect(selected.map((memory) => memory.name)).toEqual(["deploy runbook"])
    expect(capture.creates).toHaveLength(0)
    expect(capture.syncPrompts).toHaveLength(0)
    expect(capture.asyncPrompts).toHaveLength(0)
  })
})
