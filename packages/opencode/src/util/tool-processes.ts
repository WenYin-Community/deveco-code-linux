// Tracks tool child processes (currently the bash tool) so shutdown can reap
// them when the owning worker thread is terminated. Finalizers in the worker
// do not run on `worker.terminate()`, and OS-level children outlive the
// process that spawned them, so without this a running command (e.g. `sleep`)
// is orphaned when the TUI exits.

type Entry = {
  pid: number
  group: boolean
}

const live = new Map<number, Entry>()
const GRACE_MS = 300

/** Register a running tool process. Returns a function that forgets it. */
export function trackToolProcess(pid: number, group: boolean) {
  live.set(pid, { pid, group })
  return () => {
    live.delete(pid)
  }
}

/** Terminate every still-tracked tool process (and its process group, if any). */
export async function terminateTrackedToolProcesses() {
  const entries = [...live.values()]
  live.clear()
  if (entries.length === 0) return
  for (const entry of entries) signal(entry, "SIGTERM")
  const deadline = Date.now() + GRACE_MS
  while (Date.now() < deadline && entries.some(isAlive)) {
    await new Promise((resolve) => setTimeout(resolve, 25))
  }
  for (const entry of entries) {
    if (isAlive(entry)) signal(entry, "SIGKILL")
  }
}

function signal(entry: Entry, sig: NodeJS.Signals) {
  if (entry.group) {
    try {
      process.kill(-entry.pid, sig)
      return
    } catch {}
  }
  try {
    process.kill(entry.pid, sig)
  } catch {}
}

function isAlive(entry: Entry) {
  if (entry.group) {
    try {
      process.kill(-entry.pid, 0)
      return true
    } catch {}
  }
  try {
    process.kill(entry.pid, 0)
    return true
  } catch {
    return false
  }
}
