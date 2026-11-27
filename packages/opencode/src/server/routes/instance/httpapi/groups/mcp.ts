import { MCP } from "@/mcp"
import { ConfigMCPV1 } from "@opencode-ai/core/v1/config/mcp"
import { Schema } from "effect"
import { HttpApi, HttpApiEndpoint, HttpApiError, HttpApiGroup, OpenApi } from "effect/unstable/httpapi"
import { McpConfigFileError, McpServerNotFoundError, McpValidationError } from "../errors"
import { Authorization } from "../middleware/authorization"
import { InstanceContextMiddleware } from "../middleware/instance-context"
import { WorkspaceRoutingMiddleware, WorkspaceRoutingQuery, WorkspaceRoutingQueryFields } from "../middleware/workspace-routing"
import { described } from "./metadata"

export const AddPayload = Schema.Struct({
  name: Schema.String,
  config: ConfigMCPV1.Info,
})

export const StatusMap = Schema.Record(Schema.String, MCP.Status)
export const AuthStartResponse = Schema.Struct({
  authorizationUrl: Schema.String,
  oauthState: Schema.String,
})
export const AuthCallbackPayload = Schema.Struct({
  code: Schema.String,
})
export const AuthRemoveResponse = Schema.Struct({
  success: Schema.Literal(true),
})
export class UnsupportedOAuthError extends Schema.ErrorClass<UnsupportedOAuthError>("McpUnsupportedOAuthError")(
  { error: Schema.String },
  { httpApiStatus: 400 },
) {}

export const PutPayload = Schema.Struct({
  config: ConfigMCPV1.Info,
  scope: Schema.optional(Schema.Literals(["global", "project"])),
})

export const EnabledPayload = Schema.Struct({
  enabled: Schema.Boolean,
})

export const ServerDetail = Schema.Struct({
  name: Schema.String,
  config: Schema.Record(Schema.String, Schema.Unknown),
  scope: Schema.Literals(["global", "project"]),
  overridden: Schema.Boolean,
  status: Schema.optional(MCP.Status),
}).annotate({ identifier: "McpServerDetail" })

export const DetailResponse = Schema.Struct({
  servers: Schema.Record(Schema.String, ServerDetail),
}).annotate({ identifier: "McpDetailResponse" })

export const ToolParameter = Schema.Struct({
  name: Schema.String,
  description: Schema.String,
  required: Schema.Boolean,
}).annotate({ identifier: "McpToolParameter" })

export const ToolDetail = Schema.Struct({
  id: Schema.String,
  name: Schema.String,
  description: Schema.String,
  parameters: Schema.Array(ToolParameter),
}).annotate({ identifier: "McpToolDetail" })

export const ToolsResponse = Schema.Struct({
  name: Schema.String,
  status: MCP.Status,
  tools: Schema.Array(ToolDetail),
  total: Schema.Number,
}).annotate({ identifier: "McpToolsResponse" })

export const DetailQuery = Schema.Struct({
  ...WorkspaceRoutingQueryFields,
  reveal: Schema.optional(Schema.Boolean),
})

export const RemoveQuery = Schema.Struct({
  ...WorkspaceRoutingQueryFields,
  scope: Schema.optional(Schema.Literals(["global", "project"])),
})

export const McpPaths = {
  status: "/mcp",
  detail: "/mcp/detail",
  server: "/mcp/:name",
  tools: "/mcp/:name/tools",
  enabled: "/mcp/:name/enabled",
  auth: "/mcp/:name/auth",
  authCallback: "/mcp/:name/auth/callback",
  authAuthenticate: "/mcp/:name/auth/authenticate",
  connect: "/mcp/:name/connect",
  disconnect: "/mcp/:name/disconnect",
} as const

export const McpApi = HttpApi.make("mcp")
  .add(
    HttpApiGroup.make("mcp")
      .add(
        HttpApiEndpoint.get("status", McpPaths.status, {
          query: WorkspaceRoutingQuery,
          success: described(Schema.Record(Schema.String, MCP.Status), "MCP server status"),
        }).annotateMerge(
          OpenApi.annotations({
            identifier: "mcp.status",
            summary: "Get MCP status",
            description: "Get the status of all Model Context Protocol (MCP) servers.",
          }),
        ),
        HttpApiEndpoint.post("add", McpPaths.status, {
          query: WorkspaceRoutingQuery,
          payload: AddPayload,
          success: described(StatusMap, "MCP server added successfully"),
          error: HttpApiError.BadRequest,
        }).annotateMerge(
          OpenApi.annotations({
            identifier: "mcp.add",
            summary: "Add MCP server",
            description: "Dynamically add a new Model Context Protocol (MCP) server to the system.",
          }),
        ),
        HttpApiEndpoint.post("authStart", McpPaths.auth, {
          params: { name: Schema.String },
          query: WorkspaceRoutingQuery,
          success: described(AuthStartResponse, "OAuth flow started"),
          error: [UnsupportedOAuthError, McpServerNotFoundError],
        }).annotateMerge(
          OpenApi.annotations({
            identifier: "mcp.auth.start",
            summary: "Start MCP OAuth",
            description: "Start OAuth authentication flow for a Model Context Protocol (MCP) server.",
          }),
        ),
        HttpApiEndpoint.post("authCallback", McpPaths.authCallback, {
          params: { name: Schema.String },
          query: WorkspaceRoutingQuery,
          payload: AuthCallbackPayload,
          success: described(MCP.Status, "OAuth authentication completed"),
          error: [HttpApiError.BadRequest, McpServerNotFoundError],
        }).annotateMerge(
          OpenApi.annotations({
            identifier: "mcp.auth.callback",
            summary: "Complete MCP OAuth",
            description:
              "Complete OAuth authentication for a Model Context Protocol (MCP) server using the authorization code.",
          }),
        ),
        HttpApiEndpoint.post("authAuthenticate", McpPaths.authAuthenticate, {
          params: { name: Schema.String },
          query: WorkspaceRoutingQuery,
          success: described(MCP.Status, "OAuth authentication completed"),
          error: [UnsupportedOAuthError, McpServerNotFoundError],
        }).annotateMerge(
          OpenApi.annotations({
            identifier: "mcp.auth.authenticate",
            summary: "Authenticate MCP OAuth",
            description: "Start OAuth flow and wait for callback (opens browser).",
          }),
        ),
        HttpApiEndpoint.delete("authRemove", McpPaths.auth, {
          params: { name: Schema.String },
          query: WorkspaceRoutingQuery,
          success: described(AuthRemoveResponse, "OAuth credentials removed"),
        }).annotateMerge(
          OpenApi.annotations({
            identifier: "mcp.auth.remove",
            summary: "Remove MCP OAuth",
            description:
              "Remove OAuth credentials for an MCP server. No existence guard: retained credentials stay reachable through this endpoint even after the server is deleted and instances rebuild; unknown names are a safe no-op.",
          }),
        ),
        HttpApiEndpoint.post("connect", McpPaths.connect, {
          params: { name: Schema.String },
          query: WorkspaceRoutingQuery,
          success: described(Schema.Boolean, "MCP server connected successfully"),
          error: McpServerNotFoundError,
        }).annotateMerge(
          OpenApi.annotations({
            identifier: "mcp.connect",
            description: "Connect an MCP server.",
          }),
        ),
        HttpApiEndpoint.post("disconnect", McpPaths.disconnect, {
          params: { name: Schema.String },
          query: WorkspaceRoutingQuery,
          success: described(Schema.Boolean, "MCP server disconnected successfully"),
          error: McpServerNotFoundError,
        }).annotateMerge(
          OpenApi.annotations({
            identifier: "mcp.disconnect",
            description: "Disconnect an MCP server.",
          }),
        ),
        HttpApiEndpoint.get("detail", McpPaths.detail, {
          query: DetailQuery,
          success: described(DetailResponse, "MCP server detail (config + runtime status)"),
          error: McpConfigFileError,
        }).annotateMerge(
          OpenApi.annotations({
            identifier: "mcp.detail",
            summary: "Get MCP server detail",
            description:
              "Live view of configured MCP servers: global-side configs merged from config files in loader priority, runtime status, per-entry scope and overridden flag (a project-level same-name entry marks the global row overridden; project-only names are returned so the client can validate same names and hide them from the settings list). Values of sensitive-looking keys (token/secret/authorization/key/password) are masked unless reveal=true; secrets embedded inside command arguments or URLs are a known boundary and stay visible (masking is a display convenience, not a security boundary).",
          }),
        ),
        HttpApiEndpoint.put("put", McpPaths.server, {
          params: { name: Schema.String },
          query: WorkspaceRoutingQuery,
          payload: PutPayload,
          success: described(MCP.Status, "Updated MCP server status"),
          error: [McpValidationError, McpConfigFileError],
        }).annotateMerge(
          OpenApi.annotations({
            identifier: "mcp.put",
            summary: "Create or update MCP server",
            description:
              "Upsert a server config into the config file (jsonc, comments preserved) and apply it to the runtime immediately.",
          }),
        ),
        HttpApiEndpoint.delete("remove", McpPaths.server, {
          params: { name: Schema.String },
          query: RemoveQuery,
          success: described(Schema.Boolean, "MCP server removed"),
          error: McpConfigFileError,
        }).annotateMerge(
          OpenApi.annotations({
            identifier: "mcp.remove",
            summary: "Remove MCP server",
            description:
              "Delete a server entry from the config file and disconnect the runtime. Idempotent: a missing entry succeeds.",
          }),
        ),
        HttpApiEndpoint.put("setEnabled", McpPaths.enabled, {
          params: { name: Schema.String },
          query: WorkspaceRoutingQuery,
          payload: EnabledPayload,
          success: described(MCP.Status, "Updated MCP server status"),
          error: [McpServerNotFoundError, McpConfigFileError],
        }).annotateMerge(
          OpenApi.annotations({
            identifier: "mcp.setEnabled",
            summary: "Enable or disable MCP server",
            description:
              "Lightweight enable flip: only the enabled field is rewritten inside the file lock, other fields are never overwritten by a stale full config. Global-scope entries only (project-only rows are not manageable by design).",
          }),
        ),
        HttpApiEndpoint.get("tools", McpPaths.tools, {
          params: { name: Schema.String },
          query: WorkspaceRoutingQuery,
          success: described(ToolsResponse, "MCP server tool list"),
          error: McpServerNotFoundError,
        }).annotateMerge(
          OpenApi.annotations({
            identifier: "mcp.tools",
            summary: "List MCP server tools",
            description:
              "Tool definitions of a server with per-tool parameters. Empty while not connected.",
          }),
        ),
      )
      .annotateMerge(
        OpenApi.annotations({
          title: "mcp",
          description: "Experimental HttpApi MCP routes.",
        }),
      )
      .middleware(InstanceContextMiddleware)
      .middleware(WorkspaceRoutingMiddleware)
      .middleware(Authorization),
  )
  .annotateMerge(
    OpenApi.annotations({
      title: "DevEco Code experimental HttpApi",
      version: "0.0.1",
      description: "Experimental HttpApi surface for selected instance routes.",
    }),
  )
