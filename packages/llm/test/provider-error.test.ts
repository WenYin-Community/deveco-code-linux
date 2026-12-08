import { describe, expect, test } from "bun:test"
import { isContextOverflow, isContextOverflowFailure } from "../src/provider-error"
import { InvalidRequestReason, LLMError, LLMEvent } from "../src/schema"

describe("isContextOverflow", () => {
  test("matches the DevEco gateway's Chinese context-capacity message", () => {
    expect(isContextOverflow("当前对话达到上下文容量上限，请稍后重试或创建新对话。")).toBe(true)
  })

  test("matches the DevEco gateway's English context limit message", () => {
    expect(isContextOverflow("This conversation has reached its limit. Try again later or start a new chat.")).toBe(
      true,
    )
  })

  test("keeps unrelated Chinese messages out", () => {
    expect(isContextOverflow("当前对话排队中，请稍后重试")).toBe(false)
  })

  test("keeps conversation-scoped limit and rate-limit messages out", () => {
    expect(isContextOverflow("You have reached your conversation limit. Try again later.")).toBe(false)
    expect(isContextOverflow("Rate limit reached for gpt-5.4: 500 requests per min.")).toBe(false)
    expect(isContextOverflow("Usage limit reached. It will reset in 15 minutes.")).toBe(false)
  })
})

describe("isContextOverflowFailure", () => {
  test("matches LLMError with an InvalidRequest context-overflow classification", () => {
    const failure = new LLMError({
      module: "LLM.Client",
      method: "stream",
      reason: new InvalidRequestReason({ message: "prompt is too long", classification: "context-overflow" }),
    })

    expect(isContextOverflowFailure(failure)).toBe(true)
  })

  test("rejects LLMError without the context-overflow classification", () => {
    const failure = new LLMError({
      module: "LLM.Client",
      method: "stream",
      reason: new InvalidRequestReason({ message: "prompt is too long" }),
    })

    expect(isContextOverflowFailure(failure)).toBe(false)
  })

  test("matches provider-error events classified as context-overflow", () => {
    const event = LLMEvent.providerError({ message: "prompt is too long", classification: "context-overflow" })

    expect(isContextOverflowFailure(event)).toBe(true)
  })

  test("rejects non-error values", () => {
    expect(isContextOverflowFailure(null)).toBe(false)
    expect(isContextOverflowFailure({})).toBe(false)
    expect(isContextOverflowFailure("context-overflow")).toBe(false)
  })
})
