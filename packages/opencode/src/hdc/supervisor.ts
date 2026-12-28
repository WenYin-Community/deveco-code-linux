export * as HdcSupervisor from "./supervisor"

import { resolveHdcShimLauncher } from "./launcher"

// ─── HDC supervisor ─────────────────────────────────────────
// A real hdc is spawned under a small detached supervisor instead of
// directly by the guard host. On POSIX a child survives its parent, so a
// SIGKILLed host would otherwise leave an orphaned hdc. The supervisor
// holds a Bun IPC channel to the host: when the host disappears the OS
// closes that channel, and the supervisor terminates hdc and exits.
//
// It is detached on every platform. On Windows Bun puts ordinary children
// in a kill-on-close job, which would stop the supervisor before it could
// clean up its own child.

type StartMessage = { type: "start"; bin: string; argv: string[]; env: Record<string, string>; hostPid: number }
type SupervisorMessage = { type: "started"; pid: number } | { type: "error"; message: string }

export const TERMINATE_GRACE_MS = 1_000
const PARENT_POLL_MS = 500
const START_TIMEOUT_MS = 10_000

export interface SpawnHdcSupervisorInput {
  bin: string
  argv: string[]
  cwd?: string
  env: Record<string, string>
  stdin?: "ignore" | "pipe"
}

export interface SupervisedHdc {
  proc: Bun.Subprocess<"ignore" | "pipe", "pipe", "pipe">
  pid: Promise<number>
}

export function spawnHdcSupervisor(input: SpawnHdcSupervisorInput): SupervisedHdc {
  let settle: { resolve: (pid: number) => void; reject: (error: Error) => void } | undefined
  const pid = new Promise<number>((resolve, reject) => {
    settle = { resolve, reject }
  })

  const proc = Bun.spawn([...resolveHdcShimLauncher(), "__hdc-exec"], {
    cwd: input.cwd,
    env: input.env,
    stdin: input.stdin ?? "ignore",
    stdout: "pipe",
    stderr: "pipe",
    detached: true,
    windowsHide: true,
    ipc: (message: unknown) => {
      if (!message || typeof message !== "object") return
      const next = message as SupervisorMessage
      if (next.type === "started" && Number.isInteger(next.pid) && next.pid > 0) {
        settle?.resolve(next.pid)
        return
      }
      if (next.type === "error") settle?.reject(new Error(next.message))
    },
  })

  try {
    proc.send(
      { type: "start", bin: input.bin, argv: input.argv, env: input.env, hostPid: process.pid } satisfies StartMessage,
    )
  } catch (error) {
    proc.kill()
    throw error
  }

  // A supervisor that dies before reporting a child PID must not leave the
  // caller waiting forever for a request that can no longer run.
  void proc.exited.then((code) => {
    settle?.reject(new Error(`hdc supervisor exited before starting hdc (exit ${code})`))
  })

  return { proc, pid }
}

export async function runHdcSupervisor(): Promise<number> {
  let child: ReturnType<typeof Bun.spawn> | undefined
  let stopping = false
  const stop = () => {
    if (stopping) return
    stopping = true
    if (child && child.exitCode === null) terminateChild(child)
  }

  // Register before waiting for start: the host may die while we are waiting
  // for the start frame or while Bun.spawn is starting the real hdc.
  process.once("disconnect", stop)

  const start = await waitForStart()
  if (!start || stopping) return 1

  process.once("SIGTERM", stop)
  process.once("SIGINT", stop)
  process.once("SIGHUP", stop)
  if (stopping) return 1

  try {
    child = Bun.spawn([start.bin, ...start.argv], {
      // Do not inherit the supervisor's process.env: Bun may load a project
      // .env into it. The host captures the scrubbed environment explicitly.
      env: start.env,
      stdin: "inherit",
      stdout: "inherit",
      stderr: "inherit",
    })
  } catch (error) {
    send({ type: "error", message: error instanceof Error ? error.message : String(error) })
    return 1
  }

  if (!child.pid) {
    send({ type: "error", message: "hdc supervisor could not determine the hdc PID" })
    return 1
  }

  if (stopping) terminateChild(child)

  send({ type: "started", pid: child.pid })
  // IPC disconnect is the primary signal. The poll is a backstop for a host
  // crash that somehow leaves the channel without an event.
  const poll = setInterval(() => {
    if (process.platform !== "win32" && process.ppid !== start.hostPid) return stop()
    if (!isAlive(start.hostPid)) stop()
  }, PARENT_POLL_MS)
  poll.unref?.()

  const code = await child.exited
  clearInterval(poll)
  process.removeListener("disconnect", stop)
  process.removeListener("SIGTERM", stop)
  process.removeListener("SIGINT", stop)
  process.removeListener("SIGHUP", stop)
  return stopping ? 1 : (code ?? 1)
}

interface StartWaiter {
  done: boolean
  timer: ReturnType<typeof setTimeout> | undefined
  resolve: (message?: StartMessage) => void
  onMessage: (message: unknown) => void
  onDisconnect: () => void
}

function waitForStart(): Promise<StartMessage | undefined> {
  return new Promise((resolve) => {
    const waiter = createStartWaiter(resolve)
    process.on("message", waiter.onMessage)
    process.once("disconnect", waiter.onDisconnect)
    scheduleStartTimeout(waiter)
  })
}

function createStartWaiter(resolve: (message?: StartMessage) => void): StartWaiter {
  const waiter: StartWaiter = {
    done: false,
    timer: undefined,
    resolve,
    onMessage: (message: unknown) => handleStartMessage(waiter, message),
    onDisconnect: () => finishStart(waiter),
  }
  return waiter
}

function scheduleStartTimeout(waiter: StartWaiter): void {
  const timer = setTimeout(() => finishStart(waiter), START_TIMEOUT_MS)
  timer.unref?.()
  waiter.timer = timer
}

function handleStartMessage(waiter: StartWaiter, message: unknown): void {
  const start = parseStartMessage(message)
  if (start) finishStart(waiter, start)
}

function finishStart(waiter: StartWaiter, message?: StartMessage): void {
  if (waiter.done) return
  waiter.done = true
  if (waiter.timer) clearTimeout(waiter.timer)
  process.removeListener("message", waiter.onMessage)
  process.removeListener("disconnect", waiter.onDisconnect)
  waiter.resolve(message)
}

function parseStartMessage(message: unknown): StartMessage | undefined {
  if (!message || typeof message !== "object") return undefined
  const next = message as StartMessage
  if (next.type !== "start" || typeof next.bin !== "string" || !Array.isArray(next.argv)) return undefined
  if (!next.argv.every((arg): arg is string => typeof arg === "string")) return undefined
  if (!next.env || typeof next.env !== "object") return undefined
  if (!Object.values(next.env).every((value) => typeof value === "string")) return undefined
  if (!Number.isInteger(next.hostPid) || next.hostPid <= 0) return undefined
  return next
}

function send(message: SupervisorMessage) {
  if (!process.send || process.connected === false) return
  try {
    process.send(message)
  } catch {
    // The host is already gone; the child is cleaned up below.
  }
}

function terminateChild(child: ReturnType<typeof Bun.spawn>) {
  // Signal through the child handle, not a remembered PID: once the child
  // exits, that PID may be reused before the grace timer fires. Never
  // enumerate or run `hdc kill`: an hdc server/daemon or another instance's
  // hdc may be shared by parallel tasks and is outside this supervisor.
  try {
    child.kill("SIGTERM")
  } catch {
    return
  }
  const timer = setTimeout(() => {
    if (child.exitCode !== null) return
    try {
      child.kill("SIGKILL")
    } catch {
      // The child exited between the exit check and the signal.
    }
  }, TERMINATE_GRACE_MS)
  timer.unref?.()
}

function isAlive(pid: number): boolean {
  try {
    process.kill(pid, 0)
    return true
  } catch {
    return false
  }
}
