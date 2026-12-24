import { Effect, Schema } from "effect"
import { spawn, type ChildProcess } from "node:child_process"
import { randomUUID } from "node:crypto"
import fs from "node:fs/promises"
import path from "node:path"
import { buffer } from "node:stream/consumers"
import { Global } from "@opencode-ai/core/global"
import { Process } from "@/util/process"
import { define, type Context } from "./tool"
import { loadSavedDevEcoHome } from "./lib/env"
import DESCRIPTION from "./arkts_static_check.txt"

const Parameters = Schema.Struct({
  code: Schema.String.annotate({
    description:
      "The ONE complete ArkTS code block to check — imports, decorators, and component code, exactly as planned for the answer. Never concatenate several blocks into this value.",
  }),
})

// The check runs in a throwaway scratch project so the user's project is never touched.
const BUILD_PROFILE =
  '{"app":{"signingConfigs":[],"products":[{"name":"default","compatibleSdkVersion":"5.0.0(12)","runtimeOS":"HarmonyOS"}]},"modules":[{"name":"entry","srcPath":"./"}]}'

const CHECK_TIMEOUT_MS = 20_000
// Grace period between the polite stop and the forced kill of the checker tree.
const KILL_GRACE_MS = 3_000
// A killed tree can keep its pipes open through surviving grandchildren, so
// never wait for it forever.
const POST_KILL_WAIT_MS = 5_000
// The direct child can exit while a grandchild still holds the pipes; the
// drain must never wait longer than this either.
const DRAIN_TIMEOUT_MS = 5_000

// The ONLY sanctioned write in the ask flow: two fixed scratch files under
// this one directory tree — never the user's project. The `code` parameter is
// file CONTENT only; every path passed to the checker is a tool constant.
// Each call gets its own subdirectory (session + callID) so concurrent
// callers — even inside one session — never overwrite each other's snippet,
// and the directory is removed once the check settles.
const SCRATCH_ROOT = path.join(Global.Path.tmp, "ask-check")
// ids reach us from the provider / session layer: never let them reach the
// filesystem, and never build a path that can escape the scratch root.
const SAFE_ID = /^[A-Za-z0-9_-]{1,64}$/

function scratchDirFor(sessionID: string, callID?: string) {
  const session = SAFE_ID.test(sessionID) ? sessionID : "session"
  const call = callID && SAFE_ID.test(callID) ? callID : randomUUID()
  const dir = path.join(SCRATCH_ROOT, session, call)
  if (!dir.startsWith(SCRATCH_ROOT + path.sep)) throw new Error("scratch path escaped the scratch root")
  return dir
}

async function removeScratch(dir: string) {
  if (!dir.startsWith(SCRATCH_ROOT + path.sep)) return
  await fs.rm(dir, { recursive: true, force: true }).catch(() => undefined)
}

// The checker prints a bare file name today, but other builds print the full
// path (Windows drive letter, spaces), so the prefix before `.ets:line:col`
// is matched loosely instead of rejecting anything with a colon or a space.
const DIAGNOSTIC_LINE = /^.*?\.ets:\d+:\d+\s+-\s+(?:error|warning):\s+.+$/gm
const ANSI = /\x1b\[[0-9;]*m/g

interface CheckOk {
  status: "ok"
}
interface CheckErrors {
  status: "errors"
  diagnostics: RegExpMatchArray | string[]
}
interface CheckFailed {
  status: "failed"
  stderr: string
}
export type CheckResult = CheckOk | CheckErrors | CheckFailed

/** Parse the checker's raw output into a three-way result. Exported for tests. */
export function parseCheckOutput(input: {
  stdout: string
  stderr: string
  exitCode: number | null | undefined
  signal?: string | null
  timedOut?: boolean
  aborted?: boolean
  timeoutMs: number
}): CheckResult {
  const stdout = input.stdout.trim()
  const stderr = input.stderr.trim().replace(ANSI, "")
  // Success goes to stdout, diagnostics go to stderr with ANSI color codes.
  const combined = (stdout + "\n" + stderr).replace(ANSI, "").replace(/\r\n/g, "\n")

  // A killed checker must never read as passed: a SIGTERM handler can still
  // exit 0, and "No errors found" may already be on stdout when we kill it.
  if (input.timedOut) return { status: "failed", stderr: `checker timed out after ${input.timeoutMs / 1000}s` }
  if (input.aborted) return { status: "failed", stderr: "checker aborted" }
  if (input.signal) return { status: "failed", stderr: `checker terminated by ${input.signal}` }
  if (input.exitCode === null || input.exitCode === undefined) {
    return { status: "failed", stderr: `checker timed out after ${input.timeoutMs / 1000}s` }
  }
  if (input.exitCode === 0 || /No errors found/.test(combined)) {
    return { status: "ok" }
  }
  const diagnostics = combined.match(DIAGNOSTIC_LINE) ?? []
  if (diagnostics.length === 0) {
    return { status: "failed", stderr: stderr || stdout || `checker exited with code ${input.exitCode}` }
  }
  return { status: "errors", diagnostics }
}

// The prompt asks for at most one check per question; enforce it at runtime so
// a check → fix → re-check loop cannot run.
const usedQuestions = new Set<string>()
const MAX_TRACKED_QUESTIONS = 512

/** Returns false when this question already used its single check. Exported for tests. */
export function claimQuestionBudget(key: string): boolean {
  if (usedQuestions.has(key)) return false
  if (usedQuestions.size >= MAX_TRACKED_QUESTIONS) {
    const oldest = usedQuestions.values().next().value
    if (oldest !== undefined) usedQuestions.delete(oldest)
  }
  usedQuestions.add(key)
  return true
}

/** Test helper: forget every recorded question. */
export function resetQuestionBudget(): void {
  usedQuestions.clear()
}

type CheckerProcess = ChildProcess & { exited: Promise<number | null>; spawnState: { error?: Error } }

const sleep = (ms: number) => new Promise<void>((resolve) => setTimeout(resolve, ms))

// devecocli is a wrapper that spawns the real implementation, which in turn
// spawns its own children, so a plain kill of the direct child can leave the
// rest of the tree running.
function spawnChecker(args: string[], options: { cwd: string; env: NodeJS.ProcessEnv }): CheckerProcess {
  const spawnState: { error?: Error } = {}
  if (process.platform === "win32") {
    // cross-spawn resolves the devecocli.cmd shim; the tree is killed with taskkill /T /F.
    const proc = Process.spawn(["devecocli", ...args], {
      cwd: options.cwd,
      env: options.env,
      stdout: "pipe",
      stderr: "pipe",
    })
    return Object.assign(proc, { spawnState })
  }
  // Own process group, so wrapper → implementation → its children can be
  // signalled together. Bun.spawn has no `detached`, hence node:child_process.
  const child = spawn("devecocli", args, {
    cwd: options.cwd,
    env: options.env,
    detached: true,
    stdio: ["ignore", "pipe", "pipe"],
  })
  const exited = new Promise<number | null>((resolve) => {
    child.once("exit", (code) => resolve(code ?? null))
    // a spawn failure (ENOENT …) must report the real error instead of a timeout
    child.once("error", (error) => {
      spawnState.error = error
      resolve(null)
    })
  })
  return Object.assign(child, { exited, spawnState })
}

function signalGroup(pid: number, signal: NodeJS.Signals, leaderAlive: boolean) {
  try {
    process.kill(-pid, signal)
  } catch {
    // The group is gone (or never existed). Only fall back to the pid while the
    // leader is still ours — a recycled pid must never be signalled.
    if (!leaderAlive) return
    try {
      process.kill(pid, signal)
    } catch {
      // already exited
    }
  }
}

// Stop the whole checker tree. Never early-return on an already exited direct
// child: its grandchildren may still hold the pipes, and timeout / abort must
// keep working.
function createStopper(proc: CheckerProcess) {
  let killTimer: ReturnType<typeof setTimeout> | undefined
  const alive = () => proc.exitCode === null && proc.signalCode === null
  const stop = () => {
    if (process.platform === "win32") {
      // taskkill /T /F already kills the whole tree forcefully.
      void Process.stop(proc)
      return
    }
    const pid = proc.pid
    if (!pid) return
    signalGroup(pid, "SIGTERM", alive())
    // escalate to SIGKILL for the whole group when the polite signal is ignored
    killTimer = setTimeout(() => signalGroup(pid, "SIGKILL", alive()), KILL_GRACE_MS)
  }
  const dispose = () => {
    if (killTimer) clearTimeout(killTimer)
  }
  return { stop, dispose }
}

function releasePipes(proc: CheckerProcess) {
  proc.stdout?.destroy()
  proc.stderr?.destroy()
  proc.unref()
}

async function writeScratch(scratchDir: string, code: string) {
  await fs.mkdir(scratchDir, { recursive: true })
  await fs.writeFile(path.join(scratchDir, "build-profile.json5"), BUILD_PROFILE)
  const snippetPath = path.join(scratchDir, "snippet.ets")
  await fs.writeFile(snippetPath, code)
  return snippetPath
}

// Never inherit the server cwd (usually the user's project), and inject the
// saved Studio home the same way the shell tool does.
async function checkerEnv() {
  const env = { ...process.env }
  if (env.DEVECO_HOME?.trim()) return env
  const home = await loadSavedDevEcoHome()
  if (home) env.DEVECO_HOME = home
  return env
}

async function finishKilled(proc: CheckerProcess, timedOut: boolean, aborted: boolean) {
  // bounded wait: surviving grandchildren must never hang the tool call
  await Promise.race([proc.exited.catch(() => undefined), sleep(POST_KILL_WAIT_MS)])
  releasePipes(proc)
  return parseCheckOutput({
    stdout: "",
    stderr: "",
    exitCode: proc.exitCode,
    signal: proc.signalCode,
    timedOut,
    aborted,
    timeoutMs: CHECK_TIMEOUT_MS,
  })
}

async function drain(proc: CheckerProcess, stop: () => void): Promise<CheckResult> {
  const stdout = proc.stdout
  const stderr = proc.stderr
  if (!stdout || !stderr) throw new Error("checker output not available")
  const drained = await Promise.race([
    Promise.all([buffer(stdout), buffer(stderr)]).then(([out, err]) => ({ ok: true as const, out, err })),
    sleep(DRAIN_TIMEOUT_MS).then(() => ({ ok: false as const })),
  ])
  if (!drained.ok) {
    // a grandchild still holds the pipes: stop the tree, release them, fail
    stop()
    await Promise.race([proc.exited.catch(() => undefined), sleep(POST_KILL_WAIT_MS)])
    releasePipes(proc)
    return { status: "failed", stderr: `checker output did not drain within ${DRAIN_TIMEOUT_MS / 1000}s` }
  }
  return parseCheckOutput({
    stdout: drained.out.toString(),
    stderr: drained.err.toString(),
    exitCode: proc.exitCode,
    signal: proc.signalCode,
    timeoutMs: CHECK_TIMEOUT_MS,
  })
}

async function settle(proc: CheckerProcess, stop: () => void, abort: AbortSignal): Promise<CheckResult> {
  let timedOut = false
  let aborted = false
  let resolveKilled: (() => void) | undefined
  const killed = new Promise<void>((resolve) => {
    resolveKilled = resolve
  })
  const timer = setTimeout(() => {
    timedOut = true
    stop()
    resolveKilled?.()
  }, CHECK_TIMEOUT_MS)
  const onAbort = () => {
    aborted = true
    stop()
    resolveKilled?.()
  }
  abort.addEventListener("abort", onAbort, { once: true })
  if (abort.aborted) onAbort()
  try {
    const outcome = await Promise.race([proc.exited.then(() => "exited" as const), killed.then(() => "killed" as const)])
    if (outcome === "killed") return finishKilled(proc, timedOut, aborted)
    if (proc.spawnState.error) return { status: "failed", stderr: String(proc.spawnState.error) }
    return drain(proc, stop)
  } finally {
    clearTimeout(timer)
    abort.removeEventListener("abort", onAbort)
  }
}

async function runCheck(input: { code: string; scratchDir: string; abort: AbortSignal }): Promise<CheckResult> {
  try {
    const snippetPath = await writeScratch(input.scratchDir, input.code)
    const env = await checkerEnv()
    // Async spawn keeps the event loop free; the checker tree is stopped as a
    // whole so nothing is orphaned and keeps writing to the scratch project.
    const proc = spawnChecker(["check", "arkts", snippetPath, "--project", input.scratchDir], {
      cwd: input.scratchDir,
      env,
    })
    if (!proc.stdout || !proc.stderr) throw new Error("checker output not available")
    const { stop, dispose } = createStopper(proc)
    try {
      return await settle(proc, stop, input.abort)
    } finally {
      dispose()
    }
  } catch (error) {
    return { status: "failed", stderr: String(error) }
  } finally {
    // always clean up, including the early error paths
    await removeScratch(input.scratchDir)
  }
}

export const ArktsStaticCheckTool = define(
  "arkts_static_check",
  Effect.gen(function* () {
    return {
      get description() {
        return DESCRIPTION
      },
      parameters: Parameters,
      execute: (params: { code: string }, ctx: Context) =>
        Effect.gen(function* () {
          const lastUser = ctx.messages.findLast((message) => message.info.role === "user")
          const questionKey = `${ctx.sessionID}:${lastUser?.info.id ?? ctx.messageID}`
          if (!claimQuestionBudget(questionKey)) {
            return {
              title: "ArkTS check already used for this question",
              output:
                "arkts_static_check was already called for this question. Emit the fixed code block as planned; do not call this tool again.",
              metadata: { ok: false, errorCount: 0, failed: false, skipped: true },
            }
          }

          const scratchDir = scratchDirFor(ctx.sessionID, ctx.callID)
          yield* ctx.ask({
            permission: "arkts_static_check",
            patterns: ["*"],
            always: ["*"],
            metadata: { scratchDir },
          })

          const result = yield* Effect.promise(() =>
            runCheck({ code: params.code, scratchDir, abort: ctx.abort }),
          )

          if (result.status === "ok") {
            return {
              title: "ArkTS check passed",
              output: "ArkTS check passed: no static errors in the code block. Emit it as planned.",
              metadata: { ok: true, errorCount: 0, failed: false, skipped: false },
            }
          }
          if (result.status === "errors") {
            return {
              title: "ArkTS check found errors",
              output: `ArkTS check found ${result.diagnostics.length} error(s):\n${result.diagnostics.join("\n")}\nFix these in the code block you emit. Do not call arkts_static_check again.`,
              metadata: { ok: false, errorCount: result.diagnostics.length, failed: false, skipped: false },
            }
          }
          return {
            title: "ArkTS check failed to run",
            output: `The ArkTS checker failed to run (${result.stderr || "unknown error"}). Proceed without the check.`,
            metadata: { ok: false, errorCount: 0, failed: true, skipped: false },
          }
        }),
    }
  }),
)
