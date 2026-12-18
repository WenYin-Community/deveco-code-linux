import { afterAll, expect, test } from "bun:test"
import { changeLanguage, translate } from "../../src/i18n"
import {
  ASYNC_PROMPT_FAILURE_KEY,
  creditExhaustion,
  decideSessionError,
  isAsyncPromptFailure,
  isInternalSessionError,
} from "../../src/util/session-error"
import { creditExtensions } from "../fixture/credit-extensions"

// The promptAsync admission failure's message is the backend English fallback.
const ASYNC_FAILURE_MESSAGE = "Request failed. Check the logs for details."

// i18next is a module singleton shared with the other test files in this process;
// put the default language back after the localization assertions.
afterAll(async () => {
  await changeLanguage("en")
})

test("an internal background failure never reaches a user-facing channel", () => {
  // Memory extraction / consolidation fails while the user is not looking.
  const decision = decideSessionError({
    error: { name: "APIError", data: { message: "your account balance is exhausted" } },
    internal: true,
    providerID: "deveco",
    extensions: creditExtensions,
  })

  // Only a log line comes out of it: the raw cloud text is diagnostics, not an actionable user message.
  expect(decision).toEqual({ kind: "ignore", reason: "internal" })
})

test("a type-only CreditExhausted payload is a credit failure through the gateway alias", () => {
  // The gateway names this failure with the raw `CreditExhausted` type and no `code`;
  // production maps it to CreditInsufficient (provider/error.ts CREDIT_CODE_KINDS), so
  // the IDE and the TUI cannot disagree about the same payload.
  const error = {
    name: "APIError",
    data: {
      message: "upstream failure",
      isRetryable: false,
      responseBody: JSON.stringify({ type: "error", error: { type: "CreditExhausted" } }),
    },
  }

  // No user-readable gateway copy: the structured kind alone must keep the error out of
  // the raw-text toast and put it on the localized card.
  expect(creditExhaustion({ error, providerID: "deveco", extensions: creditExtensions })).toEqual({})
  expect(decideSessionError({ error, internal: false, providerID: "deveco", extensions: creditExtensions })).toEqual({
    kind: "credit",
  })
})

test("the same failure on a user turn still shows the toast", () => {
  const decision = decideSessionError({
    error: { name: "APIError", data: { message: "your account balance is exhausted" } },
    internal: false,
    providerID: "deveco",
    extensions: creditExtensions,
  })

  expect(decision).toEqual({ kind: "toast", message: "your account balance is exhausted" })
})

test("a structured credit failure is left to its inline card", () => {
  const decision = decideSessionError({
    error: {
      name: "APIError",
      data: {
        message: "积分不足",
        responseBody: JSON.stringify({ type: "error", error: { type: "CreditInsufficient" } }),
      },
    },
    internal: false,
    providerID: "deveco",
    extensions: creditExtensions,
  })

  expect(decision).toEqual({ kind: "credit" })
})

test("a structured credit type is decisive even when the caller names a third-party provider", () => {
  // The gateway copy comes from the payload's own `error.message`, not from the SDK
  // envelope's `data.message` (mirrors ProviderError.structuredCreditFailure).
  const error = {
    name: "APIError",
    data: {
      message: "积分不足",
      responseBody: JSON.stringify({ type: "error", error: { type: "CreditExhausted", message: "积分不足" } }),
    },
  }

  // The gateway body alone identifies the failure, so a provider id that lags the
  // event (the assistant message may not be synced yet) must not push it into the
  // raw-text toast.
  expect(creditExhaustion({ error, providerID: "third-party", extensions: creditExtensions })).toEqual({
    cloudMessage: "积分不足",
  })
  expect(creditExhaustion({ error, extensions: creditExtensions })).toEqual({ cloudMessage: "积分不足" })
  expect(
    decideSessionError({ error, internal: false, providerID: "third-party", extensions: creditExtensions }),
  ).toEqual({ kind: "credit" })
})

test("a gateway message that is not prose never becomes card copy", () => {
  // Sync point with `humanMessage` in packages/opencode/src/provider/error.ts: stack
  // traces and raw JSON/array bodies are diagnostics, so the card localizes instead.
  for (const message of ["[gateway] raw body", "boom\n    at x.y(Z.kt:1)", '{"raw":true}']) {
    const error = {
      name: "APIError",
      data: { responseBody: JSON.stringify({ type: "error", error: { type: "CreditServiceUnavailable", message } }) },
    }

    expect(creditExhaustion({ error, providerID: "deveco", extensions: creditExtensions })).toEqual({})
    expect(decideSessionError({ error, internal: false, providerID: "deveco", extensions: creditExtensions })).toEqual({
      kind: "credit",
    })
  }
})

test("the async prompt admission failure is recognized by its ref, not its message", () => {
  expect(
    isAsyncPromptFailure({ name: "UnknownError", data: { message: ASYNC_FAILURE_MESSAGE, ref: "prompt_async_failed" } }),
  ).toBe(true)
  // A backend that predates the ref ships the same message without it.
  expect(isAsyncPromptFailure({ name: "UnknownError", data: { message: ASYNC_FAILURE_MESSAGE } })).toBe(false)
  expect(isAsyncPromptFailure({ name: "UnknownError", data: { ref: "other_ref" } })).toBe(false)
  expect(isAsyncPromptFailure({ name: "APIError", data: { ref: "prompt_async_failed" } })).toBe(false)
  expect(isAsyncPromptFailure(undefined)).toBe(false)
})

test("the admission failure renders the localized copy instead of the raw English text", async () => {
  const failure = { name: "UnknownError", data: { message: ASYNC_FAILURE_MESSAGE, ref: "prompt_async_failed" } }

  // Clients translate this key; the backend message never reaches the user.
  expect(translate(ASYNC_PROMPT_FAILURE_KEY)).toBe(ASYNC_FAILURE_MESSAGE)
  expect(
    decideSessionError({ error: failure, internal: false, providerID: "deveco", extensions: creditExtensions }),
  ).toEqual({ kind: "asyncPromptFailure" })

  await changeLanguage("zh")
  expect(translate(ASYNC_PROMPT_FAILURE_KEY)).toBe("请求失败，请查看日志了解详情。")
  await changeLanguage("en")
})

test("without the ref the same error keeps its backend message", () => {
  const legacy = { name: "UnknownError", data: { message: ASYNC_FAILURE_MESSAGE } }

  expect(
    decideSessionError({ error: legacy, internal: false, providerID: "deveco", extensions: creditExtensions }),
  ).toEqual({ kind: "toast", message: ASYNC_FAILURE_MESSAGE })
})

test("aborted turns stay silent", () => {
  const decision = decideSessionError({
    error: { name: "MessageAbortedError", data: { message: "aborted" } },
    internal: false,
    providerID: "deveco",
    extensions: creditExtensions,
  })

  expect(decision).toEqual({ kind: "ignore", reason: "aborted" })
})

test("agreement and real-name failures keep their dedicated dialogs", () => {
  expect(
    decideSessionError({ error: { data: { message: "agreement updated" } }, internal: false, extensions: creditExtensions }),
  ).toEqual({ kind: "agreement" })
  expect(
    decideSessionError({
      error: { data: { message: "real-name verification required" } },
      internal: false,
      extensions: creditExtensions,
    }),
  ).toEqual({ kind: "realname" })
})

test("a text-only marker is only a credit failure for the gateway provider", () => {
  // Persisted before responseBody existed: only the old marker remains.
  const legacy = { name: "APIError", data: { message: "积分已耗尽 (insufficient_credit)" } }

  // The built-in gateway's historical messages keep their localized card.
  expect(creditExhaustion({ error: legacy, providerID: "deveco", extensions: creditExtensions })).toEqual({})
  // A third-party quota error that merely mentions credits is not the built-in credit card, so the
  // failure keeps its raw message and stays on the generic toast.
  expect(creditExhaustion({ error: legacy, providerID: "third-party", extensions: creditExtensions })).toBeUndefined()
  expect(
    decideSessionError({ error: legacy, internal: false, providerID: "third-party", extensions: creditExtensions }),
  ).toEqual({ kind: "toast", message: "积分已耗尽 (insufficient_credit)" })
  // Callers that cannot name the provider accept only the structured gateway body.
  expect(creditExhaustion({ error: legacy, extensions: creditExtensions })).toBeUndefined()
})

test("isInternalSessionError tolerates the older event shape", () => {
  expect(isInternalSessionError({ sessionID: "ses_1", error: { name: "APIError" } })).toBe(false)
  expect(isInternalSessionError({ sessionID: "ses_1", internal: true })).toBe(true)
  expect(isInternalSessionError(undefined)).toBe(false)
})
