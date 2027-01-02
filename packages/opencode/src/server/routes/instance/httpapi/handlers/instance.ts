import { Agent } from "@/agent/agent"
import { Command } from "@/command"
import * as InstanceState from "@/effect/instance-state"
import { Format } from "@/format"
import { Global } from "@opencode-ai/core/global"
import { LSP } from "@/lsp/lsp"
import { Vcs } from "@/project/vcs"
import { Skill } from "@/skill"
import { Effect } from "effect"
import { HttpApiBuilder } from "effect/unstable/httpapi"
import { InstanceHttpApi } from "../api"
import { ApiVcsApplyError, ApiVcsDiffQueryError } from "../groups/instance"
import { markInstanceForDisposal } from "../lifecycle"
import { refreshInstanceConfig } from "@/server/config-refresh"
import { SkillNotFoundError } from "../errors"
import { Runtime } from "@opencode-ai/core/runtime"
import path from "path"

type VcsQuerySelection = {
  readonly commitOid?: string
  readonly sourceOid?: string
  readonly targetOid?: string
}

function validateVcsSelection(mode: Vcs.Mode, query: VcsQuerySelection): string | undefined {
  const hasCommit = query.commitOid !== undefined
  const hasSource = query.sourceOid !== undefined
  const hasTarget = query.targetOid !== undefined
  if (hasSource !== hasTarget) return "sourceOid and targetOid must be provided together"
  if (hasCommit && mode !== "committed") return "commitOid is only valid for committed mode"
  if ((hasSource || hasTarget) && mode !== "branch") {
    return "sourceOid and targetOid are only valid for branch mode"
  }
  if (mode === "committed" && !hasCommit) return "commitOid is required for committed mode"
  if (mode === "branch" && !hasSource && !hasTarget) return "sourceOid and targetOid are required for branch mode"
  if (hasCommit && !Vcs.isCommitOid(query.commitOid!)) return "commitOid must be a full hexadecimal commit id"
  if (hasSource && (!Vcs.isCommitOid(query.sourceOid!) || !Vcs.isCommitOid(query.targetOid!))) {
    return "sourceOid and targetOid must be full hexadecimal commit ids"
  }
  return undefined
}

function vcsSelection(query: VcsQuerySelection): VcsQuerySelection | undefined {
  if (query.commitOid) return { commitOid: query.commitOid }
  if (query.sourceOid && query.targetOid) {
    return { sourceOid: query.sourceOid, targetOid: query.targetOid }
  }
  return undefined
}

export const instanceHandlers = HttpApiBuilder.group(InstanceHttpApi, "instance", (handlers) =>
  Effect.gen(function* () {
    const agent = yield* Agent.Service
    const command = yield* Command.Service
    const format = yield* Format.Service
    const lsp = yield* LSP.Service
    const skill = yield* Skill.Service
    const vcs = yield* Vcs.Service

    const dispose = Effect.fn("InstanceHttpApi.dispose")(function* () {
      yield* markInstanceForDisposal(yield* InstanceState.context)
      return true
    })

    // Light alternative to dispose: invalidates only config-derived caches;
    // runtime state is untouched (see config-refresh.ts).
    const refreshConfig = Effect.fn("InstanceHttpApi.refreshConfig")(function* () {
      return yield* refreshInstanceConfig()
    })

    const getPath = Effect.fn("InstanceHttpApi.path")(function* () {
      const ctx = yield* InstanceState.context
      return {
        home: Global.Path.home,
        state: Global.Path.state,
        config: Global.Path.config,
        data: Global.Path.data,
        projectConfig:
          Runtime.current.mode === "deveco-studio"
            ? Global.projectConfig(ctx.project.id)
            : path.join(ctx.worktree, ".deveco"),
        worktree: ctx.worktree,
        directory: ctx.directory,
      }
    })

    const getVcs = Effect.fn("InstanceHttpApi.vcs")(function* () {
      const ctx = yield* InstanceState.context
      const isGit = ctx.project.vcs === "git"
      const [branch, default_branch, headOid] = yield* Effect.all([vcs.branch(), vcs.defaultBranch(), vcs.headOid()], {
        concurrency: "unbounded",
      })
      return {
        isGit,
        detached: isGit && !branch,
        branch,
        default_branch,
        ...(headOid ? { headOid } : {}),
      }
    })

    const getVcsStatus = Effect.fn("InstanceHttpApi.vcsStatus")(function* () {
      return yield* vcs.status()
    })

    const getVcsCommits = Effect.fn("InstanceHttpApi.vcsCommits")(function* (ctx: {
      query: { limit?: number; cursor?: string }
    }) {
      return yield* vcs.commits(ctx.query.limit ?? 40, ctx.query.cursor)
    })

    const getVcsBranches = Effect.fn("InstanceHttpApi.vcsBranches")(function* () {
      return yield* vcs.branches()
    })

    const getVcsDiff = Effect.fn("InstanceHttpApi.vcsDiff")(function* (ctx: {
      query: VcsQuerySelection & { mode: Vcs.Mode; context?: number; file?: string }
    }) {
      if (ctx.query.file === "" || (ctx.query.file && !Vcs.isSafeDiffPath(ctx.query.file))) {
        return yield* Effect.fail(
          new ApiVcsDiffQueryError({
            name: "VcsDiffQueryError",
            data: { message: "file must be a repository-relative path" },
          }),
        )
      }
      const invalid = validateVcsSelection(ctx.query.mode, ctx.query)
      if (invalid) {
        return yield* Effect.fail(
          new ApiVcsDiffQueryError({
            name: "VcsDiffQueryError",
            data: { message: invalid },
          }),
        )
      }
      const selection = vcsSelection(ctx.query)
      if (ctx.query.file) return yield* vcs.diffFile(ctx.query.mode, ctx.query.file, selection)
      return yield* vcs.diff(ctx.query.mode, {
        context: ctx.query.context,
        ...selection,
      })
    })

    const getVcsDiffSummary = Effect.fn("InstanceHttpApi.vcsDiffSummary")(function* (ctx: {
      query: VcsQuerySelection & { mode: Vcs.Mode; counts?: Vcs.SummaryCounts }
    }) {
      const invalid = validateVcsSelection(ctx.query.mode, ctx.query)
      if (invalid) {
        return yield* Effect.fail(
          new ApiVcsDiffQueryError({
            name: "VcsDiffQueryError",
            data: { message: invalid },
          }),
        )
      }
      return yield* vcs.diffSummary(ctx.query.mode, ctx.query.counts, vcsSelection(ctx.query))
    })

    const getVcsDiffRaw = Effect.fn("InstanceHttpApi.vcsDiffRaw")(function* () {
      return yield* vcs.diffRaw()
    })

    const applyVcs = Effect.fn("InstanceHttpApi.vcsApply")(function* (ctx: { payload: Vcs.ApplyInput }) {
      return yield* vcs.apply(ctx.payload).pipe(
        Effect.mapError(
          (error) =>
            new ApiVcsApplyError({
              name: "VcsApplyError",
              data: {
                message: error.message,
                reason: error.reason,
              },
            }),
        ),
      )
    })

    const getCommand = Effect.fn("InstanceHttpApi.command")(function* () {
      return yield* command.list()
    })

    const getAgent = Effect.fn("InstanceHttpApi.agent")(function* () {
      return yield* agent.list()
    })

    const getSkill = Effect.fn("InstanceHttpApi.skill")(function* () {
      return yield* skill.all()
    })

    const getSkillStatus = Effect.fn("InstanceHttpApi.skillStatus")(function* () {
      return yield* skill.statuses()
    })

    const updateSkill = Effect.fn("InstanceHttpApi.skillUpdate")(function* (ctx: {
      params: { name: string }
      payload: Skill.UpdateInput
    }) {
      return yield* skill
        .setEnabled(ctx.params.name, ctx.payload.scope, ctx.payload.enabled)
        .pipe(
          Effect.catchTag("Skill.NotFoundError", (error) =>
            Effect.fail(new SkillNotFoundError({ name: error.name, message: error.message })),
          ),
        )
    })

    const getLsp = Effect.fn("InstanceHttpApi.lsp")(function* () {
      return yield* lsp.status()
    })

    const getFormatter = Effect.fn("InstanceHttpApi.formatter")(function* () {
      return yield* format.status()
    })

    return handlers
      .handle("dispose", dispose)
      .handle("refreshConfig", refreshConfig)
      .handle("path", getPath)
      .handle("vcs", getVcs)
      .handle("vcsStatus", getVcsStatus)
      .handle("vcsCommits", getVcsCommits)
      .handle("vcsBranches", getVcsBranches)
      .handle("vcsDiff", getVcsDiff)
      .handle("vcsDiffSummary", getVcsDiffSummary)
      .handle("vcsDiffRaw", getVcsDiffRaw)
      .handle("vcsApply", applyVcs)
      .handle("command", getCommand)
      .handle("agent", getAgent)
      .handle("skill", getSkill)
      .handle("skillStatus", getSkillStatus)
      .handle("skillUpdate", updateSkill)
      .handle("lsp", getLsp)
      .handle("formatter", getFormatter)
  }),
)
