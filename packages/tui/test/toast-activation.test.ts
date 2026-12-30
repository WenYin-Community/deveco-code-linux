import { expect, test } from "bun:test"
import { planToastActivation } from "../src/toast-activation"

const context = {
  session: {
    directory: "/work/tree",
    workspaceID: "ws-toast",
  },
  directory: "/startup",
  workspace: "ws-viewed",
}

test("a body click opens the session", () => {
  expect(planToastActivation({ kind: "open", sessionId: "ses_1" }, context)).toEqual({
    kind: "navigate",
    sessionID: "ses_1",
  })
})

test("viewing a subagent request opens the parent that renders its permission panel", () => {
  expect(
    planToastActivation(
      { kind: "open", sessionId: "child", requestId: "perm-1" },
      { ...context, session: { parentID: "parent" } },
    ),
  ).toEqual({ kind: "navigate", sessionID: "parent" })
})

test("a permission button answers with the session directory", () => {
  expect(
    planToastActivation(
      { kind: "answer", sessionId: "ses_1", requestId: "perm-1", optionId: "once" },
      context,
    ),
  ).toEqual({
    kind: "answer",
    sessionID: "ses_1",
    requestId: "perm-1",
    optionId: "once",
    directory: "/work/tree",
    workspace: "ws-toast",
  })
})

test("always submits a permission answer directly", () => {
  expect(
    planToastActivation({ kind: "answer", sessionId: "ses_1", requestId: "perm-1", optionId: "always" }, context),
  ).toMatchObject({ kind: "answer", requestId: "perm-1", optionId: "always" })
})

test("an unknown option id never reaches the server", () => {
  expect(
    planToastActivation(
      { kind: "answer", sessionId: "ses_1", requestId: "perm-1", optionId: "allow_once" },
      context,
    ),
  ).toEqual({ kind: "ignore", reason: "unknown-option" })
})

test("an answer without a request id is dropped", () => {
  expect(planToastActivation({ kind: "answer", sessionId: "ses_1", optionId: "always" }, context)).toEqual({
    kind: "ignore",
    reason: "incomplete-answer",
  })
})

test("an activation without a session is dropped", () => {
  expect(planToastActivation({ kind: "open" }, context)).toEqual({ kind: "ignore", reason: "no-session" })
})

test("a main-workspace session does not inherit the viewed workspace", () => {
  expect(
    planToastActivation(
      { kind: "answer", sessionId: "ses_main", requestId: "perm-1", optionId: "once" },
      {
        session: { directory: "/main", workspaceID: undefined },
        directory: "/main",
        workspace: "ws-viewed",
      },
    ),
  ).toMatchObject({
    kind: "answer",
    directory: "/main",
    workspace: undefined,
  })
})

test("an unknown session falls back to the startup directory", () => {
  expect(
    planToastActivation(
      { kind: "answer", sessionId: "ses_2", requestId: "perm-1", optionId: "reject" },
      { session: undefined, directory: "/startup", workspace: undefined },
    ),
  ).toEqual({
    kind: "answer",
    sessionID: "ses_2",
    requestId: "perm-1",
    optionId: "reject",
    directory: "/startup",
    workspace: undefined,
  })
})
