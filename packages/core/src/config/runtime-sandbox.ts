import type { SandboxConfig } from "./sandbox"
import { Global } from "../global"
import path from "node:path"
import { readFile, writeFile, unlink, rename, mkdir, readdir } from "node:fs/promises"

// Runtime sandbox override (S-SESS-1).
// Persisted per process at <data_dir>/runtime-sandbox/<pid>.json.
// Local TUI shares the server PID; separate deveco instances use separate files.

const DIRNAME = "runtime-sandbox"

function dir(): string {
  return path.join(Global.Path.data, DIRNAME)
}

function filepath(): string {
  return path.join(dir(), `${process.pid}.json`)
}

export async function setRuntimeSandbox(config: SandboxConfig | undefined) {
  const fp = filepath()
  if (!config) {
    try {
      await unlink(fp)
    } catch (err) {
      if (err instanceof Error && "code" in err && err.code === "ENOENT") return undefined
      console.warn(`[sandbox] Failed to clear runtime override:`, err instanceof Error ? err.message : String(err))
    }
    return undefined
  }
  // Atomic write: temp file + rename (FR-UI-006).
  const tmpPath = `${fp}.${process.pid}.${Date.now()}.tmp`
  await mkdir(path.dirname(fp), { recursive: true })
  await writeFile(tmpPath, JSON.stringify(config), "utf-8")
  try {
    await rename(tmpPath, fp)
  } catch {
    // Fallback: direct write if rename fails (e.g. cross-device)
    await writeFile(fp, JSON.stringify(config), "utf-8")
  }
}

export async function getRuntimeSandbox(): Promise<SandboxConfig | undefined> {
  try {
    const text = await readFile(filepath(), "utf-8")
    const parsed = JSON.parse(text) as Record<string, unknown>
    const sandbox = parsed?.profile !== undefined || parsed?.network !== undefined || parsed?.profiles !== undefined
      ? (parsed as SandboxConfig)
      : undefined
    return sandbox
  } catch (err) {
    // ENOENT is normal (no override set); other errors are diagnostic
    if (err instanceof Error && "code" in err && err.code === "ENOENT") return undefined
    console.warn(`[sandbox] Failed to read runtime override:`, err instanceof Error ? err.message : String(err))
    return undefined
  }
}

// Clear stale runtime override from a previous session (S-SESS-1, FR-UI-006):
// runtime injection is session-scoped — restart must restore the layered merge result.
// Each instance only clears its own file + stale files from dead processes.
export async function clearRuntimeSandbox() {
  await clearStaleRuntimeFiles()
  try {
    await unlink(filepath())
  } catch (err) {
    if (err instanceof Error && "code" in err && err.code === "ENOENT") return undefined
    console.warn(`[sandbox] Failed to clear runtime override on bootstrap:`, err instanceof Error ? err.message : String(err))
  }
}

/** Remove runtime-sandbox files owned by dead processes. */
async function clearStaleRuntimeFiles() {
  const files = await readdir(dir()).catch(() => [] as string[])
  for (const file of files) {
    if (!file.endsWith(".json")) continue
    const owner = Number.parseInt(file.slice(0, -5), 10)
    if (!Number.isFinite(owner) || owner === process.pid) continue
    try { process.kill(owner, 0) } catch { await unlink(path.join(dir(), file)).catch(() => {}) }
  }
}
