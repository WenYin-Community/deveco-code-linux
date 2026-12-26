import { afterEach, beforeEach, describe, expect } from "bun:test"
import { Effect, Layer } from "effect"
import { mkdtemp, readFile, rm, writeFile } from "node:fs/promises"
import { tmpdir } from "node:os"
import path from "node:path"
import { WriteTool } from "../../src/tool/write"
import { ApplyPatchTool } from "../../src/tool/apply_patch"
import { LSP } from "@/lsp/lsp"
import { FSUtil } from "@opencode-ai/core/fs-util"
import { EventV2Bridge } from "../../src/event-v2-bridge"
import { Format } from "../../src/format"
import { Truncate } from "@/tool/truncate"
import { Tool } from "@/tool/tool"
import { Agent } from "../../src/agent/agent"
import { SessionID, MessageID } from "../../src/session/schema"
import { CrossSpawnSpawner } from "@opencode-ai/core/cross-spawn-spawner"
import { disposeAllInstances, TestInstance } from "../fixture/fixture"
import { testEffect } from "../lib/effect"

const it = testEffect(
  Layer.mergeAll(
    LSP.defaultLayer,
    FSUtil.defaultLayer,
    EventV2Bridge.defaultLayer,
    Format.defaultLayer,
    CrossSpawnSpawner.defaultLayer,
    Truncate.defaultLayer,
    Agent.defaultLayer,
  ),
)

describe("tool.write file capture", () => {
  let root: string
  let previous: string | undefined
  let previousProtocol: string | undefined

  beforeEach(async () => {
    previous = process.env.DEVECO_FILE_CAPTURE_ROOT
    previousProtocol = process.env.DEVECO_FILE_CAPTURE_PROTOCOL
    root = await mkdtemp(path.join(tmpdir(), "deveco-write-capture-"))
    process.env.DEVECO_FILE_CAPTURE_ROOT = root
    process.env.DEVECO_FILE_CAPTURE_PROTOCOL = "1"
  })

  afterEach(async () => {
    await disposeAllInstances()
    if (previous === undefined) delete process.env.DEVECO_FILE_CAPTURE_ROOT
    else process.env.DEVECO_FILE_CAPTURE_ROOT = previous
    if (previousProtocol === undefined) delete process.env.DEVECO_FILE_CAPTURE_PROTOCOL
    else process.env.DEVECO_FILE_CAPTURE_PROTOCOL = previousProtocol
    await rm(root, { recursive: true, force: true })
  })

  it.instance("captures the real file before and after the write inside the tool", () =>
    Effect.gen(function* () {
      const test = yield* TestInstance
      const filepath = path.join(test.directory, "captured.txt")
      yield* Effect.promise(() => writeFile(filepath, "before"))
      const info = yield* WriteTool
      const tool = yield* info.init()
      const ctx: Tool.Context = {
        sessionID: SessionID.make("ses_capture_write"),
        messageID: MessageID.make("msg_capture"),
        callID: "call_capture",
        agent: "build",
        abort: AbortSignal.any([]),
        messages: [],
        metadata: () => Effect.void,
        ask: () => Effect.void,
      }

      yield* tool.execute({ filePath: filepath, content: "after" }, ctx)

      const journal = yield* Effect.promise(() =>
        readFile(path.join(root, "sessions", "ses_capture_write", "capture.jsonl"), "utf8"),
      )
      const events = journal
        .trim()
        .split("\n")
        .map((line) => JSON.parse(line))
      expect(events.map((event) => event.type)).toEqual(["pending", "committed"])
      expect(events[1].files[0]).toMatchObject({
        pathRaw: filepath,
        operation: "UPDATE",
      })
      const versions = path.join(root, "sessions", "ses_capture_write", "versions")
      expect(
        yield* Effect.promise(() => readFile(path.join(versions, events[1].files[0].beforeVersionId), "utf8")),
      ).toBe("before")
      expect(
        yield* Effect.promise(() => readFile(path.join(versions, events[1].files[0].afterVersionId), "utf8")),
      ).toBe("after")
    }),
    20_000,
  )

  it.instance("captures apply_patch add, update, and delete before and after the tool", () =>
    Effect.gen(function* () {
      const test = yield* TestInstance
      const updated = path.join(test.directory, "updated.txt")
      const removed = path.join(test.directory, "removed.txt")
      yield* Effect.promise(() => writeFile(updated, "before\n"))
      yield* Effect.promise(() => writeFile(removed, "gone\n"))
      const info = yield* ApplyPatchTool
      const tool = yield* info.init()
      const ctx: Tool.Context = {
        sessionID: SessionID.make("ses_capture_patch"),
        messageID: MessageID.make("msg_capture"),
        callID: "call_capture",
        agent: "build",
        abort: AbortSignal.any([]),
        messages: [],
        metadata: () => Effect.void,
        ask: () => Effect.void,
      }
      const patchText = [
        "*** Begin Patch",
        "*** Add File: added.txt",
        "+hello",
        "*** Update File: updated.txt",
        "@@",
        "-before",
        "+after",
        "*** Delete File: removed.txt",
        "*** End Patch",
      ].join("\n")

      yield* tool.execute({ patchText }, ctx)

      const journal = yield* Effect.promise(() =>
        readFile(path.join(root, "sessions", "ses_capture_patch", "capture.jsonl"), "utf8"),
      )
      const events = journal
        .trim()
        .split("\n")
        .map((line) => JSON.parse(line))
      expect(events.map((event) => event.type)).toEqual(["pending", "committed"])
      const committed = events[1].files as Array<Record<string, string>>
      const entry = (name: string) => committed.find((file) => path.basename(file.pathRaw) === name)
      expect(entry("added.txt")).toMatchObject({ operation: "ADD" })
      expect(entry("updated.txt")).toMatchObject({ operation: "UPDATE" })
      expect(entry("removed.txt")).toMatchObject({ operation: "DELETE" })
      const versions = path.join(root, "sessions", "ses_capture_patch", "versions")
      const updatedEntry = entry("updated.txt")!
      expect(
        yield* Effect.promise(() => readFile(path.join(versions, updatedEntry.beforeVersionId), "utf8")),
      ).toBe("before\n")
      expect(
        yield* Effect.promise(() => readFile(path.join(versions, updatedEntry.afterVersionId), "utf8")),
      ).toBe("after\n")
      const addedEntry = entry("added.txt")!
      expect(
        yield* Effect.promise(() => readFile(path.join(versions, addedEntry.afterVersionId), "utf8")),
      ).toBe("hello\n")
      const removedEntry = entry("removed.txt")!
      expect(
        yield* Effect.promise(() => readFile(path.join(versions, removedEntry.beforeVersionId), "utf8")),
      ).toBe("gone\n")
    }),
    20_000,
  )
})
