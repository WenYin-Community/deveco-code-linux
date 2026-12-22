import { describe, expect, test } from "bun:test"
import { parseSuggestionOutput, suggestionTranscript } from "../../src/session/suggestions"

describe("session.suggestions.suggestionTranscript", () => {
  test("includes only visible text from the selected turn", () => {
    const messages = [
      {
        info: { id: "msg_user", role: "user" },
        parts: [
          { type: "text", text: "分析工程" },
          { type: "text", text: "hidden synthetic text", synthetic: true },
          { type: "file", text: "attached file" },
        ],
      },
      {
        info: { id: "msg_first", role: "assistant", parentID: "msg_user" },
        parts: [
          { type: "reasoning", text: "hidden reasoning" },
          { type: "tool", text: "hidden tool result" },
          { type: "text", text: "分析完成" },
        ],
      },
      {
        info: { id: "msg_second", role: "assistant", parentID: "msg_user" },
        parts: [
          { type: "text", text: "ignored", ignored: true },
          { type: "text", text: "下一步" },
        ],
      },
      {
        info: { id: "msg_blank", role: "assistant", parentID: "msg_user" },
        parts: [{ type: "text", text: "  " }],
      },
    ]

    expect(suggestionTranscript(messages, "msg_user")).toEqual({
      content: "User: 分析工程\n\nAssistant: 分析完成\n\n下一步",
    })
  })

  test("rejects a reply from another turn", () => {
    const messages = [
      { info: { id: "msg_user", role: "user" }, parts: [{ type: "text", text: "Question" }] },
      {
        info: { id: "msg_reply", role: "assistant", parentID: "msg_other" },
        parts: [{ type: "text", text: "Answer" }],
      },
    ]
    expect(suggestionTranscript(messages, "msg_user")).toEqual({ reason: "TURN_MISMATCH" })
  })

  test("preserves the full text of long questions and answers", () => {
    const question = "问".repeat(3000)
    const answer = "答".repeat(8000)
    const messages = [
      { info: { id: "msg_user", role: "user" }, parts: [{ type: "text", text: question }] },
      {
        info: { id: "msg_reply", role: "assistant", parentID: "msg_user" },
        parts: [{ type: "text", text: answer }],
      },
    ]
    expect(suggestionTranscript(messages, "msg_user")).toEqual({
      content: `User: ${question}\n\nAssistant: ${answer}`,
    })
  })
})

describe("session.suggestions.parseSuggestionOutput", () => {
  test("returns no suggestions for an explicit empty result", () => {
    expect(parseSuggestionOutput("NO_SUGGESTION")).toEqual([])
    expect(parseSuggestionOutput("\n  no_suggestion  \n")).toEqual([])
  })

  test("normalizes list markers and removes surrounding quotes", () => {
    expect(parseSuggestionOutput("- run the tests\n2. \"build the app\"\n'打开日志'")).toEqual([
      "run the tests",
      "build the app",
      "打开日志",
    ])
  })

  test("deduplicates, limits to three, and drops oversized lines", () => {
    expect(
      parseSuggestionOutput(
        [
          "run the tests",
          "Run the tests",
          "build the app",
          "open the file",
          "commit the changes",
          "x".repeat(161),
        ].join("\n"),
      ),
    ).toEqual(["run the tests", "build the app", "open the file"])
  })
})
