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

// A toast activation is the only path from an OS-provided string to a server
// write, so the mapping is pure and validated here rather than in the renderer.
// The shim only emits once/always/reject; anything else is a forged activation,
// not a user action.
export function planToastActivation(activation: ToastActivation, context: ToastContext): ToastIntent {
  const sessionID = activation.sessionId
  if (!sessionID) return { kind: "ignore", reason: "no-session" }
  const directory = context.session?.directory ?? context.directory
  // Use the session's own workspace when it is known; the currently viewed
  // workspace is only a fallback for activations that cannot resolve a session.
  // A main-workspace session legitimately has no workspace, so it must not
  // inherit the viewed one.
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
