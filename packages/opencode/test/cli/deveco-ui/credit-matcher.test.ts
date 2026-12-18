import { describe, expect, test } from "bun:test"
import { creditErrorMessage, creditFailure, isCreditExhaustedError } from "@/cli/deveco-ui/register"

const streamBody = (error: Record<string, unknown>) => JSON.stringify({ type: "error", error })

describe("isCreditExhaustedError — 云侧契约标记匹配", () => {
  test("匹配 message 内嵌的 ASCII 标记，大小写、单复数、分隔符不敏感", () => {
    for (const message of [
      "积分已耗尽，请充值后继续使用 (insufficient_credit)",
      "Insufficient_Credit: balance too low",
      "credit exhausted for this account",
      "CreditExhausted",
      "CREDIT-EXHAUSTED",
      "credits exhausted",
      "Credits_Exhausted: balance too low",
      "CREDITS EXHAUSTED",
    ]) {
      expect(isCreditExhaustedError(message)).toBe(true)
    }
  })

  test("覆盖另外三个结构化 Credit 类型", () => {
    for (const type of ["CreditAccountNotFound", "CreditAccountUnavailable", "CreditServiceUnavailable"]) {
      expect(isCreditExhaustedError(type)).toBe(true)
    }
  })

  test("不匹配无标记的纯中文文案（契约要求必须带标记）和其他错误", () => {
    for (const message of [
      "积分已耗尽，请充值后继续使用",
      "429 Too Many Requests",
      "real-name verification required",
      "Payment Required",
      "",
    ]) {
      expect(isCreditExhaustedError(message)).toBe(false)
    }
  })
})

describe("creditErrorMessage — 结构化额度错误到用户摘要", () => {
  test("四个 Credit 类型都识别，但摘要只取自网关提供的文案", () => {
    const cases = [
      "CreditInsufficient",
      "CreditAccountNotFound",
      "CreditAccountUnavailable",
      "CreditServiceUnavailable",
    ] as const

    for (const type of cases) {
      // No gateway message: no summary, so the TUI renders its localized copy
      // instead of the provider layer's canonical English text.
      expect(creditErrorMessage({ data: { responseBody: streamBody({ type }) } })).toBeUndefined()
      // A gateway message wins over the canonical summary.
      expect(
        creditErrorMessage({
          data: { message: "ignored", responseBody: streamBody({ type, message: "网关文案" }) },
        }),
      ).toBe("网关文案")
    }
  })

  test("error.code 的额度错误同样产出摘要", () => {
    for (const code of ["insufficient_credit", "CreditExhausted"]) {
      expect(creditErrorMessage({ data: { responseBody: streamBody({ code, message: "余额不足" }) } })).toBe("余额不足")
    }
  })

  test("历史消息只有标记时不返回摘要，交给 TUI 的本地化兜底", () => {
    expect(
      creditErrorMessage({ data: { message: "积分已耗尽，请充值后继续使用 (insufficient_credit)" } }),
    ).toBeUndefined()
    expect(creditErrorMessage({ data: { responseBody: "<html>502</html>" } })).toBeUndefined()
  })

  test("非额度错误不产出摘要", () => {
    for (const error of [
      { data: { message: "429 Too Many Requests", isRetryable: true } },
      { data: { message: "real-name verification required" } },
      { data: { responseBody: streamBody({ type: "server_error", message: "boom" }) } },
      {},
    ]) {
      expect(creditErrorMessage(error)).toBeUndefined()
    }
  })
})

describe("creditFailure — TUI 结构化判定（provider 门禁之前使用）", () => {
  test("只认结构化来源：纯文本标记不透传，避免绕过 TUI 的 provider 门禁", () => {
    // A third-party provider can put this marker in its message; the TUI checks
    // this probe before its provider gate, so a text hit here would render a
    // built-in credit card for a non-DevEco quota error.
    expect(creditFailure({ data: { message: "积分已耗尽，请充值后继续使用 (insufficient_credit)" } })).toBeUndefined()
    expect(creditFailure({ data: { message: "credit exhausted for this account" } })).toBeUndefined()
    expect(creditFailure({ data: { message: "CreditInsufficient" } })).toBeUndefined()
  })

  test("结构化网关体仍然判定为额度失败（含无可用文案的情况）", () => {
    expect(creditFailure({ data: { responseBody: streamBody({ type: "CreditExhausted" }) } })).toEqual({
      kind: "CreditInsufficient",
      retryable: false,
    })
    expect(creditFailure({ data: { responseBody: streamBody({ type: "CreditServiceUnavailable" }) } })).toEqual({
      kind: "CreditServiceUnavailable",
      retryable: true,
    })
    expect(creditFailure({ data: { responseBody: streamBody({ code: "insufficient_credit" }) } })).toEqual({
      kind: "CreditInsufficient",
      retryable: false,
    })
  })

  test("原型链键与非法输入不会误判", () => {
    for (const code of ["toString", "__proto__", "constructor"]) {
      expect(creditFailure({ data: { responseBody: streamBody({ code }) } })).toBeUndefined()
    }
    expect(creditFailure({ data: { responseBody: "<html>502</html>" } })).toBeUndefined()
  })
})
