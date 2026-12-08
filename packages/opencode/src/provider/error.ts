import { APICallError } from "ai"
import { STATUS_CODES } from "http"
import { iife } from "@/util/iife"
import type { ProviderV2 } from "@opencode-ai/core/provider"
import { isContextOverflow } from "@opencode-ai/llm"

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

const CREDIT_STREAM_ERRORS: Record<string, { message: string; isRetryable: boolean }> = {
  CreditInsufficient: { message: "Credits exhausted", isRetryable: false },
  CreditAccountNotFound: { message: "AI credits are unavailable", isRetryable: false },
  CreditAccountUnavailable: { message: "AI credits are unavailable", isRetryable: false },
  CreditServiceUnavailable: { message: "AI credit service is unavailable", isRetryable: true },
}

function creditStreamError(body: StreamErrorBody): ParsedStreamError | undefined {
  const type = body.error?.type
  const preset = typeof type === "string" ? CREDIT_STREAM_ERRORS[type] : undefined
  if (!preset) return undefined
  return {
    type: "api_error",
    message: typeof body.error?.message === "string" ? body.error.message : preset.message,
    isRetryable: preset.isRetryable,
    responseBody: JSON.stringify(body),
  }
}

// Gateway error codes whose only variation is the message and the retry flag.
// `fromBody` keeps the upstream message when the gateway sends one, which is
// what the two passthrough cases (invalid_prompt, server errors) relied on.
const CODE_MESSAGES: Record<string, { type: "context_overflow" | "api_error"; message: string; isRetryable?: boolean; fromBody?: boolean }> = {
  context_length_exceeded: { type: "context_overflow", message: "Input exceeds context window of this model" },
  insufficient_quota: { type: "api_error", message: "Quota exceeded. Check your plan and billing details.", isRetryable: false },
  insufficient_credit: { type: "api_error", message: "Credits exhausted", isRetryable: false, fromBody: true },
  CreditExhausted: { type: "api_error", message: "Credits exhausted", isRetryable: false, fromBody: true },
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
  const preset = typeof code === "string" ? CODE_MESSAGES[code] : undefined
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
  const credit = creditStreamError(body)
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
  const creditType = body?.error?.type
  const creditPreset = typeof creditType === "string" ? CREDIT_API_ERRORS[creditType] : undefined
  if (creditPreset) {
    return {
      type: "api_error",
      message: typeof body?.error?.message === "string" ? body.error.message : creditPreset.message,
      isRetryable: creditPreset.isRetryable,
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

/** Cloud credit failures: the gateway type decides retryability, the body message is kept when present. */
const CREDIT_API_ERRORS: Record<string, { message: string; isRetryable: boolean }> = {
  CreditServiceUnavailable: { message: "AI credit service is unavailable", isRetryable: true },
  CreditInsufficient: { message: "Credits exhausted", isRetryable: false },
  CreditAccountNotFound: { message: "AI credits are unavailable", isRetryable: false },
  CreditAccountUnavailable: { message: "AI credits are unavailable", isRetryable: false },
}

export * as ProviderError from "./error"
