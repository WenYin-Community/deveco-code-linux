export * as McpDetail from "./detail"

import type { Tool as MCPToolDef } from "@modelcontextprotocol/sdk/types.js"
import { McpCatalog } from "./catalog"
import { McpConfigWriter } from "./config-writer"
import type { Status } from "./index"
import { isRecord } from "@/util/record"

// Read-model assembly for GET /mcp/detail and GET /mcp/:name/tools.
// Config comes from the files via McpConfigWriter.readMerged (loader-priority
// merge, live read — never the instance snapshot, design doc §10.1); runtime
// status comes from the MCP service; sensitive values are masked unless the
// caller passes reveal=1 (edit-dialog prefill only).

const SENSITIVE = /token|secret|authorization|key|password/i

export function mask(value: unknown): unknown {
  if (Array.isArray(value)) return value.map(mask)
  if (!isRecord(value)) return value
  return Object.fromEntries(
    Object.entries(value).map(([key, entry]) => [
      key,
      typeof entry === "string" && SENSITIVE.test(key) ? "****" : mask(entry),
    ]),
  )
}

export interface ServerDetail {
  readonly name: string
  readonly config: Record<string, unknown>
  readonly scope: McpConfigWriter.Scope
  readonly overridden: boolean
  readonly status: Status | undefined
}

export async function detail(
  ctx: McpConfigWriter.EntryContext,
  reveal: boolean,
): Promise<{ servers: Record<string, ServerDetail> }> {
  const entries = await McpConfigWriter.readMerged(ctx)
  const servers: Record<string, ServerDetail> = {}
  for (const [name, entry] of Object.entries(entries)) {
    servers[name] = {
      name,
      config: (reveal ? entry.config : (mask(entry.config) as Record<string, unknown>)),
      scope: entry.scope,
      overridden: entry.overridden,
      status: undefined,
    }
  }
  return { servers }
}

export function withStatus(detail: { servers: Record<string, ServerDetail> }, statuses: Record<string, Status>) {
  return {
    servers: Object.fromEntries(
      Object.entries(detail.servers).map(([name, server]) => [name, { ...server, status: statuses[name] }]),
    ),
  }
}

export interface ToolParameter {
  readonly name: string
  readonly description: string
  readonly required: boolean
}

export interface ToolDetail {
  readonly id: string
  readonly name: string
  readonly description: string
  readonly parameters: readonly ToolParameter[]
}

function parameters(schema: unknown): readonly ToolParameter[] {
  const record = isRecord(schema) ? schema : {}
  const props = isRecord(record.properties) ? record.properties : {}
  const required = new Set(
    Array.isArray(record.required) ? record.required.filter((item): item is string => typeof item === "string") : [],
  )
  return Object.entries(props).map(([name, prop]) => ({
    name,
    description: isRecord(prop) && typeof prop.description === "string" ? prop.description : "",
    required: required.has(name),
  }))
}

export async function tools(name: string, defs: readonly MCPToolDef[], status: Status) {
  const list: ToolDetail[] = defs.map((def) => ({
    // Agent-visible prefixed id, generated with the same formula as the
    // session tool key (MCP.tools()) — backend-side, single source.
    id: McpCatalog.toolKey(name, def.name),
    name: def.name,
    description: typeof def.description === "string" ? def.description : "",
    parameters: parameters(def.inputSchema),
  }))
  // Top-level name/status let the plugin render the correct panel state from
  // this single response, closing the poll-to-click race where a server
  // dropped between the last detail poll and the tools fetch.
  return { name, status, tools: list, total: list.length }
}
