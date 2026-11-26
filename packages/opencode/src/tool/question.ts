import { Effect, Schema } from "effect"
import * as Tool from "./tool"
import { Question } from "../question"
import DESCRIPTION from "./question.txt"

// Models occasionally place `timeout_minutes` inside a questions element
// instead of at the top level of the tool arguments. Accept it there as a
// fallback so the timeout still applies; the nested field is stripped before
// handing the questions off to the question service.
const NestedTimeout = Schema.Struct({
  ...Question.Prompt.fields,
  timeout_minutes: Schema.optional(Schema.Number).annotate({
    description: "Deprecated: pass timeout_minutes at the top level of the tool arguments, not inside a question.",
  }),
})

export const Parameters = Schema.Struct({
  questions: Schema.mutable(Schema.Array(NestedTimeout)).annotate({ description: "Questions to ask" }),
  timeout_minutes: Schema.optional(Schema.Number).annotate({
    description:
      "Minutes to wait for an answer before auto-continuing (omit to wait indefinitely). On timeout the tool reports that no answer was received — continue with the default course of action described in your instructions instead of asking again.",
  }),
})

type Metadata = {
  answers: ReadonlyArray<Question.Answer>
}

export const QuestionTool = Tool.define<typeof Parameters, Metadata, Question.Service>(
  "question",
  Effect.gen(function* () {
    const question = yield* Question.Service

    return {
      description: DESCRIPTION,
      parameters: Parameters,
      execute: (params: Schema.Schema.Type<typeof Parameters>, ctx: Tool.Context<Metadata>) =>
        Effect.gen(function* () {
          const nested = params.questions.map((q) => q.timeout_minutes).find((v) => v !== undefined)
          const timeoutMinutes = params.timeout_minutes ?? nested

          const answers = yield* question
            .ask({
              sessionID: ctx.sessionID,
              questions: params.questions.map(({ timeout_minutes: _, ...rest }) => rest),
              tool: ctx.callID ? { messageID: ctx.messageID, callID: ctx.callID } : undefined,
              timeoutMs: timeoutMinutes === undefined ? undefined : timeoutMinutes * 60_000,
            })
            .pipe(
              Effect.catchTag("QuestionTimeoutError", (error) => Effect.succeed(error)),
            )

          if (answers instanceof Question.TimeoutError) {
            return {
              title: `No answer within ${timeoutMinutes} minutes`,
              output: `The user did not respond within ${timeoutMinutes} minutes. Proceed with the default course of action described in your instructions — do not wait for confirmation and do not ask again.`,
              metadata: {
                answers: [],
              },
            }
          }

          const formatted = params.questions
            .map((q, i) => `"${q.question}"="${answers[i]?.length ? answers[i].join(", ") : "Unanswered"}"`)
            .join(", ")

          return {
            title: `Asked ${params.questions.length} question${params.questions.length > 1 ? "s" : ""}`,
            output: `User has answered your questions: ${formatted}. You can now continue with the user's answers in mind.`,
            metadata: {
              answers,
            },
          }
        }).pipe(Effect.orDie),
    }
  }),
)
