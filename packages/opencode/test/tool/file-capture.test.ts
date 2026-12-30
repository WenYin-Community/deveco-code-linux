import { afterEach, beforeEach, describe, expect, test } from "bun:test"
import { createHash } from "node:crypto"
import { mkdir, mkdtemp, readdir, readFile, rename, rm, symlink, utimes, writeFile } from "node:fs/promises"
import { tmpdir } from "node:os"
import path from "node:path"
import {
  cleanupFileCaptures,
  deleteFileCaptureSession,
  fileCaptureCapabilities,
  fileCaptureTargetsForMcpTool,
  isFileCaptureEnabled,
  isShellFileCaptureEnabled,
  listFileCaptures,
  prepareFileCapture,
  readFileCaptureVersion,
} from "../../src/tool/file-capture"

describe("file-capture", () => {
  let root: string
  let previous: string | undefined
  let previousProtocol: string | undefined

  beforeEach(async () => {
    previous = process.env.DEVECO_FILE_CAPTURE_ROOT
    previousProtocol = process.env.DEVECO_FILE_CAPTURE_PROTOCOL
    root = await mkdtemp(path.join(tmpdir(), "deveco-capture-"))
    process.env.DEVECO_FILE_CAPTURE_ROOT = root
    process.env.DEVECO_FILE_CAPTURE_PROTOCOL = "1"
  })

  afterEach(async () => {
    if (previous === undefined) delete process.env.DEVECO_FILE_CAPTURE_ROOT
    else process.env.DEVECO_FILE_CAPTURE_ROOT = previous
    if (previousProtocol === undefined) delete process.env.DEVECO_FILE_CAPTURE_PROTOCOL
    else process.env.DEVECO_FILE_CAPTURE_PROTOCOL = previousProtocol
    await rm(root, { recursive: true, force: true })
  })

  test("persists the real before and after bytes before reporting completion", async () => {
    const file = path.join(root, "note.txt")
    await writeFile(file, "before")
    const capture = await prepareFileCapture({
      sessionID: "session",
      messageID: "message",
      callID: "call",
      adapter: "write",
      targets: [{ pathRaw: "note.txt", path: file, kind: "update" }],
    })
    await writeFile(file, "after")
    await capture.complete()

    const journal = await readFile(path.join(root, "sessions", "session", "capture.jsonl"), "utf8")
    const events = journal
      .trim()
      .split("\n")
      .map((line) => JSON.parse(line))
    expect(events.map((event) => event.type)).toEqual(["pending", "committed"])
    expect(events[1].files[0]).toMatchObject({
      pathRaw: "note.txt",
      operation: "UPDATE",
    })
    const versions = path.join(root, "sessions", "session", "versions")
    expect(await readFile(path.join(versions, events[1].files[0].beforeVersionId), "utf8")).toBe("before")
    expect(await readFile(path.join(versions, events[1].files[0].afterVersionId), "utf8")).toBe("after")
  })

  test("serializes identical content versions written by concurrent captures", async () => {
    const first = path.join(root, "first.txt")
    const second = path.join(root, "second.txt")
    await writeFile(first, "same-before")
    await writeFile(second, "same-before")
    const firstCapture = await prepareFileCapture({
      sessionID: "same-content",
      messageID: "message",
      callID: "first",
      adapter: "write",
      targets: [{ pathRaw: "first.txt", path: first, kind: "update" }],
    })
    const secondCapture = await prepareFileCapture({
      sessionID: "same-content",
      messageID: "message",
      callID: "second",
      adapter: "write",
      targets: [{ pathRaw: "second.txt", path: second, kind: "update" }],
    })
    await writeFile(first, "same-after")
    await writeFile(second, "same-after")

    await Promise.all([firstCapture.complete(), secondCapture.complete()])

    expect(await listFileCaptures("same-content")).toHaveLength(2)
    const versions = await readdir(path.join(root, "sessions", "same-content", "versions"))
    expect(versions.filter((entry) => !entry.startsWith("."))).toHaveLength(2)
  })

  test("recomputes quota after the versions directory is replaced", async () => {
    const file = path.join(root, "quota.txt")
    await writeFile(file, "1234567890")
    const capture = await prepareFileCapture({
      sessionID: "quota-replacement",
      messageID: "message",
      callID: "call",
      adapter: "write",
      targets: [{ pathRaw: "quota.txt", path: file, kind: "update" }],
    })
    await writeFile(file, "12345678901")
    await capture.complete()
    const versions = path.join(root, "sessions", "quota-replacement", "versions")
    const replacement = path.join(root, "replacement-versions")
    await mkdir(replacement)
    const original = path.join(root, "original-versions")
    await rename(versions, original)
    await rename(replacement, versions)

    await writeFile(file, "small")
    const next = await prepareFileCapture({
      sessionID: "quota-replacement",
      messageID: "message",
      callID: "next-call",
      adapter: "write",
      targets: [{ pathRaw: "quota.txt", path: file, kind: "update" }],
    })
    await next.complete()

    const committed = (await listFileCaptures("quota-replacement")).find(
      (receipt) => receipt.callId === "next-call" && receipt.committed,
    )
    expect(committed).toBeDefined()
    expect(committed?.notices.some((notice) => notice.reason === "SESSION_QUOTA")).toBe(false)
  })

  test("delete resets tracked quota and leaves the session removable", async () => {
    const file = path.join(root, "delete.txt")
    await writeFile(file, "before")
    const capture = await prepareFileCapture({
      sessionID: "delete-session",
      messageID: "message",
      callID: "call",
      adapter: "write",
      targets: [{ pathRaw: "delete.txt", path: file, kind: "update" }],
    })
    await capture.complete()

    await deleteFileCaptureSession("delete-session")
    await deleteFileCaptureSession("delete-session")

    expect(await listFileCaptures("delete-session")).toEqual([])
  })

  test("reports a completed move with source and target versions", async () => {
    const source = path.join(root, "old.txt")
    const target = path.join(root, "new.txt")
    await writeFile(source, "payload")
    const capture = await prepareFileCapture({
      sessionID: "session",
      messageID: "message",
      callID: "move",
      adapter: "apply_patch",
      targets: [
        {
          pathRaw: "new.txt",
          path: target,
          previousPathRaw: "old.txt",
          previousPath: source,
          kind: "move",
        },
      ],
    })
    await rename(source, target)
    await capture.complete()

    const journal = await readFile(path.join(root, "sessions", "session", "capture.jsonl"), "utf8")
    const committed = JSON.parse(journal.trim().split("\n")[1])
    expect(committed.files[0]).toMatchObject({
      operation: "MOVE",
      previousPathRaw: "old.txt",
      targetBeforeVersionId: "missing",
    })
  })

  test("reports protocol version and enabled state", () => {
    expect(fileCaptureCapabilities()).toEqual({ version: 1, enabled: true })
    delete process.env.DEVECO_FILE_CAPTURE_PROTOCOL
    expect(fileCaptureCapabilities()).toEqual({ version: 1, enabled: false })
  })

  test("requires the independent Shell capture switch", () => {
    const previousShell = process.env.DEVECO_FILE_CAPTURE_SHELL
    try {
      delete process.env.DEVECO_FILE_CAPTURE_SHELL
      expect(isFileCaptureEnabled()).toBe(true)
      expect(isShellFileCaptureEnabled()).toBe(false)

      process.env.DEVECO_FILE_CAPTURE_SHELL = "1"
      expect(isShellFileCaptureEnabled()).toBe(true)

      delete process.env.DEVECO_FILE_CAPTURE_PROTOCOL
      expect(isFileCaptureEnabled()).toBe(false)
      expect(isShellFileCaptureEnabled()).toBe(false)
    } finally {
      if (previousShell === undefined) delete process.env.DEVECO_FILE_CAPTURE_SHELL
      else process.env.DEVECO_FILE_CAPTURE_SHELL = previousShell
    }
  })

  test("captures an IDE MCP file creation with its real before and after bytes", async () => {
    const projectPath = path.join(root, "project")
    await mkdir(projectPath)
    const target = fileCaptureTargetsForMcpTool(
      "ide",
      "ide_create_new_file",
      { pathInProject: "zym.md", projectPath, text: "111" },
      root,
    )
    const capture = await prepareFileCapture({
      sessionID: "ide-create",
      messageID: "message",
      callID: "ide-call",
      adapter: "ide_create_new_file",
      targets: target,
    })
    await writeFile(path.join(projectPath, "zym.md"), "111")
    await capture.complete()

    const committed = (await listFileCaptures("ide-create"))[0]
    expect(committed.files[0]).toMatchObject({
      pathRaw: "zym.md",
      operation: "ADD",
      beforeVersionId: "missing",
    })
    if (!("afterVersionId" in committed.files[0])) throw new Error("capture did not commit")
    expect(await readFileCaptureVersion("ide-create", committed.files[0].afterVersionId)).toEqual(Buffer.from("111"))
  })

  test("captures an IDE MCP replacement from the project-relative target", async () => {
    const projectPath = path.join(root, "replace-project")
    await mkdir(projectPath)
    const file = path.join(projectPath, "nested", "note.txt")
    await mkdir(path.dirname(file), { recursive: true })
    await writeFile(file, "before")
    const target = fileCaptureTargetsForMcpTool(
      "ide",
      "ide_replace_text_in_file",
      { pathInProject: "nested/note.txt", projectPath, text: "after" },
      root,
    )
    const capture = await prepareFileCapture({
      sessionID: "ide-replace",
      messageID: "message",
      callID: "ide-replace-call",
      adapter: "ide_replace_text_in_file",
      targets: target,
    })
    await writeFile(file, "after")
    await capture.complete()

    const committed = (await listFileCaptures("ide-replace"))[0]
    expect(committed.files[0]).toMatchObject({
      pathRaw: "nested/note.txt",
      operation: "UPDATE",
    })
    expect(await readFileCaptureVersion("ide-replace", committed.files[0].beforeVersionId)).toEqual(
      Buffer.from("before"),
    )
    if (!("afterVersionId" in committed.files[0])) throw new Error("capture did not commit")
    expect(await readFileCaptureVersion("ide-replace", committed.files[0].afterVersionId)).toEqual(Buffer.from("after"))
  })

  test("does not capture same-named tools from another MCP server", () => {
    const projectPath = path.join(root, "project")
    expect(
      fileCaptureTargetsForMcpTool(
        "github",
        "github_create_new_file",
        { path: "src/index.ts", text: "content" },
        projectPath,
      ),
    ).toEqual([])
    expect(
      fileCaptureTargetsForMcpTool(
        "IDE",
        "IDE_create_new_file",
        { path: "src/index.ts", text: "content" },
        projectPath,
      ),
    ).toEqual([])
  })

  test("rejects IDE MCP targets outside the project boundary", () => {
    const projectPath = path.join(root, "bounded-project")
    expect(
      fileCaptureTargetsForMcpTool(
        "ide",
        "ide_create_new_file",
        { pathInProject: "../outside.txt", projectPath },
        root,
      ),
    ).toEqual([])
    expect(
      fileCaptureTargetsForMcpTool(
        "ide",
        "ide_replace_text_in_file",
        { path: path.join(root, "other.txt"), projectPath },
        root,
      ),
    ).toEqual([])
  })

  test("merges multiple non-move targets for the same file", async () => {
    const file = path.join(root, "same-target.txt")
    const capture = await prepareFileCapture({
      sessionID: "same-target",
      messageID: "message",
      callID: "same-target-call",
      adapter: "apply_patch",
      targets: [
        { pathRaw: "same-target.txt", path: file, kind: "add" },
        { pathRaw: "./same-target.txt", path: file, kind: "update" },
      ],
    })
    await writeFile(file, "created")
    await capture.complete()

    const committed = (await listFileCaptures("same-target"))[0]!
    expect(committed.files).toHaveLength(1)
    expect(committed.files[0]).toMatchObject({ pathRaw: "./same-target.txt", operation: "ADD" })
  })

  test("keeps reading committed versions when new capture is disabled", async () => {
    const file = path.join(root, "keep.txt")
    await writeFile(file, "before")
    const capture = await prepareFileCapture({
      sessionID: "session",
      messageID: "message",
      callID: "keep",
      adapter: "write",
      targets: [{ pathRaw: "keep.txt", path: file, kind: "update" }],
    })
    await writeFile(file, "after")
    await capture.complete()
    const events = (await readFile(path.join(root, "sessions", "session", "capture.jsonl"), "utf8"))
      .trim()
      .split("\n")
      .map((line) => JSON.parse(line))
    const beforeId = events[1].files[0].beforeVersionId

    delete process.env.DEVECO_FILE_CAPTURE_PROTOCOL
    expect(fileCaptureCapabilities()).toEqual({ version: 1, enabled: false })
    expect(await readFileCaptureVersion("session", beforeId)).toEqual(Buffer.from("before"))
    expect(await listFileCaptures("session")).toHaveLength(1)

    const disabled = await prepareFileCapture({
      sessionID: "session",
      messageID: "message",
      callID: "disabled",
      adapter: "write",
      targets: [{ pathRaw: "keep.txt", path: file, kind: "update" }],
    })
    await writeFile(file, "ignored")
    await disabled.complete()
    expect(await listFileCaptures("session")).toHaveLength(1)
  })

  test("treats capture preparation failure as a no-op", async () => {
    const unavailableRoot = path.join(root, "not-a-directory")
    await writeFile(unavailableRoot, "occupied")
    process.env.DEVECO_FILE_CAPTURE_ROOT = unavailableRoot

    const capture = await prepareFileCapture({
      sessionID: "session",
      messageID: "message",
      callID: "prepare-failure",
      adapter: "write",
      targets: [{ pathRaw: "note.txt", path: path.join(root, "note.txt"), kind: "update" }],
    })

    await expect(capture.complete()).resolves.toBeUndefined()
  })

  test("does not propagate completion failure or retain its path locks", async () => {
    const file = path.join(root, "note.txt")
    await writeFile(file, "before")
    const capture = await prepareFileCapture({
      sessionID: "session",
      messageID: "message",
      callID: "complete-failure",
      adapter: "write",
      targets: [{ pathRaw: "note.txt", path: file, kind: "update" }],
    })
    await writeFile(file, "after")
    const journal = path.join(root, "sessions", "session", "capture.jsonl")
    await rm(journal)
    await mkdir(journal)

    await expect(capture.complete()).resolves.toBeUndefined()
    expect(await readdir(path.join(root, "locks"))).toEqual([])
  })

  test("does not steal a fresh lock whose owner file is still empty", async () => {
    const file = path.join(root, "empty-owner.txt")
    await writeFile(file, "before")
    const targets = [{ pathRaw: "empty-owner.txt", path: file, kind: "update" as const }]
    const first = await prepareFileCapture({
      sessionID: "empty-owner",
      messageID: "message",
      callID: "first",
      adapter: "write",
      targets,
    })
    const lockDirectories = await readdir(path.join(root, "locks"))
    expect(lockDirectories).toHaveLength(1)
    await writeFile(path.join(root, "locks", lockDirectories[0], "owner"), "")

    let secondResolved = false
    const secondPromise = prepareFileCapture({
      sessionID: "empty-owner",
      messageID: "message",
      callID: "second",
      adapter: "write",
      targets,
    }).then((capture) => {
      secondResolved = true
      return capture
    })
    await new Promise((resolve) => setTimeout(resolve, 120))
    expect(secondResolved).toBe(false)

    await writeFile(file, "after")
    await first.complete()
    const second = await secondPromise
    expect(secondResolved).toBe(true)
    await writeFile(file, "after-second")
    await second.complete()
  })

  test("concurrent callers reclaim one stale lock without breaking the winner", async () => {
    const file = path.join(root, "stale.txt")
    await writeFile(file, "before")
    const normalized = path.resolve(file).replaceAll("\\", "/").replace(/\/+$/, "")
    const key = createHash("sha256")
      .update(process.platform === "win32" ? normalized.toLowerCase() : normalized)
      .digest("hex")
    const lockDirectory = path.join(root, "locks", key)
    await mkdir(lockDirectory, { recursive: true })
    await writeFile(path.join(lockDirectory, "owner"), `2147483647:${Date.now()}`)

    const contenders = Array.from({ length: 4 }, (_, index) => {
      const entry: {
        resolved: boolean
        released: boolean
        capture?: Awaited<ReturnType<typeof prepareFileCapture>>
      } = { resolved: false, released: false }
      const promise = prepareFileCapture({
        sessionID: "stale",
        messageID: "message",
        callID: `contender-${index}`,
        adapter: "write",
        targets: [{ pathRaw: "stale.txt", path: file, kind: "update" }],
      }).then((capture) => {
        entry.resolved = true
        entry.capture = capture
        return entry
      })
      return { entry, promise }
    })

    const waitFor = async (predicate: () => boolean) => {
      const deadline = Date.now() + 8000
      while (!predicate()) {
        if (Date.now() > deadline) throw new Error("timed out waiting for lock contenders")
        await new Promise((resolve) => setTimeout(resolve, 10))
      }
    }

    for (let round = 0; round < contenders.length; round++) {
      await waitFor(() => contenders.some(({ entry }) => entry.resolved && !entry.released))
      const active = () => contenders.filter(({ entry }) => entry.resolved && !entry.released)
      expect(active()).toHaveLength(1)
      await new Promise((resolve) => setTimeout(resolve, 80))
      expect(active()).toHaveLength(1)
      const winner = active()[0].entry
      const held = await readdir(path.join(root, "locks"))
      expect(held).toHaveLength(1)
      expect(await readFile(path.join(root, "locks", held[0], "owner"), "utf8")).toMatch(/^\d+:\d+$/)
      await winner.capture!.complete()
      winner.released = true
    }

    await Promise.all(contenders.map(({ promise }) => promise))
    expect(await readdir(path.join(root, "locks"))).toEqual([])
    const journal = await readFile(path.join(root, "sessions", "stale", "capture.jsonl"), "utf8")
    const types = journal
      .trim()
      .split("\n")
      .map((line) => JSON.parse(line).type)
    expect(types.filter((type) => type === "pending")).toHaveLength(4)
    expect(types.filter((type) => type === "committed")).toHaveLength(4)
  })

  test("deduplicates Windows path locks that differ only by case", async () => {
    if (process.platform !== "win32") return
    const file = path.join(root, "CaseLock.txt")
    await writeFile(file, "before")
    const capture = await prepareFileCapture({
      sessionID: "case-lock",
      messageID: "message",
      callID: "case-call",
      adapter: "write",
      targets: [
        { pathRaw: "CaseLock.txt", path: file, kind: "update" },
        { pathRaw: "caselock.txt", path: file.toLowerCase(), kind: "update" },
      ],
    })
    await writeFile(file, "after")
    await capture.complete()

    const journal = await readFile(path.join(root, "sessions", "case-lock", "capture.jsonl"), "utf8")
    const committed = journal
      .trim()
      .split("\n")
      .map((line) => JSON.parse(line))
      .find((event) => event.type === "committed")
    expect(committed?.files.length).toBeGreaterThan(0)
  })

  test("rejects symbolic link targets as unsafe", async () => {
    const target = path.join(root, "real.txt")
    const link = path.join(root, "link.txt")
    await writeFile(target, "secret")
    try {
      await symlink(target, link)
    } catch {
      return
    }
    const capture = await prepareFileCapture({
      sessionID: "symlink-session",
      messageID: "message",
      callID: "symlink-call",
      adapter: "write",
      targets: [{ pathRaw: "link.txt", path: link, kind: "update" }],
    })
    await capture.complete()

    const journal = await readFile(path.join(root, "sessions", "symlink-session", "capture.jsonl"), "utf8")
    const events = journal
      .trim()
      .split("\n")
      .map((line) => JSON.parse(line))
    expect(events.flatMap((event) => event.notices ?? []).some((notice) => notice.reason === "UNSAFE_PATH")).toBe(true)
    const versions = await readdir(path.join(root, "sessions", "symlink-session", "versions")).catch(() => [])
    expect(versions).toEqual([])
  })

  test("cleans expired inactive sessions even when a capture never committed", async () => {
    const session = path.join(root, "sessions", "orphan")
    await mkdir(session, { recursive: true })
    const journal = path.join(session, "capture.jsonl")
    await writeFile(
      journal,
      `${JSON.stringify({
        version: 1,
        type: "pending",
        captureId: "crashed",
        sessionId: "orphan",
        callId: "call",
        files: [],
        notices: [],
      })}\n`,
    )
    const old = new Date(1_000)
    await utimes(journal, old, old)

    await cleanupFileCaptures([], 1_000)

    expect(await readdir(session).catch(() => [])).toEqual([])
  })

  test("rejects negative and non-finite retention values", async () => {
    const session = path.join(root, "sessions", "invalid-retention")
    await mkdir(session, { recursive: true })
    await writeFile(path.join(session, "capture.jsonl"), "")
    const old = new Date(1_000)
    await utimes(path.join(session, "capture.jsonl"), old, old)

    await cleanupFileCaptures([], -1)
    await cleanupFileCaptures([], Number.NaN)

    expect(await readdir(session)).toContain("capture.jsonl")
  })

  test("does not clean a session with an unexpired pending capture", async () => {
    const file = path.join(root, "pending.txt")
    await writeFile(file, "before")
    const capture = await prepareFileCapture({
      sessionID: "pending-session",
      messageID: "message",
      callID: "pending-call",
      adapter: "write",
      targets: [{ pathRaw: "pending.txt", path: file, kind: "update" }],
    })
    const session = path.join(root, "sessions", "pending-session")
    const journal = path.join(session, "capture.jsonl")
    const old = new Date(1_000)
    await utimes(journal, old, old)
    try {
      await cleanupFileCaptures([], 1_000)
      expect(await readdir(session)).toContain("capture.jsonl")
    } finally {
      await capture.complete()
    }
  })

  test("does not clean a recent pending capture when retention is zero", async () => {
    const file = path.join(root, "zero-retention.txt")
    await writeFile(file, "before")
    const capture = await prepareFileCapture({
      sessionID: "zero-retention-session",
      messageID: "message",
      callID: "zero-retention-call",
      adapter: "write",
      targets: [{ pathRaw: "zero-retention.txt", path: file, kind: "update" }],
    })
    const session = path.join(root, "sessions", "zero-retention-session")
    const journal = path.join(session, "capture.jsonl")
    const old = new Date(1_000)
    await utimes(journal, old, old)
    try {
      await cleanupFileCaptures([], 0)
      expect(await readdir(session)).toContain("capture.jsonl")
    } finally {
      await capture.complete()
    }
  })
})
