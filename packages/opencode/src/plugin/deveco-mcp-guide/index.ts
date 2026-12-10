import { Wildcard } from "@opencode-ai/core/util/wildcard"
import type { Hooks, PluginInput } from "@opencode-ai/plugin"
import GUIDE from "./guide.txt"

// Fallback codebase route: when HomeGraph is off, teach every agent to answer
// codebase questions through the `deveco-mcp` server instead.
//
// Precedence is decided from MCP state, never by scanning `system` for HomeGraph
// text: internal plugins register before the built-in Harness, so this hook runs
// first and cannot see the section the Harness injects in the same turn.
const DEVECO_MCP = "deveco-mcp"
const HOMEGRAPH = "homegraph"
// Agent-visible tool keys. Config load rewrites `tools: { "<key>": true }` into
// `permission["<key>"] = "allow"`, so the switch is only observable there.
const REQUIRED = ["deveco-mcp_codebaseQuery", "deveco-mcp_codebaseMap"] as const
// Internal helper calls have no user turn to guide and would only pay for the
// tokens; they run on real sessions, so the system prompt is what tells them apart.
const HELPERS = ["title", "summary", "compaction"] as const
const TTL = 30_000

type Cached = { at: number; value: unknown }

const configs = new Map<string, Cached>()
const statuses = new Map<string, Cached>()

export function shouldInject(input: {
  sessionID?: string
  system: readonly string[]
  config: unknown
  status: unknown
}): boolean {
  // No session (title generator) and nothing to append to.
  if (!input.sessionID || input.system.length === 0) return false
  if (helper(input.system, input.config)) return false
  if (!allowed(input.config)) return false
  const status = fields(input.status)
  // The tools only exist while their server is connected.
  if (fields(status[DEVECO_MCP]).status !== "connected") return false
  // HomeGraph wins whenever it is connected — inject nothing at all.
  if (fields(status[HOMEGRAPH]).status === "connected") return false
  return true
}

// Permission keys are wildcard patterns and the last matching rule wins, exactly
// like `Permission.evaluate`. A tool with no matching rule falls back to "ask",
// so only an explicit `allow` counts as enabled.
function allowed(config: unknown) {
  const rules = Object.entries(fields(fields(config).permission))
  return REQUIRED.every((tool) => action(rules, tool) === "allow")
}

function action(rules: [string, unknown][], tool: string) {
  let result = "ask"
  for (const [pattern, value] of rules) {
    if (!Wildcard.match(tool, pattern)) continue
    if (typeof value === "string") {
      result = value
      continue
    }
    // Object form keys on the target pattern, which is "*" for every tool call.
    const inner = Object.entries(fields(value)).findLast(([target]) => Wildcard.match("*", target))
    if (inner) result = String(inner[1])
  }
  return result
}

function helper(system: readonly string[], config: unknown) {
  const agents = fields(fields(config).agent)
  const leading = system[0] ?? ""
  return HELPERS.some((name) => {
    const prompt = fields(agents[name]).prompt
    return typeof prompt === "string" && prompt.length > 0 && leading.startsWith(prompt)
  })
}

function fields(value: unknown): Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value) ? (value as Record<string, unknown>) : {}
}

// Diagnostics for `DEVECO_MCP_GUIDE_DEBUG`: every gate in one line, so a run that
// skips injection says which condition did it.
function trace(system: readonly string[], config: unknown, status: unknown, sessionID?: string) {
  const rules = Object.entries(fields(fields(config).permission))
  const live = fields(status)
  return {
    session: Boolean(sessionID),
    helper: helper(system, config),
    query: action(rules, REQUIRED[0]),
    map: action(rules, REQUIRED[1]),
    devecoMcp: fields(live[DEVECO_MCP]).status,
    homegraph: fields(live[HOMEGRAPH]).status,
  }
}

async function cached(map: Map<string, Cached>, directory: string, load: () => Promise<unknown>) {
  const hit = map.get(directory)
  if (hit && Date.now() - hit.at < TTL) return hit.value
  const value = await load()
  if (value !== undefined) map.set(directory, { at: Date.now(), value })
  return value
}

async function config(input: PluginInput) {
  return cached(configs, input.directory, async () => {
    const result = await input.client.config.get({ query: { directory: input.directory } })
    return result.error ? undefined : result.data
  })
}

async function status(input: PluginInput) {
  return cached(statuses, input.directory, async () => {
    const result = await input.client.mcp.status({ query: { directory: input.directory } })
    return result.error ? undefined : result.data
  })
}

export async function DevecoMcpGuidePlugin(input: PluginInput): Promise<Hooks> {
  return {
    "experimental.chat.system.transform": async (transform, output) => {
      const system = output.system
      if (!Array.isArray(system) || system.length === 0) return
      try {
        const snapshot = { config: await config(input), status: await status(input) }
        const decide = shouldInject({ sessionID: transform.sessionID, system, ...snapshot })
        if (process.env.DEVECO_MCP_GUIDE_DEBUG) {
          const state = trace(system, snapshot.config, snapshot.status, transform.sessionID)
          console.error(`[deveco-mcp-guide] inject=${decide} ${JSON.stringify(state)}`)
        }
        if (!decide) return
        system.push(GUIDE)
      } catch {
        // Guidance is optional: a failing probe must never break the turn.
      }
    },
  }
}
