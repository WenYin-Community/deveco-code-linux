import * as InstanceState from "@/effect/instance-state"
import { ARTIFACT_KINDS, ArtifactKind, SessionSearch } from "@/session/search"
import { Effect } from "effect"
import { HttpApiBuilder } from "effect/unstable/httpapi"
import { InstanceHttpApi } from "../api"
import { SearchQuery } from "../groups/search"

const kinds = new Set<string>(ARTIFACT_KINDS)

export const searchHandlers = HttpApiBuilder.group(InstanceHttpApi, "search", (handlers) =>
  Effect.gen(function* () {
    const query = Effect.fn("SearchHttpApi.query")(function* (ctx: { query: typeof SearchQuery.Type }) {
      const instance = yield* InstanceState.context
      const artifactKinds = (ctx.query.artifactKinds ?? "")
        .split(",")
        .map((value) => value.trim())
        .filter((value): value is ArtifactKind => kinds.has(value))
      return yield* SessionSearch.search({
        projectID: instance.project.id,
        projectName: instance.project.name,
        projectDirectory: instance.worktree,
        q: ctx.query.q.slice(0, 200),
        kind: ctx.query.kind,
        workspaceID: ctx.query.workspaceID,
        artifactKinds,
        limit: ctx.query.limit,
        offset: ctx.query.offset,
      })
    })

    return handlers.handle("query", query)
  }),
)
