import { afterEach, describe, expect, it } from "bun:test"
import fs from "node:fs/promises"
import os from "node:os"
import path from "node:path"
import { parse } from "jsonc-parser"
import { Effect } from "effect"
import { Global } from "@opencode-ai/core/global"
import { McpConfigWriter } from "../../src/mcp/config-writer"

const roots: string[] = []

// The test preload isolates XDG_CONFIG_HOME, so Global.Path.config is a
// per-process tmp dir — wipe the mcp-relevant global files between tests so
// each test starts from a known config state. The home .deveco directory is a
// project source since the loader-mirror fix, so wipe it too.
afterEach(async () => {
  await Promise.all([
    ...roots.splice(0).map((root) => fs.rm(root, { recursive: true, force: true })),
    ...["config.json", "deveco.json", "deveco.jsonc"].map((file) =>
      fs.rm(path.join(Global.Path.config, file), { force: true }),
    ),
    fs.rm(path.join(Global.Path.home, ".deveco"), { recursive: true, force: true }),
  ])
})

const ctx = (directory: string, worktree: string): McpConfigWriter.EntryContext => ({
  directory,
  worktree,
  projectID: "test-project",
})

async function globalJsonc() {
  const text = await fs.readFile(path.join(Global.Path.config, "deveco.jsonc"), "utf-8")
  return parse(text)
}

describe("mcp config writer", () => {
  it("creates the entry in a fresh global deveco.jsonc", async () => {
    const entry = { type: "local", command: ["echo", "hi"] }
    await McpConfigWriter.write("global", ctx(os.tmpdir(), os.tmpdir()), "srv", entry)
    expect((await globalJsonc()).mcp.srv).toEqual(entry)
  })

  it("preserves comments and sibling entries when writing", async () => {
    await fs.writeFile(
      path.join(Global.Path.config, "deveco.jsonc"),
      ['{', '  // managed elsewhere', '  "other": {', '    "a": 1', '  }', '}'].join("\n"),
    )
    await McpConfigWriter.write("global", ctx(os.tmpdir(), os.tmpdir()), "srv", {
      type: "remote",
      url: "https://mcp.example.com/sse",
    })

    const text = await fs.readFile(path.join(Global.Path.config, "deveco.jsonc"), "utf-8")
    expect(text).toContain("// managed elsewhere")
    const data = parse(text)
    expect(data.other).toEqual({ a: 1 })
    expect(data.mcp.srv.type).toBe("remote")
  })

  it("removes an entry, keeps the rest, and is idempotent", async () => {
    await McpConfigWriter.write("global", ctx(os.tmpdir(), os.tmpdir()), "one", { type: "local", command: ["a"] })
    await McpConfigWriter.write("global", ctx(os.tmpdir(), os.tmpdir()), "two", { type: "local", command: ["b"] })

    await McpConfigWriter.remove("global", ctx(os.tmpdir(), os.tmpdir()), "one")
    await McpConfigWriter.remove("global", ctx(os.tmpdir(), os.tmpdir()), "one")

    const data = await globalJsonc()
    expect(data.mcp.one).toBeUndefined()
    expect(data.mcp.two).toEqual({ type: "local", command: ["b"] })
  })

  it("flips only the enabled field inside the lock", async () => {
    await McpConfigWriter.write("global", ctx(os.tmpdir(), os.tmpdir()), "srv", {
      type: "local",
      command: ["a"],
      environment: { KEY: "value" },
    })

    const updated = await McpConfigWriter.setEnabled("global", ctx(os.tmpdir(), os.tmpdir()), "srv", false)
    expect(updated.entry.enabled).toBe(false)
    expect(updated.entry.environment).toEqual({ KEY: "value" })
    expect(updated.file).toBe(path.join(Global.Path.config, "deveco.jsonc"))

    const entry = (await globalJsonc()).mcp.srv
    expect(entry.enabled).toBe(false)
    expect(entry.command).toEqual(["a"])
  })

  it("reports EntryNotFoundError when flipping a missing entry", async () => {
    const attempt = McpConfigWriter.setEnabled("global", ctx(os.tmpdir(), os.tmpdir()), "ghost", true)
    expect(attempt).rejects.toBeInstanceOf(McpConfigWriter.EntryNotFoundError)
  })

  it("surfaces a corrupt config file as ConfigFileError", async () => {
    await fs.writeFile(path.join(Global.Path.config, "deveco.jsonc"), "{ broken json")
    expect(McpConfigWriter.readMerged(ctx(os.tmpdir(), os.tmpdir()))).rejects.toBeInstanceOf(
      McpConfigWriter.ConfigFileError,
    )
  })

  it("merges global and project entries with loader priority and scope", async () => {
    const worktree = await fs.mkdtemp(path.join(os.tmpdir(), "deveco-mcp-worktree-"))
    roots.push(worktree)

    await fs.writeFile(
      path.join(Global.Path.config, "deveco.json"),
      JSON.stringify({
        mcp: {
          shared: { type: "remote", url: "https://global.example/sse", timeout: 5000 },
          "global-only": { type: "local", command: ["g"] },
        },
      }),
    )
    await fs.mkdir(path.join(worktree, ".deveco"), { recursive: true })
    await fs.writeFile(
      path.join(worktree, ".deveco", "deveco.json"),
      JSON.stringify({
        mcp: {
          shared: { type: "remote", url: "https://project.example/sse" },
          "project-only": { type: "local", command: ["p"] },
        },
      }),
    )

    const merged = await McpConfigWriter.readMerged(ctx(worktree, worktree))
    // Same-name fold (v1.12): the row stays visible with the global-side
    // config and an override marker; runtime status still reflects the
    // effective (project) entry.
    expect(merged.shared.scope).toBe("global")
    expect(merged.shared.overridden).toBe(true)
    expect(merged.shared.config.url).toBe("https://global.example/sse")
    expect(merged.shared.config.timeout).toBe(5000)
    // Names untouched by project files stay global, listable, not overridden
    expect(merged["global-only"].scope).toBe("global")
    expect(merged["global-only"].overridden).toBe(false)
    // Project-only names stay off the settings list
    expect(merged["project-only"].scope).toBe("project")
  })
})

describe("mcp config entry ownership", () => {
  it("flips enabled in the file where the entry lives, not the priority file", async () => {
    await fs.writeFile(path.join(Global.Path.config, "deveco.jsonc"), JSON.stringify({ other: { a: 1 } }))
    await fs.writeFile(
      path.join(Global.Path.config, "config.json"),
      JSON.stringify({ mcp: { legacy: { type: "local", command: ["a"], enabled: true } } }),
    )

    const updated = await McpConfigWriter.setEnabled("global", ctx(os.tmpdir(), os.tmpdir()), "legacy", false)
    expect(updated.entry.enabled).toBe(false)
    // The flip lands in the file that owns the entry, not the priority file.
    expect(updated.file).toBe(path.join(Global.Path.config, "config.json"))

    // Previously this 404'd: the flip only looked at deveco.jsonc while the
    // entry lived in the lower-priority config.json.
    const jsonc = JSON.parse(await fs.readFile(path.join(Global.Path.config, "deveco.jsonc"), "utf-8"))
    expect(jsonc.mcp).toBeUndefined()
    const json = JSON.parse(await fs.readFile(path.join(Global.Path.config, "config.json"), "utf-8"))
    expect(json.mcp.legacy.enabled).toBe(false)
  })

  it("removes every global occurrence so nothing resurrects after a rebuild", async () => {
    await fs.writeFile(
      path.join(Global.Path.config, "config.json"),
      JSON.stringify({ mcp: { dup: { type: "local", command: ["low"] } } }),
    )
    await fs.writeFile(
      path.join(Global.Path.config, "deveco.jsonc"),
      JSON.stringify({ mcp: { dup: { type: "local", command: ["high"] }, keep: { type: "local", command: ["k"] } } }),
    )

    await McpConfigWriter.remove("global", ctx(os.tmpdir(), os.tmpdir()), "dup")

    const jsonc = JSON.parse(await fs.readFile(path.join(Global.Path.config, "deveco.jsonc"), "utf-8"))
    const json = JSON.parse(await fs.readFile(path.join(Global.Path.config, "config.json"), "utf-8"))
    expect(jsonc.mcp.dup).toBeUndefined()
    expect(jsonc.mcp.keep).toEqual({ type: "local", command: ["k"] })
    expect(json.mcp.dup).toBeUndefined()
  })

  it("updates the entry where it lives and drops the duplicate copies", async () => {
    await fs.writeFile(
      path.join(Global.Path.config, "config.json"),
      JSON.stringify({ mcp: { dup: { type: "local", command: ["stale"] } } }),
    )
    await fs.writeFile(
      path.join(Global.Path.config, "deveco.jsonc"),
      JSON.stringify({ mcp: { dup: { type: "local", command: ["current"] } } }),
    )

    const next = { type: "remote", url: "https://updated.example/sse" }
    await McpConfigWriter.write("global", ctx(os.tmpdir(), os.tmpdir()), "dup", next)

    // The highest-priority occurrence is updated in place and the shadowed
    // stale copy is removed, so a later DELETE cannot resurrect it.
    const jsonc = JSON.parse(await fs.readFile(path.join(Global.Path.config, "deveco.jsonc"), "utf-8"))
    const json = JSON.parse(await fs.readFile(path.join(Global.Path.config, "config.json"), "utf-8"))
    expect(jsonc.mcp.dup).toEqual(next)
    expect(json.mcp.dup).toBeUndefined()
  })
})

describe("mcp config sources", () => {
  it("merges the home ~/./.deveco project config like the runtime loader", async () => {
    await fs.mkdir(path.join(Global.Path.home, ".deveco"), { recursive: true })
    await fs.writeFile(
      path.join(Global.Path.home, ".deveco", "deveco.json"),
      JSON.stringify({ mcp: { "home-only": { type: "local", command: ["h"] } } }),
    )

    const merged = await McpConfigWriter.readMerged(ctx(os.tmpdir(), os.tmpdir()))
    expect(merged["home-only"].scope).toBe("project")
  })

  it("reads the deveco-studio isolated project config and skips worktree discovery", async () => {
    const root = await fs.mkdtemp(path.join(os.tmpdir(), "deveco-mcp-studio-"))
    const worktree = path.join(root, "worktree")
    // In deveco-studio mode Global.Path.config is <storageRoot>/config — the
    // app-name subdirectory is replaced by the storage layout (core/global.ts).
    const configDir = path.join(root, "storage", "config")
    const projectDir = path.join(configDir, "projects", "proj1", ".deveco")
    await fs.mkdir(projectDir, { recursive: true })
    await fs.mkdir(path.join(worktree, ".deveco"), { recursive: true })
    await fs.writeFile(
      path.join(configDir, "deveco.json"),
      JSON.stringify({
        mcp: { shared: { type: "local", command: ["g"] }, "global-only": { type: "local", command: ["g"] } },
      }),
    )
    await fs.writeFile(
      path.join(projectDir, "deveco.json"),
      JSON.stringify({ mcp: { shared: { type: "local", command: ["p"] }, "project-only": { type: "local", command: ["p"] } } }),
    )
    await fs.writeFile(
      path.join(worktree, ".deveco", "deveco.json"),
      JSON.stringify({ mcp: { "worktree-only": { type: "local", command: ["w"] } } }),
    )

    // Runtime.current is resolved from the environment at import time, so the
    // studio-mode behavior is asserted in a child process (pattern from
    // agent/prompt-profile.test.ts).
    const url = new URL("../../src/mcp/config-writer.ts", import.meta.url).href
    const child = Bun.spawn(
      [
        process.execPath,
        "-e",
        [
          `const { McpConfigWriter } = await import(${JSON.stringify(url)})`,
          `const entry = { directory: ${JSON.stringify(worktree)}, worktree: ${JSON.stringify(worktree)}, projectID: "proj1" }`,
          "const merged = await McpConfigWriter.readMerged(entry)",
          "console.log(JSON.stringify({ merged, shadow: await McpConfigWriter.shadowedByProject(entry, 'shared') }))",
        ].join("; "),
      ],
      {
        env: {
          ...process.env,
          DEVECO_TEST_HOME: path.join(root, "home"),
          DEVECO_STORAGE_ROOT: path.join(root, "storage"),
          DEVECO_RUNTIME_MODE: "deveco-studio",
        },
        stdout: "pipe",
        stderr: "pipe",
      },
    )
    const stdout = await new Response(child.stdout).text()
    const stderr = await new Response(child.stderr).text()
    const code = await child.exited
    if (code !== 0) throw new Error(`studio-mode child failed (${code}): ${stderr}`)
    const result = JSON.parse(stdout)
    // deveco-studio mode turns configSources.project off, but the runtime
    // loader still merges the isolated project config (mode-gated only):
    // readMerged must see it, and worktree discovery must stay off.
    expect(result.merged.shared.scope).toBe("global")
    expect(result.merged.shared.overridden).toBe(true)
    expect(result.merged["global-only"].overridden).toBe(false)
    expect(result.merged["project-only"].scope).toBe("project")
    expect(result.merged["worktree-only"]).toBeUndefined()
    expect(result.shadow).toBe(true)
    await fs.rm(root, { recursive: true, force: true })
  })
})

describe("mcp project-shadow guard", () => {
  it("flags project-only and overridden names, not pure-global ones", async () => {
    const worktree = await fs.mkdtemp(path.join(os.tmpdir(), "deveco-mcp-shadow-"))
    roots.push(worktree)

    await fs.writeFile(
      path.join(Global.Path.config, "deveco.json"),
      JSON.stringify({ mcp: { shared: { type: "local", command: ["g"] }, "global-only": { type: "local", command: ["g"] } } }),
    )
    await fs.mkdir(path.join(worktree, ".deveco"), { recursive: true })
    await fs.writeFile(
      path.join(worktree, ".deveco", "deveco.json"),
      JSON.stringify({ mcp: { shared: { type: "local", command: ["p"] }, "project-only": { type: "local", command: ["p"] } } }),
    )

    const c = ctx(worktree, worktree)
    expect(await McpConfigWriter.shadowedByProject(c, "shared")).toBe(true)
    expect(await McpConfigWriter.shadowedByProject(c, "project-only")).toBe(true)
    expect(await McpConfigWriter.shadowedByProject(c, "global-only")).toBe(false)
    expect(await McpConfigWriter.shadowedByProject(c, "missing")).toBe(false)
  })
})

describe("mcp config validation", () => {
  it("accepts a valid local entry", async () => {
    const decoded = await Effect.runPromise(
      McpConfigWriter.validate("srv", { type: "local", command: ["npx", "-y", "pkg"] }),
    )
    expect(decoded.type).toBe("local")
  })

  it("rejects the reserved name ide", async () => {
    const error = (await Effect.runPromise(
      McpConfigWriter.validate("ide", { type: "local", command: ["x"] }),
    ).catch((e) => e)) as McpConfigWriter.ValidationError
    expect(error).toBeInstanceOf(McpConfigWriter.ValidationError)
    expect(error.issues.join("\n")).toMatch(/ide/)
  })

  it("rejects case variants of the reserved name ide", async () => {
    const error = (await Effect.runPromise(
      McpConfigWriter.validate("IDE", { type: "local", command: ["x"] }),
    ).catch((e) => e)) as McpConfigWriter.ValidationError
    expect(error).toBeInstanceOf(McpConfigWriter.ValidationError)
    expect(error.issues.join("\n")).toMatch(/ide/)
  })

  it("rejects an empty command array", async () => {
    const error = (await Effect.runPromise(McpConfigWriter.validate("srv", { type: "local", command: [] })).catch(
      (e) => e,
    )) as McpConfigWriter.ValidationError
    expect(error).toBeInstanceOf(McpConfigWriter.ValidationError)
    expect(error.issues.join("\n")).toMatch(/non-empty array/)
  })

  it("rejects an unparseable url", async () => {
    const error = (await Effect.runPromise(
      McpConfigWriter.validate("srv", { type: "remote", url: "not a url" }),
    ).catch((e) => e)) as McpConfigWriter.ValidationError
    expect(error).toBeInstanceOf(McpConfigWriter.ValidationError)
    expect(error.issues.join("\n")).toMatch(/parseable URL/)
  })

  it("rejects entries without a type", async () => {
    await expect(Effect.runPromise(McpConfigWriter.validate("srv", { command: ["x"] }))).rejects.toThrow(
      /Invalid MCP configuration/,
    )
  })
})

describe("mcp config validation placeholders", () => {
  it("accepts a placeholder url and returns the raw entry", async () => {
    process.env.DEVECO_MCP_TEST_URL = "https://placeholder.example/sse"
    try {
      const decoded = await Effect.runPromise(
        McpConfigWriter.validate("srv", { type: "remote", url: "{env:DEVECO_MCP_TEST_URL}" }),
      )
      // The file keeps the raw placeholder (edit round-trip); only the
      // substituted form is checked and handed to the runtime.
      expect(decoded).toMatchObject({ url: "{env:DEVECO_MCP_TEST_URL}" })
    } finally {
      delete process.env.DEVECO_MCP_TEST_URL
    }
  })

  it("rejects a placeholder url that substitutes to something unparseable", async () => {
    process.env.DEVECO_MCP_TEST_URL = "not a url"
    try {
      const error = (await Effect.runPromise(
        McpConfigWriter.validate("srv", { type: "remote", url: "{env:DEVECO_MCP_TEST_URL}" }),
      ).catch((e) => e)) as McpConfigWriter.ValidationError
      expect(error).toBeInstanceOf(McpConfigWriter.ValidationError)
      expect(error.issues.join("\n")).toMatch(/parseable URL/)
    } finally {
      delete process.env.DEVECO_MCP_TEST_URL
    }
  })

  it("tolerates an unset env placeholder like the loader does", async () => {
    const decoded = await Effect.runPromise(
      McpConfigWriter.validate("srv", { type: "remote", url: "{env:DEVECO_MCP_TEST_URL_DEFINITELY_UNSET}" }),
    )
    expect(decoded).toMatchObject({ url: "{env:DEVECO_MCP_TEST_URL_DEFINITELY_UNSET}" })
  })
})

describe("mcp runtime substitution", () => {
  it("substitutes placeholders into the runtime form", async () => {
    process.env.DEVECO_MCP_TEST_URL = "https://runtime.example/sse"
    try {
      const runtime = await McpConfigWriter.substituteForRuntime({
        type: "remote",
        url: "{env:DEVECO_MCP_TEST_URL}",
      })
      expect(runtime.url).toBe("https://runtime.example/sse")
    } finally {
      delete process.env.DEVECO_MCP_TEST_URL
    }
  })

  it("falls back to the raw entry when substitution fails", async () => {
    const raw = { type: "remote", url: "{file:./definitely-missing-url.txt}" }
    expect(await McpConfigWriter.substituteForRuntime(raw)).toEqual(raw)
  })

  it("anchors {file:...} substitution to the file that owns the entry", async () => {
    const worktree = await fs.mkdtemp(path.join(os.tmpdir(), "deveco-mcp-filebase-"))
    roots.push(worktree)
    await fs.mkdir(path.join(worktree, ".deveco"), { recursive: true })
    await fs.writeFile(path.join(worktree, ".deveco", "url.txt"), "https://from-project.example/sse")

    const raw = { type: "remote", url: "{file:./url.txt}" }
    const file = await McpConfigWriter.write("project", ctx(worktree, worktree), "srv", raw)
    expect(file).toBe(path.join(worktree, ".deveco", "deveco.json"))
    // The loader resolves {file:...} against the declaring file's directory;
    // the runtime substitution must use the same anchor (the default global
    // base would miss the file and fall back to the raw placeholder).
    const runtime = await McpConfigWriter.substituteForRuntime(raw, file)
    expect(runtime.url).toBe("https://from-project.example/sse")
  })
})
