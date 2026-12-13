import { describe, expect, test } from "bun:test"
import { Schema } from "effect"
import { ProjectV2 } from "@opencode-ai/core/project"
import { MessageID, SessionID } from "../../src/session/schema"
import { Session } from "../../src/session/session"
import { SessionV1 } from "@opencode-ai/core/v1/session"

const info = {
  id: SessionID.descending(),
  slug: "test-session",
  projectID: ProjectV2.ID.global,
  workspaceID: undefined,
  directory: "/tmp/opencode",
  parentID: undefined,
  summary: undefined,
  cost: 0,
  tokens: { input: 0, output: 0, reasoning: 0, cache: { read: 0, write: 0 } },
  share: undefined,
  title: "Test session",
  version: "1.0.0",
  time: {
    created: 1,
    updated: 2,
    compacting: undefined,
    archived: undefined,
  },
  permission: undefined,
  revert: undefined,
} satisfies Session.Info

describe("Session schema", () => {
  test("output length errors require recovery details", () => {
    const decode = Schema.decodeUnknownSync(SessionV1.OutputLengthError.EffectSchema)
    expect(() => decode({ name: "MessageOutputLengthError", data: {} })).toThrow()
    expect(
      decode({
        name: "MessageOutputLengthError",
        data: { type: "output_length", message: "exhausted", attempts: 1, cause: "reasoning_limit" },
      }).data,
    ).toEqual({ type: "output_length", message: "exhausted", attempts: 1, cause: "reasoning_limit" })
  })
  test("session.error carries the failing agent and internal flag", () => {
    const decode = Schema.decodeUnknownSync(Session.Event.Error.data)

    expect(
      decode({
        sessionID: SessionID.descending(),
        agent: "memory",
        internal: true,
        error: { name: "UnknownError", data: { message: "boom" } },
      }),
    ).toMatchObject({ agent: "memory", internal: true })

    // Events published before the field existed must still decode: absence means
    // "user-facing turn", never "internal".
    const legacy = decode({
      sessionID: SessionID.descending(),
      error: { name: "UnknownError", data: { message: "boom" } },
    }) as Record<string, unknown>
    expect(legacy.agent).toBeUndefined()
    expect(legacy.internal).toBeUndefined()
  })

  test("errorOrigin derives internal from the agent and the turn initiator", () => {
    expect(Session.errorOrigin("memory")).toEqual({ agent: "memory", internal: true })
    expect(Session.errorOrigin("build")).toEqual({ agent: "build", internal: false })
    // No agent: the key is omitted instead of being sent as an explicit undefined.
    expect(Object.hasOwn(Session.errorOrigin(undefined), "agent")).toBe(false)
    // A compaction summary under a memory-initiated turn is still internal.
    expect(Session.errorOrigin("compaction", "memory")).toEqual({ agent: "compaction", internal: true })
    expect(Session.errorOrigin("compaction", "build")).toEqual({ agent: "compaction", internal: false })
  })

  test("encodes undefined optional session fields as omitted keys", () => {
    const encoded = Schema.encodeUnknownSync(Session.Info)(info) as Record<string, unknown>

    for (const key of ["workspaceID", "parentID", "summary", "share", "permission", "revert"]) {
      expect(Object.hasOwn(encoded, key)).toBe(false)
    }
    expect(Object.hasOwn(encoded.time as Record<string, unknown>, "compacting")).toBe(false)
    expect(Object.hasOwn(encoded.time as Record<string, unknown>, "archived")).toBe(false)
    expect(JSON.stringify(encoded)).not.toContain("parentID")
  })

  test("encodes undefined optional global session project fields as omitted keys", () => {
    const encoded = Schema.encodeUnknownSync(Session.GlobalInfo)({
      ...info,
      project: {
        id: ProjectV2.ID.global,
        name: undefined,
        worktree: "/tmp/opencode",
      },
    }) as Record<string, unknown>

    expect(Object.hasOwn(encoded, "parentID")).toBe(false)
    expect(Object.hasOwn(encoded.project as Record<string, unknown>, "name")).toBe(false)
  })

  test("encodes nested undefined optional session fields as omitted keys", () => {
    const encoded = Schema.encodeUnknownSync(Session.Info)({
      ...info,
      summary: {
        additions: 1,
        deletions: 2,
        files: 3,
        diffs: undefined,
      },
      revert: {
        messageID: MessageID.ascending(),
        partID: undefined,
        snapshot: undefined,
        diff: undefined,
      },
    }) as Record<string, unknown>

    expect(Object.hasOwn(encoded.summary as Record<string, unknown>, "diffs")).toBe(false)
    for (const key of ["partID", "snapshot", "diff"]) {
      expect(Object.hasOwn(encoded.revert as Record<string, unknown>, key)).toBe(false)
    }
  })
})
