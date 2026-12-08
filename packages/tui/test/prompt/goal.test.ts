import { describe, expect, test } from "bun:test"
import { goalFromMetadata } from "../../src/prompt/goal"

describe("goal metadata", () => {
  const goal = {
    objective: "finish goal mode",
    status: "active" as const,
    createdAt: 1_000,
    updatedAt: 1_000,
    sourceMessageID: "msg_test",
    reason: null,
  }

  test("reads goal state from session metadata", () => {
    expect(goalFromMetadata({ deveco_goal: goal })).toEqual(goal)
    expect(goalFromMetadata({ deveco_goal: { status: "active" } })).toBeNull()
  })
})
