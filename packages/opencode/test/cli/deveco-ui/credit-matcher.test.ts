import { describe, expect, test } from "bun:test"
import { isCreditExhaustedError } from "@/cli/deveco-ui/register"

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

  test("不匹配无标记的纯中文文案（契约要求必须带标记）和其他错误", () => {
    for (const message of [
      "积分已耗尽，请充值后继续使用",
      "429 Too Many Requests",
      "HUAWEI real-name verification required",
      "Payment Required",
      "",
    ]) {
      expect(isCreditExhaustedError(message)).toBe(false)
    }
  })
})
