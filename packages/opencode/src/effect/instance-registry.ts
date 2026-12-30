export type DisposerCategory = "runtime" | "config" | "provider"

interface DisposerEntry {
  readonly fn: (directory: string) => Promise<void>
  readonly category: DisposerCategory
}

const disposers = new Set<DisposerEntry>()

export function registerDisposer(fn: (directory: string) => Promise<void>, category: DisposerCategory = "runtime") {
  const entry = { fn, category }
  disposers.add(entry)
  return () => {
    disposers.delete(entry)
  }
}

export async function disposeInstance(directory: string) {
  await Promise.allSettled([...disposers].map((entry) => entry.fn(directory)))
}

// Config-category refresh: invalidates only config-derived caches; runtime
// disposers never run, so in-flight sessions and MCP/LSP clients survive.
export async function refreshConfigInstance(directory: string, scope: "config" | "provider" = "config") {
  await Promise.allSettled(
    [...disposers]
      .filter((entry) => entry.category === "provider" || entry.category === scope)
      .map((entry) => entry.fn(directory)),
  )
}
