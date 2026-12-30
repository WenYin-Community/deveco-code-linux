export * as HdcExecutor from "./executor"

import path from "node:path"
import { Global } from "@opencode-ai/core/global"
import { findDevEcoHome, hdcPath } from "@/tool/lib/env"
import { HdcDenial } from "./reason"
import { spawnHdcSupervisor, TERMINATE_GRACE_MS } from "./supervisor"

// ─── HDC executor (SR1) ─────────────────────────────────────
// Spawns the REAL hdc binary by absolute path with a scrubbed
// environment. The guard's own PATH additions (shim dir) and
// DEVECO_CODE_HDC_* vars are stripped so the child can never
// re-enter the guard (no recursion, no bypass).

export interface ExecOptions {
  // Full argv AFTER the hdc program token, e.g. ["shell", "getprop"].
  argv: string[]
  cwd?: string
  signal?: AbortSignal
  onStdout: (chunk: Buffer) => void
  onStderr: (chunk: Buffer) => void
  // When provided, the spawned hdc's stdin is a pipe fed by this
  // bridge. Without it stdin is ignored.
  stdinBridge?: HdcStdinBridge
}

// A stdin sink that buffers writes until the child's stdin is
// available (Bun's spawn stdin resolves asynchronously), then
// replays them in order. `end` is delivered after all buffered
// writes. Compatible with Bun's FileSink interface (write/end).
export interface StdinSink {
  write: (chunk: Buffer) => void
  end: () => void
}

export interface HdcStdinBridge {
  sink: StdinSink
  attach: (target: StdinSink) => void
}

interface StdinBufferState {
  pending: Buffer[]
  target: StdinSink | undefined
  ended: boolean
  endQueued: boolean
}

export function createStdinSink(): HdcStdinBridge {
  const state: StdinBufferState = { pending: [], target: undefined, ended: false, endQueued: false }
  return {
    sink: {
      write: (chunk: Buffer) => bufferStdinWrite(state, chunk),
      end: () => bufferStdinEnd(state),
    },
    attach: (nextTarget: StdinSink) => attachStdinTarget(state, nextTarget),
  }
}

function bufferStdinWrite(state: StdinBufferState, chunk: Buffer): void {
  if (state.ended) return
  if (!state.target) {
    state.pending.push(chunk)
    return
  }
  state.target.write(chunk)
}

function bufferStdinEnd(state: StdinBufferState): void {
  if (state.ended) return
  state.ended = true
  if (!state.target) {
    state.endQueued = true
    return
  }
  state.target.end()
}

function attachStdinTarget(state: StdinBufferState, nextTarget: StdinSink): void {
  state.target = nextTarget
  for (const chunk of state.pending) nextTarget.write(chunk)
  state.pending.length = 0
  if (!state.endQueued) return
  state.endQueued = false
  nextTarget.end()
}

async function resolveHdcBinary(): Promise<string> {
  const home = await findDevEcoHome()
  if (!home) throw new HdcDenial("hdc_unavailable", "DevEco Studio installation not found; cannot locate the real hdc")
  const bin = hdcPath(home)
  if (!(await Bun.file(bin).exists())) {
    throw new HdcDenial("hdc_unavailable", `real hdc not found at ${bin} (fail closed)`)
  }
  return bin
}

function cleanSpawnEnv(): Record<string, string> {
  const env: Record<string, string> = {}
  const binDir = path.resolve(Global.Path.bin).toLowerCase()
  const pathKeyNames = new Set(process.platform === "win32" ? ["Path", "PATH", "path"] : ["PATH"])

  for (const [key, value] of Object.entries(process.env)) {
    if (value === undefined) continue
    if (key.toUpperCase().startsWith("DEVECO_CODE_HDC_")) continue
    if (!pathKeyNames.has(key)) {
      env[key] = value
      continue
    }
    // Strip the shim dir from PATH so the child cannot resolve our
    // `hdc` shim (case-insensitive compare on all platforms). An empty
    // result omits the variable entirely.
    const filtered = filterPathValue(value, binDir)
    if (filtered === undefined) continue
    env[key] = filtered
  }
  return env
}

function filterPathValue(value: string, binDir: string): string | undefined {
  const sep = path.delimiter
  const filtered = value
    .split(sep)
    .filter((entry) => entry.length > 0 && path.resolve(entry).toLowerCase() !== binDir)
  return filtered.length === 0 ? undefined : filtered.join(sep)
}

async function pump(stream: ReadableStream<Uint8Array> | undefined, emit: (chunk: Buffer) => void): Promise<void> {
  if (!stream) return
  const reader = stream.getReader()
  while (true) {
    const { done, value } = await reader.read()
    if (done) break
    if (value) emit(Buffer.from(value))
  }
}

interface ActiveHdc {
  proc: Bun.Subprocess<"ignore" | "pipe", "pipe", "pipe">
}

const activeProcesses = new Set<ActiveHdc>()
const SUPERVISOR_STOP_TIMEOUT_MS = TERMINATE_GRACE_MS * 2 + 1_000

function signalActiveHdc(active: ActiveHdc): void {
  // Closing the supervisor's IPC channel tells it the host is going away.
  // Only the supervisor owns the hdc child handle and its PID; the host must
  // not signal that PID directly after hdc may have exited and been reused.
  try {
    active.proc.disconnect()
  } catch {
    // The supervisor may already have exited.
  }
}

export function killActiveHdcProcesses(): void {
  const active = [...activeProcesses]
  activeProcesses.clear()
  for (const entry of active) signalActiveHdc(entry)
}

// Async shutdown path: wait for the supervisors to finish killing their
// children so shutdownHdcGuard does not return while hdc is still alive.
export async function stopActiveHdcProcesses(): Promise<void> {
  const active = [...activeProcesses]
  activeProcesses.clear()
  for (const entry of active) signalActiveHdc(entry)
  if (active.length === 0) return
  const timedOut = await waitForSupervisorExit(active)
  if (timedOut) forceKillSupervisors(active)
}

async function waitForSupervisorExit(active: ActiveHdc[]): Promise<boolean> {
  const exited = Promise.all(active.map(supervisorExit))
  return Promise.race([
    exited.then(() => false),
    Bun.sleep(SUPERVISOR_STOP_TIMEOUT_MS).then(() => true),
  ])
}

function supervisorExit(entry: ActiveHdc): Promise<unknown> {
  return entry.proc.exited.catch(() => undefined)
}

function forceKillSupervisors(active: ActiveHdc[]): void {
  for (const entry of active) {
    // A supervisor still alive after its own SIGTERM -> SIGKILL grace is
    // stuck; force only the supervisor. Never signal the hdc PID directly:
    // hdc may already have exited and its PID been reused.
    try {
      entry.proc.kill("SIGKILL")
    } catch {
      // The supervisor may already have exited.
    }
  }
}

export async function execHdc(options: ExecOptions): Promise<number> {
  const bin = await resolveHdcBinary()
  const supervised = spawnHdcSupervisor({
    bin,
    argv: options.argv,
    cwd: options.cwd,
    env: cleanSpawnEnv(),
    stdin: options.stdinBridge ? "pipe" : "ignore",
  })
  const proc = supervised.proc
  await waitForSupervisorPid(proc, supervised.pid)
  const active: ActiveHdc = { proc }
  activeProcesses.add(active)
  if (options.stdinBridge && proc.stdin) {
    options.stdinBridge.attach(proc.stdin)
  }
  const abort = () => signalActiveHdc(active)
  options.signal?.addEventListener("abort", abort, { once: true })
  if (options.signal?.aborted) abort()

  try {
    await Promise.all([pump(proc.stdout, options.onStdout), pump(proc.stderr, options.onStderr)])
    return await completeHdcRun(proc, options.signal)
  } finally {
    activeProcesses.delete(active)
    options.signal?.removeEventListener("abort", abort)
    if (proc.exitCode === null) signalActiveHdc(active)
  }
}

async function waitForSupervisorPid(proc: ActiveHdc["proc"], pid: Promise<number>): Promise<void> {
  try {
    await pid
  } catch (error) {
    proc.kill()
    throw error
  }
}

async function completeHdcRun(proc: ActiveHdc["proc"], signal?: AbortSignal): Promise<number> {
  const code = await proc.exited
  if (signal?.aborted) throw new HdcDenial("cancelled", "hdc execution was cancelled")
  return code
}

// ─── Connected-device discovery ─────────────────────────────
// `hdc list targets` cached for ≤5s. `[Empty]` output lines are
// filtered; they appear when no device is attached.

const TARGETS_CACHE_MS = 5000

let targetsCache: { at: number; targets: string[] } | undefined

export function invalidateTargetsCache(): void {
  targetsCache = undefined
}

export async function listTargets(): Promise<string[]> {
  if (targetsCache && Date.now() - targetsCache.at < TARGETS_CACHE_MS) return targetsCache.targets

  let out = ""
  let err = ""
  const code = await execHdc({
    argv: ["list", "targets"],
    onStdout: (chunk) => {
      out += chunk.toString("utf8")
    },
    onStderr: (chunk) => {
      err += chunk.toString("utf8")
    },
  })
  if (code !== 0) {
    throw new HdcDenial("device_execution_failed", `\`hdc list targets\` failed (exit ${code})${err ? `: ${err.trim()}` : ""}`)
  }

  const targets = out
    .split(/\r?\n/)
    .map((line) => line.trim())
    .filter((line) => line.length > 0 && line !== "[Empty]")
  targetsCache = { at: Date.now(), targets }
  return targets
}
