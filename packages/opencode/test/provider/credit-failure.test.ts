import { describe, expect, test } from "bun:test"
import { APICallError } from "ai"
import { ProviderV2 } from "@opencode-ai/core/provider"
import { ProviderError } from "@/provider/error"

const { creditFailure, structuredCreditFailure, parseAPICallError, parseStreamError } = ProviderError

const streamBody = (error: Record<string, unknown>) => JSON.stringify({ type: "error", error })

describe("creditFailure — 额度失败的规范化分类", () => {
  test("识别四个结构化 Credit 类型并给出重试语义与网关文案", () => {
    const cases = [
      { type: "CreditInsufficient", retryable: false },
      { type: "CreditAccountNotFound", retryable: false },
      { type: "CreditAccountUnavailable", retryable: false },
      { type: "CreditServiceUnavailable", retryable: true },
    ] as const

    for (const item of cases) {
      expect(creditFailure({ type: "error", error: { type: item.type, code: "403", message: "云端原文" } })).toEqual({
        kind: item.type,
        retryable: item.retryable,
        userMessage: "云端原文",
      })
    }
  })

  test("网关没给 message 时 userMessage 保持缺失，由消费端本地化", () => {
    // The canonical English copy below is only for API-error payloads that must
    // carry a string; a localized UI must not inherit it as its credit card.
    expect(creditFailure({ type: "error", error: { type: "CreditInsufficient" } })).toEqual({
      kind: "CreditInsufficient",
      retryable: false,
    })
    expect(creditFailure({ type: "error", error: { type: "CreditServiceUnavailable" } })).toEqual({
      kind: "CreditServiceUnavailable",
      retryable: true,
    })
    expect(creditFailure({ type: "error", error: { type: "CreditInsufficient", message: "   " } })).toEqual({
      kind: "CreditInsufficient",
      retryable: false,
    })
  })

  test("error.code 的 insufficient_credit / CreditExhausted 归为积分耗尽", () => {
    for (const code of ["insufficient_credit", "CreditExhausted"]) {
      expect(creditFailure({ type: "error", error: { code } })).toMatchObject({
        kind: "CreditInsufficient",
        retryable: false,
      })
    }
  })

  test("接受 SDK error 信封、data 对象与 responseBody 字符串三种输入", () => {
    const responseBody = streamBody({ type: "CreditServiceUnavailable", message: "权益服务暂不可用" })
    const envelope = { name: "APIError", data: { message: "Service Unavailable", isRetryable: false, responseBody } }

    const expected = { kind: "CreditServiceUnavailable" as const, retryable: true, userMessage: "权益服务暂不可用" }
    expect(creditFailure(envelope)).toEqual(expected)
    expect(creditFailure(envelope.data)).toEqual(expected)
    expect(creditFailure(responseBody)).toEqual(expected)
  })

  test("responseBody 缺失或非法 JSON 时不抛错，靠历史标记兜底且不外泄原文", () => {
    // No responseBody at all: the pre-migration SDK error only carried the marker.
    expect(
      creditFailure({ name: "APIError", data: { message: "积分已耗尽，请充值后继续使用 (insufficient_credit)" } }),
    ).toEqual({
      kind: "CreditInsufficient",
      retryable: false,
    })
    // responseBody that is not JSON (gateway HTML) must not hide the marker.
    expect(
      creditFailure({ name: "APIError", data: { message: "CreditAccountNotFound", responseBody: "<html>502</html>" } }),
    ).toEqual({ kind: "CreditAccountNotFound", retryable: false })
    expect(creditFailure({ name: "APIError", data: { responseBody: "{not json" } })).toBeUndefined()
  })

  test("原始 JSON 与堆栈不会作为用户摘要外泄", () => {
    const jsonMessage = JSON.stringify({ error: "boom" })
    expect(
      creditFailure({ data: { message: jsonMessage, responseBody: streamBody({ type: "CreditInsufficient" }) } }),
    ).toEqual({ kind: "CreditInsufficient", retryable: false })

    const stack = "Error: boom\n    at handler (/app/index.js:1:1)"
    expect(
      creditFailure({ data: { message: stack, responseBody: streamBody({ type: "CreditInsufficient" }) } }),
    ).toEqual({ kind: "CreditInsufficient", retryable: false })
  })

  test("第三方配额与普通错误不被误判为额度失败", () => {
    const cases = [
      { name: "APIError", data: { message: "429 Too Many Requests: rate limit exceeded", isRetryable: true } },
      { name: "APIError", data: { message: "Payment Required" } },
      { name: "APIError", data: { message: "real-name verification required" } },
      "real-name verification required",
      "",
      undefined,
      null,
      42,
      { type: "error", error: { type: "server_error", code: "server_error", message: "credit card declined" } },
      // Prototype-chain keys must not resolve through the lookup tables.
      { type: "error", error: { code: "toString" } },
      { type: "error", error: { code: "__proto__" } },
      { type: "error", error: { code: "constructor" } },
      { type: "error", error: { type: "toString" } },
      { type: "error", error: { _tag: "constructor" } },
    ]

    for (const input of cases) expect(creditFailure(input)).toBeUndefined()
  })

  test("原型链键不会抛错也不会误判（code/type/_tag 三个入口）", () => {
    for (const key of ["toString", "__proto__", "constructor", "hasOwnProperty"]) {
      expect(() => creditFailure({ type: "error", error: { code: key } })).not.toThrow()
      expect(creditFailure({ type: "error", error: { code: key } })).toBeUndefined()
      expect(creditFailure({ type: "error", error: { type: key } })).toBeUndefined()
      expect(creditFailure({ type: "error", error: { _tag: key } })).toBeUndefined()
    }
  })

  test("未知 code（含原型链键）不会产出空 message 的预设", () => {
    for (const code of ["constructor", "toString", "__proto__", "hasOwnProperty"]) {
      // Before the hasOwn guard this resolved the inherited key and returned an
      // api_error preset with `message: undefined`.
      expect(parseStreamError({ type: "error", error: { code } })).toBeUndefined()
    }
    // A known non-credit code still classifies through the same table.
    expect(parseStreamError({ type: "error", error: { code: "server_error" } })).toEqual({
      type: "api_error",
      message: "Server error.",
      isRetryable: true,
      responseBody: JSON.stringify({ type: "error", error: { code: "server_error" } }),
    })
  })

  test("structuredCreditFailure 只认结构化来源，不认纯文本标记", () => {
    expect(
      structuredCreditFailure({ data: { message: "积分已耗尽，请充值后继续使用 (insufficient_credit)" } }),
    ).toBeUndefined()
    expect(structuredCreditFailure("credit exhausted for this account")).toBeUndefined()

    expect(structuredCreditFailure({ data: { responseBody: streamBody({ type: "CreditInsufficient" }) } })).toEqual({
      kind: "CreditInsufficient",
      retryable: false,
    })
    // The tagged shape some callers pass instead of the gateway `error.type`,
    // either as the value itself or on the envelope's `data`.
    expect(structuredCreditFailure({ _tag: "CreditAccountUnavailable", message: "账户不可用" })).toEqual({
      kind: "CreditAccountUnavailable",
      retryable: false,
      userMessage: "账户不可用",
    })
    expect(structuredCreditFailure({ data: { _tag: "CreditInsufficient", message: "积分不足" } })).toEqual({
      kind: "CreditInsufficient",
      retryable: false,
      userMessage: "积分不足",
    })
    // `CreditExhausted` is the gateway alias for the exhausted condition.
    expect(structuredCreditFailure({ type: "error", error: { type: "CreditExhausted" } })).toEqual({
      kind: "CreditInsufficient",
      retryable: false,
    })
  })

  test("解析器复用同一分类：parseStreamError 与 parseAPICallError", () => {
    const body = { type: "error", error: { code: "insufficient_credit", message: "余额不足" } }
    expect(parseStreamError(body)).toEqual({
      type: "api_error",
      message: "余额不足",
      isRetryable: false,
      responseBody: JSON.stringify(body),
    })

    // A code-only frame has no gateway prose, so the persisted APIError keeps
    // the canonical English fallback (these payloads are not UI summaries).
    const codeOnly = { type: "error", error: { code: "CreditExhausted" } }
    expect(parseStreamError(codeOnly)).toEqual({
      type: "api_error",
      message: "Credits exhausted",
      isRetryable: false,
      responseBody: JSON.stringify(codeOnly),
    })

    const error = new APICallError({
      message: "Service Unavailable",
      url: "https://example.com",
      requestBodyValues: {},
      statusCode: 503,
      responseBody: streamBody({ type: "CreditServiceUnavailable", message: "权益服务暂不可用" }),
      isRetryable: false,
    })
    expect(parseAPICallError({ providerID: ProviderV2.ID.make("deveco"), error })).toMatchObject({
      type: "api_error",
      message: "权益服务暂不可用",
      isRetryable: true,
      statusCode: 503,
    })
  })
})
