import { describe, expect, test } from "bun:test"
import { staleToastError } from "../../src/util/error"

/** Wraps a response body the way the SDK reports a failed throwOnError request. */
function thrown(body: unknown, status = 400) {
  return new Error("request failed", { cause: { body, status } })
}

describe("util.error.staleToastError", () => {
  test("treats 404/410 as a stale toast action", () => {
    expect(staleToastError(thrown({}, 404))).toBe(true)
    expect(staleToastError(thrown({}, 410))).toBe(true)
  })

  test("recognizes the typed NotFound bodies the HttpApi actually emits", () => {
    // httpapi-instance.test.ts pins these exact wire shapes.
    expect(staleToastError(thrown({ _tag: "PermissionNotFoundError", requestID: "per_1" }))).toBe(true)
    expect(staleToastError(thrown({ _tag: "QuestionNotFoundError", requestID: "que_1" }))).toBe(true)
    expect(staleToastError(thrown({ _tag: "SessionNotFoundError", sessionID: "ses_1" }))).toBe(true)
    // The generic storage error uses name/data (see sdk-error-shape.test.ts).
    expect(staleToastError(thrown({ name: "NotFoundError", data: { message: "Session not found" } }))).toBe(true)
    // A transport that kept the body as raw text is parsed once.
    expect(staleToastError(thrown(JSON.stringify({ _tag: "PermissionNotFoundError" })))).toBe(true)
  })

  test("leaves real failures to the action-failure path", () => {
    const unrelated = [
      undefined,
      null,
      "boom",
      new Error("boom"),
      { _tag: "PermissionNotFoundError" },
      thrown({ _tag: "Permission.RejectedError" }),
      thrown({ name: "BadRequest", data: { message: "invalid" } }),
      thrown({ _tag: "ProviderAuthError" }, 401),
      thrown({ _tag: "SessionDirectoryMissingError" }, 409),
      thrown("plain text", 500),
    ]
    for (const input of unrelated) expect(staleToastError(input)).toBe(false)
  })
})
