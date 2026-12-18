import type { DevEcoExtensions } from "../deveco-extensions"
import { isRecord } from "./record"

/** Only the built-in model routes through the built-in credit gateway. */
const DEVECO_PROVIDER_ID = "deveco"

/**
 * Server-shaped errors carry their text on `data.message`; this outranks a
 * wrapper's own message because the backend text is what the user should read.
 */
export function sessionErrorMessage(error: unknown) {
  if (
    typeof error === "object" &&
    error !== null &&
    "data" in error &&
    typeof error.data === "object" &&
    error.data !== null &&
    "message" in error.data &&
    typeof error.data.message === "string"
  ) {
    return error.data.message
  }
  return error instanceof Error ? error.message : String(error)
}

/**
 * A failure from a product-internal background task (memory extraction,
 * consolidation) is published on the same `session.error` event as a user
 * turn. Its message is diagnostics, so it never reaches a user-facing channel.
 * The flag is absent on events from backends that predate it; absence means
 * "user turn".
 */
export function isInternalSessionError(properties: unknown): boolean {
  return isRecord(properties) && properties.internal === true
}

/** Frozen backend contract: a `promptAsync` admission failure carries this ref. */
export const ASYNC_PROMPT_FAILURE_REF = "prompt_async_failed"

/** Copy the TUI renders instead of that error's English fallback message. */
export const ASYNC_PROMPT_FAILURE_KEY = "session.error_request_failed"

/**
 * True for the `promptAsync` admission failure. The backend publishes an
 * `UnknownError` whose message is the English fallback kept for older clients,
 * so clients localize by this ref instead of comparing that message.
 */
export function isAsyncPromptFailure(error: unknown): boolean {
  return (
    isRecord(error) &&
    error.name === "UnknownError" &&
    isRecord(error.data) &&
    error.data.ref === ASYNC_PROMPT_FAILURE_REF
  )
}

export type CreditExhaustion = {
  /** The gateway's own user-facing text, when the error carries one. */
  cloudMessage?: string
}

/**
 * The credit-exhaustion display for an assistant error, or undefined when the
 * error is not a built-in credit failure.
 *
 * The structured gateway body is decisive on its own: the DevEco extension owns
 * the credit type list, so the TUI never parses `responseBody` itself, and the
 * result must not depend on the caller's provider id. That id can lag behind the
 * event (the failing assistant message may not be synced yet) or be stale after
 * a mid-session model switch; gating here would push a real credit failure into
 * the generic raw-text toast.
 *
 * `providerID` only enables the historical text-marker fallback kept for
 * messages persisted before `responseBody` existed: that marker is loose enough
 * to match a third-party quota error, so it requires a known gateway provider.
 *
 * The extension contract is a parameter rather than a module-global read, so the
 * classification always uses the same registry the caller used for its decision.
 */
export function creditExhaustion(input: {
  error: unknown
  providerID?: string
  extensions: DevEcoExtensions
}): CreditExhaustion | undefined {
  const data = isRecord(input.error) && isRecord(input.error.data) ? input.error.data : undefined
  const probe = {
    data: {
      message: data?.message,
      responseBody: typeof data?.responseBody === "string" ? data.responseBody : undefined,
    },
  }
  const cloudMessage = input.extensions.creditErrorMessage?.(probe)
  if (cloudMessage) return { cloudMessage }
  // A structured credit failure without a usable gateway message still renders the
  // localized card. This check must stay above the provider gate: the structured
  // classification is decisive by itself, and the gate below only protects the
  // loose historical text marker.
  if (input.extensions.creditFailure?.(probe)) return {}
  if (input.providerID !== DEVECO_PROVIDER_ID) return undefined
  const message = data?.message
  return typeof message === "string" && input.extensions.isCreditExhaustedError?.(message) ? {} : undefined
}

export type SessionErrorDecision =
  | { kind: "ignore"; reason: "internal" | "aborted" }
  | { kind: "agreement" }
  | { kind: "realname" }
  | { kind: "credit" }
  | { kind: "asyncPromptFailure" }
  | { kind: "toast"; message: string }

/**
 * Decides how one `session.error` event is presented. Every consumer follows this
 * decision, so the global toast, the OS notification and the inline card cannot
 * disagree about which errors are credit failures.
 */
export function decideSessionError(input: {
  error: unknown
  internal: boolean
  providerID?: string
  extensions: DevEcoExtensions
}): SessionErrorDecision {
  if (input.internal) return { kind: "ignore", reason: "internal" }
  if (isRecord(input.error) && input.error.name === "MessageAbortedError") {
    return { kind: "ignore", reason: "aborted" }
  }
  const message = sessionErrorMessage(input.error)
  if (input.extensions.agreementReviewDialog && input.extensions.isAgreementReviewError?.(message)) {
    return { kind: "agreement" }
  }
  if (input.extensions.realNameDialog && input.extensions.isRealNameError?.(message)) {
    return { kind: "realname" }
  }
  // Credit failures already render their own inline card in the conversation,
  // so the generic toast would only repeat the same text a second time.
  if (creditExhaustion({ error: input.error, providerID: input.providerID, extensions: input.extensions })) {
    return { kind: "credit" }
  }
  // The admission failure's message is the backend's English fallback, so the
  // client renders its own localized copy instead of that text.
  if (isAsyncPromptFailure(input.error)) return { kind: "asyncPromptFailure" }
  return { kind: "toast", message }
}
