import type { ToastActivation } from "./notify-shim"

export type ToastSession = {
  parentID?: string
  directory?: string
  workspaceID?: string
}

export type ToastIntent =
  | { kind: "navigate"; sessionID: string }
  | {
      kind: "answer"
      sessionID: string
      requestId: string
      optionId: "once" | "always" | "reject"
      directory: string | undefined
      workspace: string | undefined
    }
  | { kind: "ignore"; reason: "no-session" | "incomplete-answer" | "unknown-option" }

type ToastContext = {
  session: ToastSession | undefined
  directory: string | undefined
  workspace: string | undefined
}

// Validate OS activation arguments before submitting a permission reply.
export function planToastActivation(activation: ToastActivation, context: ToastContext): ToastIntent {
  const sessionID = activation.sessionId
  if (!sessionID) return { kind: "ignore", reason: "no-session" }
  const directory = context.session?.directory ?? context.directory
  // A known session without a workspace ID belongs to the main workspace.
  // Only fall back to the viewed workspace when the session is unknown.
  const workspace = context.session ? context.session.workspaceID : context.workspace
  if (activation.kind === "open") {
    // The parent session renders the pending permission and question panels.
    const parent = activation.requestId && context.session?.parentID
    return { kind: "navigate", sessionID: parent || sessionID }
  }
  const optionId = activation.optionId
  if (!activation.requestId || !optionId) return { kind: "ignore", reason: "incomplete-answer" }
  if (optionId !== "once" && optionId !== "always" && optionId !== "reject") {
    return { kind: "ignore", reason: "unknown-option" }
  }
  return {
    kind: "answer",
    sessionID,
    requestId: activation.requestId,
    optionId,
    directory,
    workspace,
  }
}
