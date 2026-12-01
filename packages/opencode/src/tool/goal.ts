import { Effect, Schema } from "effect"
import { SessionGoal } from "@/session/goal"
import * as Tool from "./tool"

export const Parameters = Schema.Struct({
  status: Schema.Literals(["active", "complete", "paused", "cleared"]).annotate({
    description:
      "active resumes a paused goal the user asked to continue; complete finishes an achieved goal; paused stops after a model-side failure; cleared discards a goal the user no longer wants.",
  }),
  reason: Schema.optional(Schema.String).annotate({
    description: "Concise completion evidence or the model-side failure that requires pausing.",
  }),
})

type Metadata = {
  goal: SessionGoal.Info | null
}

export const UpdateGoalTool = Tool.define<typeof Parameters, Metadata, SessionGoal.Service>(
  "update_goal",
  Effect.gen(function* () {
    const goals = yield* SessionGoal.Service

    const resume = Effect.fnUntraced(function* (ctx: Tool.Context<Metadata>, current: SessionGoal.Info) {
      const refused = (output: string) => ({ title: "Goal not resumed", output, metadata: { goal: current } })
      if (current.owner) return refused("A loop subagent is resumed by its parent through the task tool.")
      if (current.status === "active")
        return { title: "Goal already active", output: "The goal is already active.", metadata: { goal: current } }
      if (current.status === "complete")
        return refused("The goal is already complete. Start a new goal with the loop command to continue.")
      const goal = yield* goals.resumeFrom(ctx.sessionID, ctx.messageID)
      if (goal?.status !== "active") return refused("The goal could not be resumed.")
      return {
        title: "Goal resumed",
        output: SessionGoal.continuationPrompt(goal, yield* goals.interrupted(ctx.sessionID)),
        metadata: { goal },
      }
    })

    const clear = Effect.fnUntraced(function* (ctx: Tool.Context<Metadata>, current: SessionGoal.Info) {
      const refused = (output: string) => ({ title: "Goal not cleared", output, metadata: { goal: current } })
      // Its parent reads the loop's outcome from the goal, so a loop subagent reports it instead.
      if (current.owner) return refused("A loop subagent cannot clear its goal; report complete or paused instead.")
      // An active goal guards against a stale turn clearing the goal that replaced it.
      if (current.status === "active" && !(yield* goals.canUpdateFrom(ctx.sessionID, ctx.messageID)))
        return refused("The goal was replaced after this turn began. Continue from the latest injected objective.")
      yield* goals.clear(ctx.sessionID)
      return {
        title: "Goal cleared",
        output: "The goal was discarded. Do not continue working toward it.",
        metadata: { goal: null },
      }
    })

    return {
      description:
        'Update the goal status. Use "active" only when the user explicitly asks to continue a paused goal. Use "complete" only when the full objective is achieved and verified. Use "paused" only when a model-side failure prevents safe continuation. Use "cleared" only when the user explicitly says they no longer want the goal. Starting or replacing a goal is controlled by the user through loop commands, and the user stops a goal by interrupting the session.',
      parameters: Parameters,
      execute: (params: Schema.Schema.Type<typeof Parameters>, ctx: Tool.Context<Metadata>) =>
        Effect.gen(function* () {
          const current = yield* goals.get(ctx.sessionID)
          if (!current) {
            return {
              title: "No active goal",
              output: "No goal exists for this session.",
              metadata: { goal: null },
            }
          }
          // A paused goal has no usage window yet, so resuming cannot be checked by canUpdateFrom.
          if (params.status === "active") return yield* resume(ctx, current)
          // A paused or completed goal can be discarded from any later turn.
          if (params.status === "cleared") return yield* clear(ctx, current)
          if (!(yield* goals.canUpdateFrom(ctx.sessionID, ctx.messageID))) {
            return {
              title: "Goal changed",
              output: "The goal was replaced after this turn began. Continue from the latest injected objective.",
              metadata: { goal: current },
            }
          }
          const goal =
            params.status === "complete"
              ? yield* goals.complete(ctx.sessionID, params.reason)
              : yield* goals.pause(ctx.sessionID, params.reason)
          return {
            title: params.status === "complete" ? "Goal complete" : "Goal paused",
            output: JSON.stringify({ goal }, null, 2),
            metadata: { goal },
          }
        }),
    } satisfies Tool.DefWithoutID<typeof Parameters, Metadata>
  }),
)
