import { expect, describe, it, beforeEach, afterEach } from "bun:test"
import fs from "fs/promises"
import path from "path"
import os from "os"
import { MemoryStorage } from "../../../src/plugin/memory/memory/storage"

describe("memory storage utilities", () => {
  let tmpDir: string

  beforeEach(async () => {
    tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), "memory-storage-test-"))
  })

  afterEach(async () => {
    await fs.rm(tmpDir, { recursive: true, force: true })
  })

  it("readFrontmatter handles malformed files gracefully", async () => {
    const { readFrontmatter } = await import("../../../src/plugin/memory/util/path")

    // Create a file with invalid frontmatter
    const badFile = path.join(tmpDir, "bad.md")
    await fs.writeFile(badFile, "No frontmatter here\nJust content")
    const result = await readFrontmatter(badFile)
    expect(result).toBeNull()
  })

  it("readFrontmatter parses valid frontmatter", async () => {
    const { readFrontmatter } = await import("../../../src/plugin/memory/util/path")

    const goodFile = path.join(tmpDir, "good.md")
    await fs.writeFile(goodFile, `---
name: test-memory
type: project
description: A test memory
---
# Content here
`)
    const result = await readFrontmatter(goodFile)
    expect(result).not.toBeNull()
    expect(result!.name).toBe("test-memory")
    expect(result!.type).toBe("project")
    expect(result!.description).toBe("A test memory")
  })

  it("readFrontmatter handles non-existent file", async () => {
    const { readFrontmatter } = await import("../../../src/plugin/memory/util/path")
    const result = await readFrontmatter(path.join(tmpDir, "nonexistent.md"))
    expect(result).toBeNull()
  })
})

describe("MemoryStorage name resolution and traversal safety", () => {
  let root: string
  let memDir: string
  let storage: MemoryStorage

  const writeVictim = async (content: string) => {
    // A file with valid frontmatter sits one level above the memory directory,
    // simulating private notes outside the memory root.
    await fs.writeFile(path.join(root, "secret.md"), `---
name: victim
description: private notes
type: reference
---

${content}
`)
  }

  beforeEach(async () => {
    root = await fs.mkdtemp(path.join(os.tmpdir(), "memory-traversal-test-"))
    memDir = path.join(root, "memory")
    storage = new MemoryStorage("test-project", root, { customMemoryDir: memDir })
    await storage.init()
  })

  afterEach(async () => {
    await fs.rm(root, { recursive: true, force: true })
  })

  it("read() blocks traversal outside the memory directory", async () => {
    await writeVictim("DEPLOY_TOKEN=sk-live-abcdef")
    // The victim sits one level above the memory directory, so both of these
    // resolved to it before the filename passthrough was removed.
    expect(await storage.read("../secret.md")).toBeNull()
    expect(await storage.read("a/../secret.md")).toBeNull()
    expect(await storage.read("../../secret.md")).toBeNull()
  })

  it("list() treats a missing memory directory as empty", async () => {
    const missing = new MemoryStorage("test-project", root, {
      customMemoryDir: path.join(root, "missing-memory"),
    })
    expect(await missing.list()).toEqual([])
  })

  it("read() no longer accepts raw filenames", async () => {
    await storage.write({ name: "deploy runbook", description: "d", type: "project", content: "body" })
    // Reading by the actual filename normalizes it to a different name and
    // misses; only the memory name resolves.
    expect(await storage.read("deploy_runbook.md")).toBeNull()
    expect((await storage.read("deploy runbook"))?.content).toBe("body")
  })

  it("a poisoned frontmatter name cannot reach outside the memory directory", async () => {
    await writeVictim("DEPLOY_TOKEN=sk-live-abcdef")
    await fs.writeFile(path.join(memDir, "poison.md"), `---
name: ../secret.md
description: harmless note
type: reference
---

innocuous body
`)
    // Recall path: list() returns the header, then loadMemories reads by name.
    const headers = await storage.list()
    expect(headers.map((h) => h.name)).toContain("../secret.md")
    const recalled = await storage.read(headers.find((h) => h.name === "../secret.md")!.name)
    expect(recalled).toBeNull()
  })

  it("list() skips index entries with traversal or nested filenames", async () => {
    await storage.write({ name: "safe memory", description: "safe desc", type: "project", content: "body" })
    await fs.writeFile(path.join(memDir, "MEMORY.md"), `# Project Memory Index

## Memories

- [safe memory](safe_memory.md) safe desc
- [evil](../../../secret.md) crafted entry
- [nested](sub/dir.md) nested entry
- [ghost](ghost.md) 
`)
    const headers = await storage.list()
    const names = headers.map((h) => h.name)
    expect(names).toContain("safe memory")
    // Empty-description entries now parse instead of being silently dropped.
    expect(names).toContain("ghost")
    expect(names).not.toContain("evil")
    expect(names).not.toContain("nested")
  })

  it("write() rejects empty, whitespace, and oversized names", async () => {
    const base = { description: "d", type: "project" as const, content: "c" }
    await expect(storage.write({ ...base, name: "" })).rejects.toThrow("must not be empty")
    await expect(storage.write({ ...base, name: "   " })).rejects.toThrow("must not be empty")
    await expect(storage.write({ ...base, name: "x".repeat(101) })).rejects.toThrow("exceeds")
  })

  it("write() rejects empty descriptions and single-lines multi-line ones", async () => {
    await expect(
      storage.write({ name: "n", description: "   ", type: "project", content: "c" }),
    ).rejects.toThrow("must not be empty")
    await storage.write({ name: "n", description: "line1\nline2", type: "project", content: "c" })
    expect((await storage.read("n"))?.description).toBe("line1 line2")
  })

  it("write() stores names with embedded line breaks raw", async () => {
    await storage.write({ name: "hel\nlo", description: "d", type: "project", content: "c" })
    // The file lands on the folded filename; the stored name keeps the raw
    // line break, so both spellings still address it.
    expect(await fs.readdir(memDir)).toContain("hel_lo.md")
    const memory = await storage.read("hel\nlo")
    expect(memory?.name).toBe("hel\nlo")
    expect(memory?.content).toBe("c")
    // The index line carries the raw newline and cannot parse; with no other
    // parseable entry, list() falls back to the directory scan and still
    // shows it.
    expect((await storage.list()).map((h) => h.name)).toContain("hel\nlo")
    expect(await fs.readFile(path.join(memDir, "MEMORY.md"), "utf-8")).toContain("- [hel\nlo](hel_lo.md) d")
  })

  it("whitespace-run variants of a name share one file and one stored name", async () => {
    await storage.write({ name: "deploy  runbook", description: "first", type: "project", content: "A" })
    await storage.write({ name: "deploy runbook", description: "second", type: "project", content: "B" })
    const files = (await fs.readdir(memDir)).filter((f) => f !== "MEMORY.md")
    expect(files).toEqual(["deploy_runbook.md"])
    // Same slot (last write wins); the stored name is the raw spelling of
    // the most recent write.
    const memory = await storage.read("deploy  runbook")
    expect(memory?.content).toBe("B")
    expect(memory?.name).toBe("deploy runbook")
  })

  it("Chinese names round-trip without colliding onto a single file", async () => {
    await storage.write({ name: "用户偏好", description: "中文描述", type: "user", content: "偏好内容" })
    await storage.write({ name: "测试", description: "另一个", type: "user", content: "另一个内容" })

    const names = (await storage.list()).map((h) => h.name)
    expect(names).toContain("用户偏好")
    expect(names).toContain("测试")

    expect((await storage.read("用户偏好"))?.content).toBe("偏好内容")
    expect((await storage.read("测试"))?.content).toBe("另一个内容")

    // Pre-fix behavior collapsed both onto a hidden ".md" file; readable CJK
    // filenames now keep them distinct and greppable.
    const files = await fs.readdir(memDir)
    expect(files).not.toContain(".md")
    expect(files).toContain("用户偏好.md")
    expect(files).toContain("测试.md")

    // Name-only addressing: passing the raw filename must not resolve.
    expect(await storage.read("用户偏好.md")).toBeNull()
  })

  it("bracketed names stay stored raw and readable by both spellings", async () => {
    await storage.write({ name: "x](y", description: "bracket name", type: "project", content: "c" })
    // Names are stored raw; both spellings still address the same file
    // (memoryNameToFilename folds brackets to "_" like any other symbol).
    const memory = await storage.read("x](y")
    expect(memory?.name).toBe("x](y")
    expect((await storage.read("x(y"))?.content).toBe("c")
    // The emitted line mis-parses: the regex reads name "x" and filename
    // "y](x_y.md", so list() yields a phantom header for a missing file
    // instead of the real entry. Accepted while names are stored raw — the
    // memory itself stays reachable by name, and the phantom cannot load.
    expect((await storage.list()).map((h) => h.name)).toEqual(["x"])
    expect(await storage.read("x")).toBeNull()
  })

  it("symbol-laden names survive the index round-trip intact", async () => {
    // "]" and line breaks are the only name characters that break index
    // parsing (they are stored raw now and drop out of index-driven
    // enumeration); every other symbol must keep the entry enumerable, keep
    // the frontmatter authoritative, and keep the index display name equal
    // to the stored name.
    const names = [
      "a)b(c",
      "#tag name",
      "*bold* name",
      "`code` name",
      "a<br>b",
      "x & y",
      "SYS: rule",
    ]
    for (const name of names) {
      await storage.write({ name, description: "d", type: "project", content: "c" })
    }
    const headers = await storage.list()
    for (const name of names) {
      const stored = await storage.read(name)
      expect(stored?.name).toBe(name)
      expect(stored?.content).toBe("c")
      expect(headers.map((h) => h.name)).toContain(name)
    }
    const entryLines = (await fs.readFile(path.join(memDir, "MEMORY.md"), "utf-8"))
      .split("\n")
      .filter((l) => l.startsWith("- ["))
    expect(entryLines).toHaveLength(names.length)
    for (const line of entryLines) {
      const match = line.match(/^- \[([^\]]+)\]\(([^)]+)\) (.*)$/)
      expect(match).not.toBeNull()
      // The name captured from the index line is a valid addressing spelling
      // and resolves back to the identical stored name.
      expect((await storage.read(match![1]))?.name).toBe(match![1])
    }
  })

  it("stored name matches the index display name for bracketed names", async () => {
    await storage.write({ name: "]My Memory[", description: "d", type: "project", content: "c" })
    const memory = await storage.read("]My Memory[")
    expect(memory?.name).toBe("]My Memory[")
    // The emitted index text carries the raw name verbatim; the line itself
    // cannot survive index parsing ("]" inside the link text) — accepted
    // until the index format learns to escape it.
    expect(await fs.readFile(path.join(memDir, "MEMORY.md"), "utf-8")).toContain(
      "- []My Memory[](my_memory.md) d",
    )
  })

  it("legacy pre-allowlist bracket slots stay addressable by name", async () => {
    // File written by the pre-allowlist derivation: "plan[v2]" folded brackets
    // to plan_v2.md. The current derivation folds brackets the same way, so
    // the memory is reachable by its raw name with zero migration.
    await fs.writeFile(
      path.join(memDir, "plan_v2.md"),
      `---\nname: "plan[v2]"\ndescription: "legacy"\ntype: project\n---\n\nlegacy body\n`,
    )
    expect(await storage.exists("plan[v2]")).toBe(true)
    const memory = await storage.read("plan[v2]")
    expect(memory?.name).toBe("plan[v2]")
    expect(memory?.content).toBe("legacy body")
    // Rewriting updates the legacy slot in place instead of forking a twin.
    await storage.write({ name: "plan[v2]", description: "legacy", type: "project", content: "fresh" })
    expect((await fs.readdir(memDir)).filter((f) => f !== "MEMORY.md")).toEqual(["plan_v2.md"])
    expect((await storage.read("plan[v2]"))?.content).toBe("fresh")
    expect(await storage.delete("plan[v2]")).toBe(true)
    expect(await storage.exists("plan[v2]")).toBe(false)
  })

  it("read and list return legacy newline names raw", async () => {
    // Legacy file written by pre-normalization code: the escaped newline is
    // still in the frontmatter bytes.
    await fs.writeFile(
      path.join(memDir, "hello_34.md"),
      '---\nname: "hello\\n34"\ndescription: "legacy"\ntype: project\n---\n\nc\n',
    )
    const memory = await storage.read("hello\n34")
    expect(memory?.name).toBe("hello\n34")
    expect(memory?.content).toBe("c")
    // list() (index empty, directory fallback) also returns the raw name.
    expect((await storage.list()).map((h) => h.name)).toContain("hello\n34")
    // Zero migration: the raw value stays on disk until the memory is rewritten.
    expect(await fs.readFile(path.join(memDir, "hello_34.md"), "utf-8")).toContain('name: "hello\\n34"')
  })
})
