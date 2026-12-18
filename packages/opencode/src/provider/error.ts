import { APICallError } from "ai"
import { STATUS_CODES } from "http"
import { iife } from "@/util/iife"
import type { ProviderV2 } from "@opencode-ai/core/provider"
import { isContextOverflow } from "@opencode-ai/llm"
import { isRecord } from "@/util/record"

export class HeaderTimeoutError extends Error {
  public override readonly name = "ProviderHeaderTimeoutError"

  constructor(public readonly ms: number) {
    super(`Provider response headers timed out after ${ms}ms`)
  }
}

export class ResponseStreamError extends Error {
  public override readonly name = "ProviderResponseStreamError"

  constructor(message: string, options?: ErrorOptions) {
    super(message, options)
  }
}

function isOpenAiErrorRetryable(e: APICallError) {
  const status = e.statusCode
  if (!status) return e.isRetryable
  // openai sometimes returns 404 for models that are actually available
  return status === 404 || e.isRetryable
}

// Providers not reliably handled in this function:
// - z.ai: can accept overflow silently (needs token-count/context-window checks)
function message(providerID: ProviderV2.ID, e: APICallError) {
  return iife(() => {
    const msg = e.message
    if (msg === "") {
      if (e.responseBody) return e.responseBody
      if (e.statusCode) {
        const err = STATUS_CODES[e.statusCode]
        if (err) return err
      }
      return "Unknown error"
    }

    if (!e.responseBody || (e.statusCode && msg !== STATUS_CODES[e.statusCode])) {
      return msg
    }

    try {
      const body = JSON.parse(e.responseBody)
      // try to extract common error message fields
      const errMsg = body.message || body.error || body.error?.message
      if (errMsg && typeof errMsg === "string") {
        return `${msg}: ${errMsg}`
      }
    } catch {}

    // If responseBody is HTML (e.g. from a gateway or proxy error page),
    // provide a human-readable message instead of dumping raw markup
    if (/^\s*<!doctype|^\s*<html/i.test(e.responseBody)) {
      if (e.statusCode === 401) {
        return "Unauthorized: request was blocked by a gateway or proxy. Your authentication token may be missing or expired — try running `deveco auth login <your provider URL>` to re-authenticate."
      }
      if (e.statusCode === 403) {
        return "Forbidden: request was blocked by a gateway or proxy. You may not have permission to access this resource — check your account and provider settings."
      }
      return msg
    }

    return `${msg}: ${e.responseBody}`
  }).trim()
}

function json(input: unknown) {
  if (typeof input === "string") {
    try {
      const result = JSON.parse(input)
      if (result && typeof result === "object") return result
      return undefined
    } catch {
      return undefined
    }
  }
  if (typeof input === "object" && input !== null) {
    return input
  }
  return undefined
}

export type ParsedStreamError =
  | {
      type: "context_overflow"
      message: string
      responseBody: string
    }
  | {
      type: "api_error"
      message: string
      isRetryable: boolean
      responseBody: string
    }

type StreamErrorBody = { error?: { type?: unknown; code?: unknown; message?: unknown } }

export type CreditFailureKind =
  | "CreditInsufficient"
  | "CreditAccountNotFound"
  | "CreditAccountUnavailable"
  | "CreditServiceUnavailable"

export type CreditFailure = {
  kind: CreditFailureKind
  /** Whether retrying the same request can plausibly succeed. */
  retryable: boolean
  /**
   * Gateway-provided summary, when the gateway sent a usable message. Absent
   * otherwise: a consumer must then render its own localized copy instead of
   * falling back to a hardcoded English string.
   */
  userMessage?: string
}

// Cloud credit failures: the gateway type decides retryability, and `message` is
// the canonical fallback for API-error payloads that must carry a string. It is
// never a user-facing summary by itself — each client localizes its own copy.
// Every client (TUI, ACP, IntelliJ, memory) classifies through
// `creditFailure` instead of re-parsing `responseBody` on its own.
const CREDIT_FAILURES: Record<CreditFailureKind, { message: string; retryable: boolean }> = {
  CreditInsufficient: { message: "Credits exhausted", retryable: false },
  CreditAccountNotFound: { message: "AI credits are unavailable", retryable: false },
  CreditAccountUnavailable: { message: "AI credits are unavailable", retryable: false },
  CreditServiceUnavailable: { message: "AI credit service is unavailable", retryable: true },
}

const CREDIT_KINDS: readonly { kind: CreditFailureKind; pattern: RegExp }[] = Object.keys(CREDIT_FAILURES).map(
  (kind) => ({ kind: kind as CreditFailureKind, pattern: new RegExp(kind, "i") }),
)

// Gateway codes that mean "out of credits". `insufficient_credit` is the
// historical OpenAI-style code; `CreditExhausted` is what the DevEco gateway
// returns for the same condition.
const CREDIT_CODE_KINDS: Record<string, CreditFailureKind> = {
  insufficient_credit: "CreditInsufficient",
  CreditExhausted: "CreditInsufficient",
}

// Historical payloads only carried the marker in the message; the structured
// body was added later. Keep matching the marker so old sessions and logs
// still classify, but never expose the raw text.
const CREDIT_MARKER =
  /CreditInsufficient|CreditAccountNotFound|CreditAccountUnavailable|CreditServiceUnavailable|insufficient_credit|credits?[_\s-]?exhausted/i

/** Gateway text is shown only when it reads as prose; raw JSON and stack traces must never reach a user. */
function humanMessage(value: unknown) {
  if (typeof value !== "string") return undefined
  const message = value.trim()
  if (!message || message.startsWith("{") || message.startsWith("[")) return undefined
  if (/\n\s+at\s/.test(message)) return undefined
  return message
}

function creditFailureOf(kind: CreditFailureKind, message: unknown): CreditFailure {
  const userMessage = humanMessage(message)
  // Only a gateway-provided message becomes `userMessage`. Without one the caller
  // must fall back to its own localized copy, so leaving it undefined is the
  // contract, not an omission.
  return {
    kind,
    retryable: CREDIT_FAILURES[kind].retryable,
    ...(userMessage === undefined ? {} : { userMessage }),
  }
}

/**
 * Resolves a gateway `type`/`code`/`_tag` token to a credit kind. The lookup
 * must be guarded by `Object.hasOwn`: the tables are plain objects, so an
 * unguarded read would resolve inherited keys (`toString`, `__proto__`,
 * `constructor`) to functions/objects instead of failing the classification.
 */
function creditKind(value: unknown): CreditFailureKind | undefined {
  if (typeof value !== "string") return undefined
  if (Object.hasOwn(CREDIT_FAILURES, value)) return value as CreditFailureKind
  return Object.hasOwn(CREDIT_CODE_KINDS, value) ? CREDIT_CODE_KINDS[value] : undefined
}

function structuredBodyFailure(body: unknown): CreditFailure | undefined {
  if (!isRecord(body)) return undefined
  const error = isRecord(body.error) ? body.error : body
  // `_tag` is the Effect/V2 tagged-error discriminator some callers pass instead
  // of the gateway's `error.type`.
  const kind = creditKind(error.type) ?? creditKind(error._tag) ?? creditKind(error.code)
  if (!kind) return undefined
  return creditFailureOf(kind, error.message)
}

function textCreditFailure(message: string): CreditFailure {
  const kind = CREDIT_KINDS.find((candidate) => candidate.pattern.test(message))?.kind ?? "CreditInsufficient"
  return { kind, retryable: CREDIT_FAILURES[kind].retryable }
}

/**
 * Structured-only credit classification: only the payload decides
 * (`responseBody.error.type` / `error.code` / a tagged `_tag` body). Plain
 * message markers are deliberately ignored here — a third-party quota error can
 * mention credits without being a DevEco credit failure, so only callers that
 * apply their own provider gate may use `creditFailure`'s marker fallback.
 */
export function structuredCreditFailure(input: unknown): CreditFailure | undefined {
  const envelope = isRecord(input) ? input : undefined
  const data = envelope && isRecord(envelope.data) ? envelope.data : undefined
  return [data?.responseBody, envelope?.responseBody, data, input]
    .map((value) => structuredBodyFailure(json(value)))
    .find((credit) => credit !== undefined)
}

/**
 * Normalized credit classification shared by every user-facing client.
 *
 * Accepts the SDK error envelope (`{ data: { message, responseBody } }`), its
 * `data` object, a parsed gateway body, or a raw `responseBody`/message
 * string. Structured fields win over the historical text marker; a missing or
 * non-JSON body never throws, it only falls back to the marker.
 */
export function creditFailure(input: unknown): CreditFailure | undefined {
  const structured = structuredCreditFailure(input)
  if (structured) return structured

  // Only user-visible messages take the marker path: a gateway body's prose can
  // mention credits (third-party quota) without being a DevEco credit failure.
  const envelope = isRecord(input) ? input : undefined
  const data = envelope && isRecord(envelope.data) ? envelope.data : undefined
  const message = [
    typeof input === "string" ? input : undefined,
    data?.message,
    input instanceof Error ? input.message : undefined,
  ].find((value) => typeof value === "string" && CREDIT_MARKER.test(value))
  return typeof message === "string" ? textCreditFailure(message) : undefined
}

function creditStreamError(body: StreamErrorBody, responseBody: string): ParsedStreamError | undefined {
  const credit = structuredCreditFailure(body)
  if (!credit) return undefined
  return {
    type: "api_error",
    message: credit.userMessage ?? CREDIT_FAILURES[credit.kind].message,
    isRetryable: credit.retryable,
    responseBody,
  }
}

// Gateway error codes whose only variation is the message and the retry flag.
// `fromBody` keeps the upstream message when the gateway sends one, which is
// what the two passthrough cases (invalid_prompt, server errors) relied on.
// Credit codes (`insufficient_credit`, `CreditExhausted`) are intentionally
// absent: `creditStreamError` classifies them before this table is consulted.
const CODE_MESSAGES: Record<string, { type: "context_overflow" | "api_error"; message: string; isRetryable?: boolean; fromBody?: boolean }> = {
  context_length_exceeded: { type: "context_overflow", message: "Input exceeds context window of this model" },
  insufficient_quota: { type: "api_error", message: "Quota exceeded. Check your plan and billing details.", isRetryable: false },
  usage_not_included: {
    type: "api_error",
    message: "To use Codex with your ChatGPT plan, upgrade to Plus: https://chatgpt.com/explore/plus.",
    isRetryable: false,
  },
  invalid_prompt: { type: "api_error", message: "Invalid prompt.", isRetryable: false, fromBody: true },
  server_is_overloaded: { type: "api_error", message: "Server error.", isRetryable: true, fromBody: true },
  server_error: { type: "api_error", message: "Server error.", isRetryable: true, fromBody: true },
}

// The DevEco gateway reports context overflow as an SSE error whose `type` is
// `OverLimitRequestBody` and whose `code` is "400", so `CODE_MESSAGES` (keyed by
// code) never matches. Match the type directly here; the localized text shapes
// are handled by `textOverflowStreamError` once the known codes miss.
function overflowStreamError(body: StreamErrorBody, responseBody: string): ParsedStreamError | undefined {
  if (body.error?.type !== "OverLimitRequestBody") return undefined
  const message = typeof body.error?.message === "string" ? body.error.message : ""
  return { type: "context_overflow", message: message || "Input exceeds context window of this model", responseBody }
}

// Gateways that drop the type still emit the localized limit text, and the
// original English detail may only survive in the body. Runs after the known
// codes so an echoed message cannot hijack an unrelated error.
function textOverflowStreamError(body: StreamErrorBody, responseBody: string): ParsedStreamError | undefined {
  const message = typeof body.error?.message === "string" ? body.error.message : ""
  if (!isContextOverflow(message) && !isContextOverflow(responseBody)) return undefined
  return { type: "context_overflow", message: message || "Input exceeds context window of this model", responseBody }
}

function codeStreamError(code: unknown, body: StreamErrorBody, responseBody: string): ParsedStreamError | undefined {
  // Guarded like the credit tables: `{"error":{"code":"constructor"}}` must not
  // resolve an inherited key and produce a preset with `message: undefined`.
  const preset = typeof code === "string" && Object.hasOwn(CODE_MESSAGES, code) ? CODE_MESSAGES[code] : undefined
  if (!preset) return undefined
  const upstream = preset.fromBody && typeof body.error?.message === "string" ? body.error.message : undefined
  if (preset.type === "context_overflow") return { type: "context_overflow", message: preset.message, responseBody }
  return {
    type: "api_error",
    message: upstream ?? preset.message,
    isRetryable: preset.isRetryable ?? false,
    responseBody,
  }
}

export function parseStreamError(input: unknown): ParsedStreamError | undefined {
  const raw = json(input)
  if (!raw) {
    if (typeof input === "string" && isContextOverflow(input)) {
      return { type: "context_overflow", message: input, responseBody: input }
    }
    return
  }
  const body = typeof raw?.message === "string" ? (json(raw.message) ?? raw) : raw
  if (!body) return

  const responseBody = JSON.stringify(body)
  if (body.type !== "error") return
  const overflow = overflowStreamError(body, responseBody)
  if (overflow) return overflow
  const credit = creditStreamError(body, responseBody)
  if (credit) return credit
  const coded = codeStreamError(body.error?.code, body, responseBody)
  if (coded) return coded

  return textOverflowStreamError(body, responseBody)
}

export type ParsedAPICallError =
  | {
      type: "context_overflow"
      message: string
      responseBody?: string
    }
  | {
      type: "api_error"
      message: string
      statusCode?: number
      isRetryable: boolean
      responseHeaders?: Record<string, string>
      responseBody?: string
      metadata?: Record<string, string>
    }

export function parseAPICallError(input: { providerID: ProviderV2.ID; error: APICallError }): ParsedAPICallError {
  const m = message(input.providerID, input.error)
  const body = json(input.error.responseBody)
  if (
    isContextOverflow(m) ||
    input.error.statusCode === 413 ||
    body?.error?.code === "context_length_exceeded" ||
    body?.error?.type === "OverLimitRequestBody" ||
    isContextOverflow(input.error.responseBody ?? "")
  ) {
    return {
      type: "context_overflow",
      message: m,
      responseBody: input.error.responseBody,
    }
  }

  const metadata = input.error.url ? { url: input.error.url } : undefined
  const credit = structuredCreditFailure(body)
  if (credit) {
    return {
      type: "api_error",
      message: credit.userMessage ?? CREDIT_FAILURES[credit.kind].message,
      isRetryable: credit.retryable,
      statusCode: input.error.statusCode,
      responseHeaders: input.error.responseHeaders,
      responseBody: input.error.responseBody,
      metadata,
    }
  }
  return {
    type: "api_error",
    message: m,
    statusCode: input.error.statusCode,
    isRetryable: input.providerID.startsWith("openai") ? isOpenAiErrorRetryable(input.error) : input.error.isRetryable,
    responseHeaders: input.error.responseHeaders,
    responseBody: input.error.responseBody,
    metadata,
  }
}

export * as ProviderError from "./error"
