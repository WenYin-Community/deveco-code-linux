export * as HdcShimEnv from "./shim-env"

import { chmod, mkdir, readFile, rename, rm, writeFile } from "node:fs/promises"
import path from "node:path"
import { Global } from "@opencode-ai/core/global"
import { isolatedShellPath } from "@/util/shim"
import { resolveHdcShimLauncher } from "./launcher"
import { HdcExecutor } from "./executor"
import { HdcIpcServer } from "./ipc-server"
import { clearRegisteredSessions, handleGuardRequest, registerSession } from "./service"

// ─── HDC guard shell environment (SR1) ──────────────────────
// Wires the guard into every controlled shell:
//  1. writes the hdc shim (hdc.cmd on Windows) into the deveco bin
//     cache directory that only controlled shells put on PATH —
//     never the user's global PATH;
//  2. starts the per-process guard IPC server (lazy singleton);
//  3. injects the guard environment variables plus a PATH that
//     resolves hdc to the shim.
//
// On shutdown the guard closes its IPC server and stops active supervised
// real hdc children. The shim script itself is a stable shared launcher
// (identical across concurrent deveco processes), so it is not deleted
// on exit.
//
// If any step fails, no env is injected and the shell still
// works — hdc then fails closed at the shim (CON-05).

function unixArg(input: string) {
  return "'" + input.replaceAll("'", "'\"'\"'") + "'"
}

function windowsArg(input: string) {
  return `"${input.replaceAll('"', '""')}"`
}

function unixShimContents(launcher: readonly string[]) {
  return `#!/usr/bin/env sh\nexec ${launcher.map(unixArg).join(" ")} __hdc-shim -- "$@"\n`
}

function windowsShimContents(launcher: readonly string[]) {
  return `@ECHO OFF\r\nSETLOCAL\r\n${launcher.map(windowsArg).join(" ")} __hdc-shim -- %*\r\nENDLOCAL & exit /b %ERRORLEVEL%\r\n`
}

async function ensureHdcShim(binDir = Global.Path.bin): Promise<void> {
  const launcher = resolveHdcShimLauncher()
  await mkdir(binDir, { recursive: true })
  const shimPath = path.join(binDir, process.platform === "win32" ? "hdc.cmd" : "hdc")
  const expected = process.platform === "win32" ? windowsShimContents(launcher) : unixShimContents(launcher)
  if ((await readShimContent(shimPath)) === expected) return
  await writeShimAtomically(shimPath, expected)
}

async function readShimContent(shimPath: string): Promise<string | undefined> {
  return readFile(shimPath, "utf8").catch(() => undefined)
}

// Multiple deveco processes can arm concurrently. Publish the shared
// shim via rename so nobody observes a partially written script, and
// tolerate another process winning the race (or Windows locking the
// file while a shim is executing) when the content is already right.
async function writeShimAtomically(shimPath: string, expected: string): Promise<void> {
  const tempPath = `${shimPath}.${process.pid}.tmp`
  try {
    await writeFile(tempPath, expected, "utf8")
    if (process.platform !== "win32") await chmod(tempPath, 0o755)
    await rename(tempPath, shimPath)
  } catch (error) {
    await rm(tempPath, { force: true }).catch(() => undefined)
    if ((await readShimContent(shimPath)) !== expected) throw error
  }
}

let guardReady: Promise<HdcIpcServer.HdcIpcServer> | undefined
let guardServer: HdcIpcServer.HdcIpcServer | undefined
let exitHookRegistered = false

function ensureGuardServer(): Promise<HdcIpcServer.HdcIpcServer> {
  if (guardReady) return guardReady
  const ready = HdcIpcServer.startHdcIpcServer(handleGuardRequest)
  guardReady = ready
  // A failed startup (e.g. pipe collision) must be retryable.
  ready.then(
    (server) => onGuardServerReady(ready, server),
    () => onGuardServerStartFailed(ready),
  )
  return ready
}

function onGuardServerReady(ready: Promise<HdcIpcServer.HdcIpcServer>, server: HdcIpcServer.HdcIpcServer): void {
  if (guardReady === ready) guardServer = server
}

function onGuardServerStartFailed(ready: Promise<HdcIpcServer.HdcIpcServer>): void {
  if (guardReady === ready) guardReady = undefined
}

function registerExitHook(): void {
  if (exitHookRegistered) return
  exitHookRegistered = true
  process.once("exit", cleanupOnExit)
}

function cleanupOnExit(): void {
  clearRegisteredSessions()
  HdcExecutor.killActiveHdcProcesses()
  const server = guardServer
  guardServer = undefined
  guardReady = undefined
  if (server) void server.close().catch(() => undefined)
}

export async function shutdownHdcGuard(): Promise<void> {
  const pending = guardReady
  guardReady = undefined
  const server = guardServer ?? (pending ? await pending.catch(() => undefined) : undefined)
  guardServer = undefined
  clearRegisteredSessions()
  const stopping = HdcExecutor.stopActiveHdcProcesses()
  const closing = server ? server.close().catch(() => undefined) : Promise.resolve()
  await Promise.all([closing, stopping])
}

export interface HdcGuardShellEnv {
  PATH: string
  DEVECO_CODE_HDC_ENDPOINT: string
  DEVECO_CODE_HDC_TOKEN: string
  DEVECO_CODE_HDC_SESSION: string
  DEVECO_CODE_HDC_CALL?: string
}

export interface HdcGuardShellEnvInput {
  sessionID: string | undefined
  callID: string | undefined
  currentPath: string | undefined
  directory: string | undefined
}

// Returns the env vars that route hdc through the guard for
// one shell, or undefined when the guard cannot arm itself (the
// caller then injects nothing and hdc fails closed at the shim).
// `directory` is the session's instance directory — the key the
// TUI's permission reply resolves the pending ask by, so it must
// be captured at arm time (the shell cwd may drift from it).
export async function ensureHdcGuardShellEnv(input: HdcGuardShellEnvInput): Promise<HdcGuardShellEnv | undefined> {
  // Without a session there is nothing to bind permission asks
  // to; refuse to arm rather than run unattributed (fail closed).
  if (!input.sessionID || !input.directory) return undefined

  registerExitHook()
  await ensureHdcShim()
  const server = await ensureGuardServer()
  registerSession(input.sessionID, input.directory)

  return {
    // Explicit Worker environments use case-sensitive keys, including Windows Path.
    PATH: isolatedShellPath(input.currentPath ?? process.env.PATH ?? process.env.Path, Global.Path.bin),
    DEVECO_CODE_HDC_ENDPOINT: server.endpoint,
    DEVECO_CODE_HDC_TOKEN: server.token,
    DEVECO_CODE_HDC_SESSION: input.sessionID,
    ...(input.callID ? { DEVECO_CODE_HDC_CALL: input.callID } : {}),
  }
}
