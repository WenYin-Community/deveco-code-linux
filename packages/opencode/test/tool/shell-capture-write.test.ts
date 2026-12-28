import { afterEach, beforeEach, describe, expect, test } from "bun:test"
import { Effect, Layer } from "effect"
import { existsSync } from "node:fs"
import { mkdir, mkdtemp, readFile, rm, writeFile } from "node:fs/promises"
import { tmpdir } from "node:os"
import path from "node:path"
import { Config } from "@/config/config"
import { Plugin } from "@/plugin"
import { Agent } from "../../src/agent/agent"
import { RuntimeFlags } from "../../src/effect/runtime-flags"
import { InstanceStore } from "../../src/project/instance-store"
import { MessageID, SessionID } from "../../src/session/schema"
import { ShellTool } from "../../src/tool/shell"
import { FSUtil } from "@opencode-ai/core/fs-util"
import { CrossSpawnSpawner } from "@opencode-ai/core/cross-spawn-spawner"
import { Truncate } from "@/tool/truncate"
import { Tool } from "@/tool/tool"
import { TestInstance } from "../fixture/fixture"
import { testInstanceStoreLayer } from "../fixture/fixture"
import { testEffect } from "../lib/effect"

const shellLayer = Layer.mergeAll(
  CrossSpawnSpawner.defaultLayer,
  FSUtil.defaultLayer,
  Plugin.defaultLayer,
  Truncate.defaultLayer,
  Config.defaultLayer,
  Agent.defaultLayer,
  RuntimeFlags.defaultLayer,
  testInstanceStoreLayer,
)
const it = testEffect(shellLayer)

const powershell = process.platform === "win32" ? (Bun.which("pwsh") ?? Bun.which("powershell")) : undefined
const bash =
  process.platform === "win32"
    ? [Bun.which("bash"), "C:\\Program Files\\Git\\bin\\bash.exe"].find(
        (candidate) => candidate && existsSync(candidate),
      )
    : (Bun.which("bash") ?? (existsSync("/bin/bash") ? "/bin/bash" : undefined))

describe("shell tool file capture", () => {
  let root: string
  let previousRoot: string | undefined
  let previousProtocol: string | undefined
  let previousShell: string | undefined

  beforeEach(async () => {
    previousRoot = process.env.DEVECO_FILE_CAPTURE_ROOT
    previousProtocol = process.env.DEVECO_FILE_CAPTURE_PROTOCOL
    previousShell = process.env.DEVECO_FILE_CAPTURE_SHELL
    root = await mkdtemp(path.join(tmpdir(), "deveco-shell-capture-"))
    process.env.DEVECO_FILE_CAPTURE_ROOT = root
    process.env.DEVECO_FILE_CAPTURE_PROTOCOL = "1"
    process.env.DEVECO_FILE_CAPTURE_SHELL = "1"
  })

  afterEach(async () => {
    if (previousRoot === undefined) delete process.env.DEVECO_FILE_CAPTURE_ROOT
    else process.env.DEVECO_FILE_CAPTURE_ROOT = previousRoot
    if (previousProtocol === undefined) delete process.env.DEVECO_FILE_CAPTURE_PROTOCOL
    else process.env.DEVECO_FILE_CAPTURE_PROTOCOL = previousProtocol
    if (previousShell === undefined) delete process.env.DEVECO_FILE_CAPTURE_SHELL
    else process.env.DEVECO_FILE_CAPTURE_SHELL = previousShell
    await rm(root, { recursive: true, force: true })
  })

  if (powershell) {
    it.instance(
      "captures PowerShell writes, copies, moves, and deletes before and after execution",
      () =>
        Effect.gen(function* () {
          const workspace = yield* TestInstance
          const target = path.join(workspace.directory, "src", "created.txt")
          yield* Effect.promise(async () => {
            await mkdir(path.dirname(target), { recursive: true })
            await writeFile(target, "line 1\n")
          })
          const info = yield* ShellTool
          const tool = yield* info.init()
          const ctx: Tool.Context = {
            sessionID: SessionID.make("ses_shell_capture"),
            messageID: MessageID.make("msg_shell_capture"),
            callID: "call_shell_capture",
            agent: "build",
            abort: AbortSignal.any([]),
            messages: [],
            metadata: () => Effect.void,
            ask: () => Effect.void,
          }

          const result = yield* tool.execute(
            {
              command:
                'Add-Content -LiteralPath "src\\created.txt" -Value @("line 4","line 5","line 6","line 7","line 8")',
              description: "Append lines to a file",
              workdir: workspace.directory,
            },
            ctx,
          )
          expect(result.metadata.exit).toBe(0)

          const journal = yield* Effect.promise(() =>
            readFile(path.join(root, "sessions", "ses_shell_capture", "capture.jsonl"), "utf8"),
          )
          const events = journal
            .trim()
            .split("\n")
            .map((line) => JSON.parse(line))
          expect(events.map((event) => event.type)).toEqual(["pending", "committed"])
          expect(events[0].adapter).toBe("shell")
          expect(events[1].files).toHaveLength(1)
          expect(events[1].files[0]).toMatchObject({
            pathRaw: "src\\created.txt",
            operation: "UPDATE",
          })

          const versions = path.join(root, "sessions", "ses_shell_capture", "versions")
          const before = yield* Effect.promise(() =>
            readFile(path.join(versions, events[1].files[0].beforeVersionId), "utf8"),
          )
          const after = yield* Effect.promise(() =>
            readFile(path.join(versions, events[1].files[0].afterVersionId), "utf8"),
          )
          expect(before).toBe("line 1\n")
          expect(after).toContain("line 4")
          expect(after).toContain("line 8")
          expect(after).not.toBe(before)

          for (const [command, operation, pathRaw, previousPathRaw] of [
            ['Copy-Item -LiteralPath "src\\created.txt" -Destination "copy.txt"', "ADD", "copy.txt", undefined],
            ['Move-Item -LiteralPath "copy.txt" -Destination "moved.txt"', "MOVE", "moved.txt", "copy.txt"],
            ['Remove-Item -LiteralPath "moved.txt"', "DELETE", "moved.txt", undefined],
          ] as const) {
            const next = yield* tool.execute(
              {
                command,
                description: "Exercise a captured shell file operation",
                workdir: workspace.directory,
              },
              { ...ctx, callID: `call_${operation.toLowerCase()}` },
            )
            expect(next.metadata.exit).toBe(0)
          }

          const allEvents = (yield* Effect.promise(() =>
            readFile(path.join(root, "sessions", "ses_shell_capture", "capture.jsonl"), "utf8"),
          ))
            .trim()
            .split("\n")
            .map((line) => JSON.parse(line))
          expect(allEvents.map((event) => event.type)).toEqual([
            "pending",
            "committed",
            "pending",
            "committed",
            "pending",
            "committed",
            "pending",
            "committed",
          ])
          expect(allEvents[3].files[0]).toMatchObject({ pathRaw: "copy.txt", operation: "ADD" })
          expect(allEvents[5].files[0]).toMatchObject({
            pathRaw: "moved.txt",
            previousPathRaw: "copy.txt",
            operation: "MOVE",
          })
          expect(allEvents[7].files[0]).toMatchObject({ pathRaw: "moved.txt", operation: "DELETE" })
        }),
      { config: { shell: powershell } },
      60_000,
    )

    it.instance(
      "leaves PowerShell writes untouched when Shell capture is disabled",
      () =>
        Effect.gen(function* () {
          delete process.env.DEVECO_FILE_CAPTURE_SHELL
          const workspace = yield* TestInstance
          const info = yield* ShellTool
          const tool = yield* info.init()
          const result = yield* tool.execute(
            {
              command: 'Set-Content -LiteralPath "disabled.txt" -Value "disabled"',
              description: "Write a file without Shell capture",
              workdir: workspace.directory,
            },
            {
              sessionID: SessionID.make("ses_pwsh_disabled"),
              messageID: MessageID.make("msg_pwsh_disabled"),
              callID: "call_pwsh_disabled",
              agent: "build",
              abort: AbortSignal.any([]),
              messages: [],
              metadata: () => Effect.void,
              ask: () => Effect.void,
            },
          )
          expect(result.metadata.exit).toBe(0)
          expect(
            yield* Effect.promise(() => readFile(path.join(workspace.directory, "disabled.txt"), "utf8")),
          ).toContain("disabled")
          expect(existsSync(path.join(root, "sessions"))).toBe(false)
          expect(existsSync(path.join(root, "locks"))).toBe(false)
        }),
      { config: { shell: powershell } },
      60_000,
    )
  } else {
    test.skip("captures PowerShell writes, copies, moves, and deletes before and after execution", () => {})
  }

  if (bash) {
    it.instance(
      "captures a Bash redirection before and after execution",
      () =>
        Effect.gen(function* () {
          const workspace = yield* TestInstance
          const info = yield* ShellTool
          const tool = yield* info.init()
          const result = yield* tool.execute(
            {
              command: "printf 'bash after' > bash-output.txt",
              description: "Write a file through Bash redirection",
              workdir: workspace.directory,
            },
            {
              sessionID: SessionID.make("ses_bash_capture"),
              messageID: MessageID.make("msg_bash_capture"),
              callID: "call_bash_capture",
              agent: "build",
              abort: AbortSignal.any([]),
              messages: [],
              metadata: () => Effect.void,
              ask: () => Effect.void,
            },
          )
          expect(result.metadata.exit).toBe(0)

          const journal = yield* Effect.promise(() =>
            readFile(path.join(root, "sessions", "ses_bash_capture", "capture.jsonl"), "utf8"),
          )
          const events = journal
            .trim()
            .split("\n")
            .map((line) => JSON.parse(line))
          expect(events.map((event) => event.type)).toEqual(["pending", "committed"])
          expect(events[0].adapter).toBe("shell")
          expect(events[1].files[0]).toMatchObject({ pathRaw: "bash-output.txt", operation: "ADD" })
          const after = yield* Effect.promise(() =>
            readFile(
              path.join(root, "sessions", "ses_bash_capture", "versions", events[1].files[0].afterVersionId),
              "utf8",
            ),
          )
          expect(after).toBe("bash after")
        }),
      { config: { shell: bash } },
      60_000,
    )

    it.instance(
      "keeps a quoted Bash tilde path literal",
      () =>
        Effect.gen(function* () {
          const workspace = yield* TestInstance
          yield* Effect.promise(() => mkdir(path.join(workspace.directory, "~")))
          const info = yield* ShellTool
          const tool = yield* info.init()
          const result = yield* tool.execute(
            {
              command: "printf 'literal' > '~/literal.txt'",
              description: "Write a quoted tilde path through Bash",
              workdir: workspace.directory,
            },
            {
              sessionID: SessionID.make("ses_bash_literal_tilde"),
              messageID: MessageID.make("msg_bash_literal_tilde"),
              callID: "call_bash_literal_tilde",
              agent: "build",
              abort: AbortSignal.any([]),
              messages: [],
              metadata: () => Effect.void,
              ask: () => Effect.void,
            },
          )
          expect(result.metadata.exit).toBe(0)

          const journal = yield* Effect.promise(() =>
            readFile(path.join(root, "sessions", "ses_bash_literal_tilde", "capture.jsonl"), "utf8"),
          )
          const events = journal
            .trim()
            .split("\n")
            .map((line) => JSON.parse(line))
          expect(events[1].files[0]).toMatchObject({ pathRaw: "~/literal.txt", operation: "ADD" })
          const after = yield* Effect.promise(() =>
            readFile(
              path.join(root, "sessions", "ses_bash_literal_tilde", "versions", events[1].files[0].afterVersionId),
              "utf8",
            ),
          )
          expect(after).toBe("literal")
        }),
      { config: { shell: bash } },
      60_000,
    )

    it.instance(
      "leaves Bash writes untouched when Shell capture is disabled",
      () =>
        Effect.gen(function* () {
          delete process.env.DEVECO_FILE_CAPTURE_SHELL
          const workspace = yield* TestInstance
          const info = yield* ShellTool
          const tool = yield* info.init()
          const result = yield* tool.execute(
            {
              command: "printf 'disabled' > disabled.txt",
              description: "Write a file without Shell capture",
              workdir: workspace.directory,
            },
            {
              sessionID: SessionID.make("ses_bash_disabled"),
              messageID: MessageID.make("msg_bash_disabled"),
              callID: "call_bash_disabled",
              agent: "build",
              abort: AbortSignal.any([]),
              messages: [],
              metadata: () => Effect.void,
              ask: () => Effect.void,
            },
          )
          expect(result.metadata.exit).toBe(0)
          expect(
            yield* Effect.promise(() => readFile(path.join(workspace.directory, "disabled.txt"), "utf8")),
          ).toBe("disabled")
          expect(existsSync(path.join(root, "sessions"))).toBe(false)
          expect(existsSync(path.join(root, "locks"))).toBe(false)
        }),
      { config: { shell: bash } },
      60_000,
    )
  } else {
    test.skip("captures a Bash redirection before and after execution", () => {})
  }

  const envShell = powershell ?? bash
  if (envShell) {
    it.instance(
      "does not pass internal file capture environment to shell children",
      () =>
        Effect.gen(function* () {
          const workspace = yield* TestInstance
          const info = yield* ShellTool
          const tool = yield* info.init()
          const command =
            envShell === powershell
              ? 'Write-Output "$env:DEVECO_FILE_CAPTURE_ROOT|$env:DEVECO_FILE_CAPTURE_PROTOCOL|$env:DEVECO_FILE_CAPTURE_SHELL"'
              : 'printf "%s|%s|%s" "$DEVECO_FILE_CAPTURE_ROOT" "$DEVECO_FILE_CAPTURE_PROTOCOL" "$DEVECO_FILE_CAPTURE_SHELL"'
          const result = yield* tool.execute(
            {
              command,
              description: "Read only the shell-visible capture environment",
              workdir: workspace.directory,
            },
            {
              sessionID: SessionID.make("ses_env_isolation"),
              messageID: MessageID.make("msg_env_isolation"),
              callID: "call_env_isolation",
              agent: "build",
              abort: AbortSignal.any([]),
              messages: [],
              metadata: () => Effect.void,
              ask: () => Effect.void,
            },
          )
          expect(result.metadata.exit).toBe(0)
          expect(result.output.trim()).toBe("||")
        }),
      { config: { shell: envShell } },
      60_000,
    )
  }
})
