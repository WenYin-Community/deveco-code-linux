import { describe, expect, test } from "bun:test"
import { APICallError } from "ai"
import { ProviderV2 } from "@opencode-ai/core/provider"
import { MessageV2 } from "../../src/session/message-v2"

const providerID = ProviderV2.ID.make("test")

describe("session.message-v2.fromError DevEco context overflow", () => {
  test("serializes the DevEco OverLimitRequestBody SSE error as ContextOverflowError", () => {
    const input = {
      type: "error",
      error: {
        type: "OverLimitRequestBody",
        code: "400",
        message: "当前对话达到上下文容量上限，请稍后重试或创建新对话。",
        param: {
          originalMessage:
            "This model's maximum context length is 202752 tokens. However, you requested 1 output tokens and your prompt contains at least 202752 input tokens.",
        },
      },
    }

    expect(MessageV2.fromError(input, { providerID })).toStrictEqual({
      name: "ContextOverflowError",
      data: {
        message: input.error.message,
        responseBody: JSON.stringify(input),
      },
    })
  })

  test("keeps a known error code when the body echoes context-overflow text", () => {
    const input = {
      type: "error",
      error: {
        type: "BadRequest",
        code: "invalid_prompt",
        message: "Invalid prompt: 当前对话达到上下文容量上限，请稍后重试或创建新对话。",
      },
    }
    expect(MessageV2.fromError(input, { providerID }).name).toBe("APIError")
  })

  test("serializes bare DevEco context limit messages as ContextOverflowError", () => {
    const cases = [
      "当前对话达到上下文容量上限，请稍后重试或创建新对话。",
      "This conversation has reached its limit. Try again later or start a new chat.",
    ]
    for (const input of cases) {
      expect(MessageV2.fromError(input, { providerID }).name).toBe("ContextOverflowError")
    }
  })

  test("serializes a non-stream DevEco OverLimitRequestBody API error as ContextOverflowError", () => {
    const cases = [
      "This conversation has reached its limit. Try again later or start a new chat.",
      "当前对话达到上下文容量上限，请稍后重试或创建新对话。",
    ]
    for (const message of cases) {
      const error = new APICallError({
        message,
        url: "https://example.com/sse/codeGenie/maas/v2/no-stream/chat/completions",
        requestBodyValues: {},
        statusCode: 400,
        responseBody: JSON.stringify({
          error: {
            message,
            type: "OverLimitRequestBody",
            param: { originalMessage: "This model's maximum context length is 202752 tokens." },
            code: "400",
          },
        }),
        isRetryable: false,
      })
      expect(MessageV2.fromError(error, { providerID }).name).toBe("ContextOverflowError")
    }
  })

  test("does not treat an unrelated stream error as context overflow", () => {
    const input = {
      type: "error",
      error: { type: "BadRequest", code: "400", message: "Request failed." },
    }
    expect(MessageV2.fromError(input, { providerID }).name).not.toBe("ContextOverflowError")
  })
})
