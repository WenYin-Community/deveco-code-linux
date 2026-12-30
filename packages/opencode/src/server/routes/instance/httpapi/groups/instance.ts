import { Agent } from "@/agent/agent"
import { Command } from "@/command"
import { Format } from "@/format"
import { LSP } from "@/lsp/lsp"
import { Vcs } from "@/project/vcs"
import { Skill } from "@/skill"
import { Schema } from "effect"
import { HttpApi, HttpApiEndpoint, HttpApiGroup, HttpApiSchema, OpenApi } from "effect/unstable/httpapi"
import { Authorization } from "../middleware/authorization"
import { InstanceContextMiddleware } from "../middleware/instance-context"
import {
  WorkspaceRoutingMiddleware,
  WorkspaceRoutingQuery,
  WorkspaceRoutingQueryFields,
} from "../middleware/workspace-routing"
import { described } from "./metadata"
import { SkillNotFoundError } from "../errors"

const PathInfo = Schema.Struct({
  home: Schema.String,
  state: Schema.String,
  config: Schema.String,
  data: Schema.String,
  projectConfig: Schema.String,
  worktree: Schema.String,
  directory: Schema.String,
}).annotate({ identifier: "Path" })

export const VcsDiffQuery = Schema.Struct({
  ...WorkspaceRoutingQueryFields,
  mode: Vcs.Mode,
  context: Schema.optional(Schema.NumberFromString.check(Schema.isInt(), Schema.isGreaterThanOrEqualTo(0))),
  /** Return one full-context patch for this repository-root-relative path. */
  file: Schema.optional(Schema.String),
  /** Pin committed mode to one immutable commit. */
  commitOid: Schema.optional(Schema.String),
  /** Pin branch mode to immutable source and target commits. */
  sourceOid: Schema.optional(Schema.String),
  targetOid: Schema.optional(Schema.String),
})

export const VcsDiffSummaryQuery = Schema.Struct({
  ...WorkspaceRoutingQueryFields,
  mode: Vcs.Mode,
  commitOid: Schema.optional(Schema.String),
  sourceOid: Schema.optional(Schema.String),
  targetOid: Schema.optional(Schema.String),
  /** Split file metadata from line counts; omitted keeps the complete response. */
  counts: Schema.optional(Vcs.SummaryCounts),
})

export const VcsCommitsQuery = Schema.Struct({
  ...WorkspaceRoutingQueryFields,
  limit: Schema.optional(
    Schema.NumberFromString.check(Schema.isInt(), Schema.isGreaterThanOrEqualTo(1), Schema.isLessThanOrEqualTo(100)),
  ),
  cursor: Schema.optional(Schema.String),
})

export class ApiVcsDiffQueryError extends Schema.ErrorClass<ApiVcsDiffQueryError>("VcsDiffQueryError")(
  {
    name: Schema.Literal("VcsDiffQueryError"),
    data: Schema.Struct({
      message: Schema.String,
    }),
  },
  { httpApiStatus: 400 },
) {}

export class ApiVcsApplyError extends Schema.ErrorClass<ApiVcsApplyError>("VcsApplyError")(
  {
    name: Schema.Literal("VcsApplyError"),
    data: Schema.Struct({
      message: Schema.String,
      reason: Schema.Literals(["non-git", "not-clean"]),
    }),
  },
  { httpApiStatus: 400 },
) {}

export const InstancePaths = {
  dispose: "/instance/dispose",
  refreshConfig: "/instance/refresh-config",
  path: "/path",
  vcs: "/vcs",
  vcsStatus: "/vcs/status",
  vcsCommits: "/vcs/commits",
  vcsBranches: "/vcs/branches",
  vcsDiff: "/vcs/diff",
  vcsDiffSummary: "/vcs/diff/summary",
  vcsDiffRaw: "/vcs/diff/raw",
  vcsApply: "/vcs/apply",
  command: "/command",
  agent: "/agent",
  skill: "/skill",
  skillStatus: "/skill/status",
  lsp: "/lsp",
  formatter: "/formatter",
} as const

export const InstanceApi = HttpApi.make("instance")
  .add(
    HttpApiGroup.make("instance")
      .add(
        HttpApiEndpoint.post("dispose", InstancePaths.dispose, {
          query: WorkspaceRoutingQuery,
          success: described(Schema.Boolean, "Instance disposed"),
        }).annotateMerge(
          OpenApi.annotations({
            identifier: "instance.dispose",
            summary: "Dispose instance",
            description: "Clean up and dispose the current OpenCode instance, releasing all resources.",
          }),
        ),
        HttpApiEndpoint.post("refreshConfig", InstancePaths.refreshConfig, {
          query: WorkspaceRoutingQuery,
          success: described(Schema.Boolean, "Instance config refreshed"),
        }).annotateMerge(
          OpenApi.annotations({
            identifier: "instance.refresh-config",
            summary: "Refresh config caches",
            description:
              "Selectively invalidate the instance's config-derived caches (provider, model, skill data) without disposing the instance. In-flight sessions keep running.",
          }),
        ),
        HttpApiEndpoint.get("path", InstancePaths.path, {
          query: WorkspaceRoutingQuery,
          success: PathInfo,
        }).annotateMerge(
          OpenApi.annotations({
            identifier: "path.get",
            summary: "Get paths",
            description:
              "Retrieve the current working directory and related path information for the OpenCode instance.",
          }),
        ),
        HttpApiEndpoint.get("vcs", InstancePaths.vcs, {
          query: WorkspaceRoutingQuery,
          success: described(Vcs.Info, "VCS info"),
        }).annotateMerge(
          OpenApi.annotations({
            identifier: "vcs.get",
            summary: "Get VCS info",
            description:
              "Retrieve version control system (VCS) information for the current project, such as git branch.",
          }),
        ),
        HttpApiEndpoint.get("vcsStatus", InstancePaths.vcsStatus, {
          query: WorkspaceRoutingQuery,
          success: described(Schema.Array(Vcs.FileStatus), "VCS status"),
        }).annotateMerge(
          OpenApi.annotations({
            identifier: "vcs.status",
            summary: "Get VCS status",
            description: "Retrieve changed files in the current working tree without patches.",
          }),
        ),
        HttpApiEndpoint.get("vcsCommits", InstancePaths.vcsCommits, {
          query: VcsCommitsQuery,
          success: described(Vcs.CommitPage, "Recent commits reachable from HEAD"),
        }).annotateMerge(
          OpenApi.annotations({
            identifier: "vcs.commits",
            summary: "List recent commits",
            description: "List commits reachable from the current HEAD without patches or file statistics.",
          }),
        ),
        HttpApiEndpoint.get("vcsBranches", InstancePaths.vcsBranches, {
          query: WorkspaceRoutingQuery,
          success: described(Vcs.BranchList, "Local and remote-tracking branches"),
        }).annotateMerge(
          OpenApi.annotations({
            identifier: "vcs.branches",
            summary: "List branches",
            description: "List local and remote-tracking branches with their current commit ids.",
          }),
        ),
        HttpApiEndpoint.get("vcsDiff", InstancePaths.vcsDiff, {
          query: VcsDiffQuery,
          success: described(Schema.Array(Vcs.FileDiff), "VCS diff"),
          error: ApiVcsDiffQueryError,
        }).annotateMerge(
          OpenApi.annotations({
            identifier: "vcs.diff",
            summary: "Get VCS diff",
            description: "Retrieve a git diff for a working-tree mode or an explicit commit selection.",
          }),
        ),
        HttpApiEndpoint.get("vcsDiffSummary", InstancePaths.vcsDiffSummary, {
          query: VcsDiffSummaryQuery,
          success: described(Vcs.DiffSummary, "VCS diff summary"),
          error: ApiVcsDiffQueryError,
        }).annotateMerge(
          OpenApi.annotations({
            identifier: "vcs.diff.summary",
            summary: "Get VCS diff summary",
            description: "Retrieve changed files and line counts without patches.",
          }),
        ),
        HttpApiEndpoint.get("vcsDiffRaw", InstancePaths.vcsDiffRaw, {
          query: WorkspaceRoutingQuery,
          success: described(
            Schema.String.pipe(HttpApiSchema.asText({ contentType: "text/x-diff; charset=utf-8" })),
            "Raw VCS diff",
          ),
        }).annotateMerge(
          OpenApi.annotations({
            identifier: "vcs.diff.raw",
            summary: "Get raw VCS diff",
            description: "Retrieve a raw patch for current uncommitted changes.",
          }),
        ),
        HttpApiEndpoint.post("vcsApply", InstancePaths.vcsApply, {
          query: WorkspaceRoutingQuery,
          payload: Vcs.ApplyInput,
          success: described(Vcs.ApplyResult, "VCS patch applied"),
          error: ApiVcsApplyError,
        }).annotateMerge(
          OpenApi.annotations({
            identifier: "vcs.apply",
            summary: "Apply VCS patch",
            description: "Apply a raw patch to the current working tree.",
          }),
        ),
        HttpApiEndpoint.get("command", InstancePaths.command, {
          query: WorkspaceRoutingQuery,
          success: described(Schema.Array(Command.Info), "List of commands"),
        }).annotateMerge(
          OpenApi.annotations({
            identifier: "command.list",
            summary: "List commands",
            description: "Get a list of all available commands in the OpenCode system.",
          }),
        ),
        HttpApiEndpoint.get("agent", InstancePaths.agent, {
          query: WorkspaceRoutingQuery,
          success: described(Schema.Array(Agent.Info), "List of agents"),
        }).annotateMerge(
          OpenApi.annotations({
            identifier: "app.agents",
            summary: "List agents",
            description: "Get a list of all available AI agents in the OpenCode system.",
          }),
        ),
        HttpApiEndpoint.get("skill", InstancePaths.skill, {
          query: WorkspaceRoutingQuery,
          success: described(Schema.Array(Skill.Info), "List of skills"),
        }).annotateMerge(
          OpenApi.annotations({
            identifier: "app.skills",
            summary: "List skills",
            description: "Get all enabled skills in the OpenCode system.",
          }),
        ),
        HttpApiEndpoint.get("skillStatus", InstancePaths.skillStatus, {
          query: WorkspaceRoutingQuery,
          success: described(Schema.Array(Skill.Status), "List of skill statuses"),
        }).annotateMerge(
          OpenApi.annotations({
            identifier: "app.skills.status",
            summary: "List skill statuses",
            description: "Get all discovered skills with their scope and enabled state.",
          }),
        ),
        HttpApiEndpoint.patch("skillUpdate", `${InstancePaths.skill}/:name`, {
          params: { name: Schema.String },
          query: WorkspaceRoutingQuery,
          payload: Skill.UpdateInput,
          success: described(Skill.Status, "Updated skill"),
          error: SkillNotFoundError,
        }).annotateMerge(
          OpenApi.annotations({
            identifier: "app.skills.update",
            summary: "Enable or disable skill",
            description: "Persistently enable or disable one discovered global or project skill by name.",
          }),
        ),
        HttpApiEndpoint.get("lsp", InstancePaths.lsp, {
          query: WorkspaceRoutingQuery,
          success: described(Schema.Array(LSP.Status), "LSP server status"),
        }).annotateMerge(
          OpenApi.annotations({
            identifier: "lsp.status",
            summary: "Get LSP status",
            description: "Get LSP server status",
          }),
        ),
        HttpApiEndpoint.get("formatter", InstancePaths.formatter, {
          query: WorkspaceRoutingQuery,
          success: described(Schema.Array(Format.Status), "Formatter status"),
        }).annotateMerge(
          OpenApi.annotations({
            identifier: "formatter.status",
            summary: "Get formatter status",
            description: "Get formatter status",
          }),
        ),
      )
      .annotateMerge(
        OpenApi.annotations({
          title: "instance",
          description: "Experimental HttpApi instance read routes.",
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
