import type { DevEcoExtensions } from "../../src/deveco-extensions"
import { isRecord } from "../../src/util/record"

// Mirrors packages/opencode/src/provider/error.ts + cli/deveco-ui/register.ts.
//
// - `creditFailure` (the TUI extension) is `ProviderError.structuredCreditFailure`: only
//   the payload's type/_tag/code decides, never the message marker. `creditExhaustion`
//   checks it before its provider gate, so a marker fallback here would make that gate
//   dead code for third-party quota errors.
// - `creditErrorMessage` is `ProviderError.creditFailure(...).userMessage`: structured
//   first, and only a gateway-provided prose message becomes user-facing copy.
// - `isCreditExhaustedError` is `ProviderError.creditFailure(message) !== undefined`,
//   i.e. the historical text marker still classifies pre-responseBody failures.

// Sync point: `CREDIT_FAILURES` + `CREDIT_CODE_KINDS` in
// packages/opencode/src/provider/error.ts. The retry flag is part of that table.
const RETRYABLE_BY_KIND: Record<string, boolean> = {
  CreditInsufficient: false,
  CreditAccountNotFound: false,
  CreditAccountUnavailable: false,
  CreditServiceUnavailable: true,
}

const KIND_BY_TOKEN: Record<string, string> = {
  CreditInsufficient: "CreditInsufficient",
  // Gateway type alias for the same condition (CREDIT_CODE_KINDS in provider/error.ts).
  CreditExhausted: "CreditInsufficient",
  CreditAccountNotFound: "CreditAccountNotFound",
  CreditAccountUnavailable: "CreditAccountUnavailable",
  CreditServiceUnavailable: "CreditServiceUnavailable",
  // Historical OpenAI-style code for the same condition.
  insufficient_credit: "CreditInsufficient",
}

const CREDIT_MARKER =
  /CreditInsufficient|CreditAccountNotFound|CreditAccountUnavailable|CreditServiceUnavailable|insufficient_credit|credits?[_\s-]?exhausted/i

type CreditProbe = { data?: { message?: unknown; responseBody?: unknown } }

function kindOf(token: unknown): string | undefined {
  // Guarded like production: the table is a plain object, so inherited keys must not match.
  return typeof token === "string" && Object.hasOwn(KIND_BY_TOKEN, token) ? KIND_BY_TOKEN[token] : undefined
}

function parseBody(responseBody: unknown): unknown {
  if (typeof responseBody !== "string") return undefined
  try {
    return JSON.parse(responseBody)
  } catch {
    return undefined
  }
}

/**
 * Sync point: `humanMessage` in packages/opencode/src/provider/error.ts.
 *
 * Gateway text is shown only when it reads as prose; raw JSON and stack traces must
 * never reach a user. Kept byte-for-byte equivalent to production so the tests cover
 * the real rule instead of a laxer one.
 */
function humanMessage(value: unknown): string | undefined {
  if (typeof value !== "string") return undefined
  const message = value.trim()
  if (!message || message.startsWith("{") || message.startsWith("[")) return undefined
  if (/\n\s+at\s/.test(message)) return undefined
  return message
}

/** `structuredCreditFailure`: the payload decides; no message-marker fallback. */
export function structuredCredit(error: CreditProbe) {
  const body = parseBody(error.data?.responseBody)
  if (!isRecord(body)) return undefined
  const inner = isRecord(body.error) ? body.error : body
  const kind = kindOf(inner.type) ?? kindOf(inner._tag) ?? kindOf(inner.code)
  if (!kind) return undefined
  return {
    kind,
    retryable: RETRYABLE_BY_KIND[kind] ?? false,
    // Only gateway prose becomes user-facing copy; without one the caller localizes.
    message: humanMessage(inner.message),
  }
}

/** The extension contract the TUI sees from `registerDevEcoTuiExtensions`. */
export const creditExtensions: DevEcoExtensions = {
  isCreditExhaustedError: (message) => CREDIT_MARKER.test(message),
  creditErrorMessage: (error) => structuredCredit(error)?.message,
  creditFailure: (error) => {
    const credit = structuredCredit(error)
    return credit ? { kind: credit.kind, retryable: credit.retryable } : undefined
  },
  agreementReviewDialog: () => undefined as never,
  isAgreementReviewError: (message) => message.includes("agreement"),
  realNameDialog: () => undefined as never,
  isRealNameError: (message) => message.includes("real-name"),
}
