import { Auth } from "@/auth"
import { UnknownError } from "../errors"

import { Schema } from "effect"
import { HttpApi, HttpApiEndpoint, HttpApiError, HttpApiGroup, OpenApi } from "effect/unstable/httpapi"
import { described } from "./metadata"
import { ProviderV2 } from "@opencode-ai/core/provider"

const AuthParams = Schema.Struct({
  providerID: ProviderV2.ID,
})

const LogQuery = Schema.Struct({
  directory: Schema.optional(Schema.String),
  workspace: Schema.optional(Schema.String),
})

export const LogInput = Schema.Struct({
  service: Schema.String.annotate({ description: "Service name for the log entry" }),
  level: Schema.Union([
    Schema.Literal("debug"),
    Schema.Literal("info"),
    Schema.Literal("error"),
    Schema.Literal("warn"),
  ]).annotate({ description: "Log level" }),
  message: Schema.String.annotate({ description: "Log message" }),
  extra: Schema.optional(Schema.Record(Schema.String, Schema.Unknown)).annotate({
    description: "Additional metadata for the log entry",
  }),
})

const HostLoginInput = Schema.Struct({
  jwt: Schema.String,
  accessToken: Schema.String,
})

const HostRefreshInput = Schema.Struct({
  jwt: Schema.String,
  expectedAccess: Schema.String,
})

export const ControlPaths = {
  auth: "/auth/:providerID",
  login: "/auth/:providerID/login",
  hostCredentials: "/auth/:providerID/host",
  hostRefresh: "/auth/:providerID/host/refresh",
  log: "/log",
} as const

export const ControlApi = HttpApi.make("control").add(
  HttpApiGroup.make("control")
    .add(
      HttpApiEndpoint.get("authList", "/auth", {
        success: Schema.Array(Schema.Struct({ providerID: Schema.String, type: Schema.String, removable: Schema.Boolean, isRealName: Schema.optional(Schema.Boolean) })),
        error: UnknownError,
      }).annotateMerge(OpenApi.annotations({
        identifier: "auth.list", summary: "List saved credential metadata",
        description: "List provider IDs and credential types without exposing secrets.",
      })),
      HttpApiEndpoint.put("authSet", ControlPaths.auth, {
        params: AuthParams,
        payload: Auth.Info,
        success: described(Schema.Boolean, "Successfully set authentication credentials"),
        error: HttpApiError.BadRequest,
      }).annotateMerge(
        OpenApi.annotations({
          identifier: "auth.set",
          summary: "Set auth credentials",
          description: "Set authentication credentials",
        }),
      ),
      HttpApiEndpoint.delete("authRemove", ControlPaths.auth, {
        params: AuthParams,
        success: described(Schema.Boolean, "Successfully removed authentication credentials"),
        error: HttpApiError.BadRequest,
      }).annotateMerge(
        OpenApi.annotations({
          identifier: "auth.remove",
          summary: "Remove auth credentials",
          description: "Remove authentication credentials",
        }),
      ),
      HttpApiEndpoint.post("loginReport", ControlPaths.login, {
        params: AuthParams,
        payload: HostLoginInput,
        success: described(Schema.Boolean, "Login status report accepted"),
        error: HttpApiError.BadRequest,
      }).annotateMerge(
        OpenApi.annotations({
          identifier: "auth.login",
          summary: "Report an interactive login",
          description: "Report an already persisted interactive login through the shared DevEco usage-report flow.",
        }),
      ),
      HttpApiEndpoint.put("hostCredentials", ControlPaths.hostCredentials, {
        params: AuthParams,
        payload: HostLoginInput,
        success: described(Schema.Boolean, "Host credentials validated and saved"),
        error: HttpApiError.BadRequest,
      }).annotateMerge(OpenApi.annotations({
        identifier: "auth.host",
        summary: "Synchronize host credentials",
        description: "Validate and save a host-owned JWT/access-token pair without reporting a new login.",
      })),
      HttpApiEndpoint.post("hostRefresh", ControlPaths.hostRefresh, {
        params: AuthParams,
        payload: HostRefreshInput,
        success: described(Schema.NullOr(Schema.String), "Renewed host access token, or null when renewal fails"),
        error: HttpApiError.BadRequest,
      }).annotateMerge(OpenApi.annotations({
        identifier: "auth.host.refresh",
        summary: "Renew host access token",
        description: "Renew a host-owned access token without reporting an interactive login.",
      })),
      HttpApiEndpoint.post("log", ControlPaths.log, {
        query: LogQuery,
        payload: LogInput,
        success: described(Schema.Boolean, "Log entry written successfully"),
        error: HttpApiError.BadRequest,
      }).annotateMerge(
        OpenApi.annotations({
          identifier: "app.log",
          summary: "Write log",
          description: "Write a log entry to the server logs with specified level and metadata.",
        }),
      ),
    )
    .annotateMerge(OpenApi.annotations({ title: "control", description: "Control plane routes." })),
)
