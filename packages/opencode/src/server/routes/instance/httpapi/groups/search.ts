import { Schema } from "effect"
import { HttpApi, HttpApiEndpoint, HttpApiGroup, OpenApi } from "effect/unstable/httpapi"
import { SessionSearch } from "@/session/search"
import { Authorization } from "../middleware/authorization"
import { InstanceContextMiddleware } from "../middleware/instance-context"
import { WorkspaceRoutingMiddleware, WorkspaceRoutingQueryFields } from "../middleware/workspace-routing"
import { described } from "./metadata"

export const SearchQuery = Schema.Struct({
  ...WorkspaceRoutingQueryFields,
  q: Schema.String,
  kind: Schema.optional(Schema.Literals(["all", "session", "group", "artifact"])),
  workspaceID: Schema.optional(Schema.String),
  artifactKinds: Schema.optional(Schema.String),
  limit: Schema.optional(Schema.NumberFromString),
  offset: Schema.optional(Schema.NumberFromString),
})

export const SearchApi = HttpApi.make("search").add(
  HttpApiGroup.make("search")
    .add(
      HttpApiEndpoint.get("query", "/search", {
        query: SearchQuery,
        success: described(SessionSearch.Result, "Global search results"),
      }).annotateMerge(
        OpenApi.annotations({
          identifier: "search.query",
          summary: "Search the current project",
          description: "Search sessions, workspace groups, and added artifacts in the current project.",
        }),
      ),
    )
    .annotateMerge(OpenApi.annotations({ title: "search", description: "Project-wide DevEco Code search." }))
    .middleware(InstanceContextMiddleware)
    .middleware(WorkspaceRoutingMiddleware)
    .middleware(Authorization),
)
