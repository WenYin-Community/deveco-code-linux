export type GoalInfo = {
  objective: string
  status: "active" | "paused" | "complete"
  createdAt: number
  updatedAt: number
  sourceMessageID: string | null
  reason: string | null
}

export function goalFromMetadata(metadata: Record<string, unknown> | undefined): GoalInfo | null {
  const goal = metadata?.deveco_goal
  if (!goal || typeof goal !== "object") return null
  if (!("objective" in goal) || typeof goal.objective !== "string") return null
  if (!("status" in goal) || !["active", "paused", "complete"].includes(String(goal.status))) return null
  if (!("createdAt" in goal) || typeof goal.createdAt !== "number") return null
  if (!("updatedAt" in goal) || typeof goal.updatedAt !== "number") return null
  if (!("sourceMessageID" in goal) || (goal.sourceMessageID !== null && typeof goal.sourceMessageID !== "string"))
    return null
  if (!("reason" in goal) || (goal.reason !== null && typeof goal.reason !== "string")) return null
  return goal as GoalInfo
}
