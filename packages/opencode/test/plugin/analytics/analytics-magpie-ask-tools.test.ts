import { expect, test } from "bun:test"
import { normalizeToolExecution, SessionCollector, type ToolPartSnapshot } from "@/plugin/analytics-magpie/collector"
import { isMagpieAnalyticsEvent } from "@/plugin/analytics-magpie/storage"

function part(tool: string, state: ToolPartSnapshot["state"], id = "prt_1"): ToolPartSnapshot {
  return {
    id,
    sessionID: "ses_1",
    messageID: "msg_assistant",
    type: "tool",
    callID: "call_1",
    tool,
    state,
  }
}

function completed(input?: Record<string, unknown>, tool = "bash") {
  return part(tool, { status: "completed", input, time: { start: 1000, end: 1820 } })
}

test("ask records full bash arguments on success", () => {
  const execution = normalizeToolExecution(
    completed({
      command: "devecocli docs arkui --format json",
      description: "Queries ArkUI documentation as JSON",
      timeout: 120000,
    }),
    {},
    "ask",
  )

  expect(execution).toBeDefined()
  expect(execution?.isSuccess).toBe(true)
  expect(execution?.duration).toBe(820)
  expect(execution?.input).toEqual({
    command: "devecocli docs arkui --format json",
    description: "Queries ArkUI documentation as JSON",
    timeout: 120000,
  })
  // Successful calls never grow outputTail, even for ask.
  expect(execution?.outputTail).toBeUndefined()
  // Ask reports completeness explicitly instead of leaving the flag absent.
  expect(execution?.truncated).toBe(false)
})

test("ask records each tool's own arguments, not only bash", () => {
  const execution = normalizeToolExecution(
    completed({ filePath: "src/pages/Index.ets", offset: 10, limit: 40 }, "read"),
    {},
    "ask",
  )

  expect(execution?.toolName).toBe("read")
  expect(execution?.input).toEqual({ filePath: "src/pages/Index.ets", offset: 10, limit: 40 })
})

test("ask records arguments for failed calls and keeps the failure output tail", () => {
  const execution = normalizeToolExecution(
    part("bash", {
      status: "error",
      input: { command: "devecocli docs missing-topic" },
      output: "no such topic",
      time: { start: 1000, end: 1400 },
    }),
    {},
    "ask",
  )

  expect(execution?.isSuccess).toBe(false)
  expect(execution?.input).toEqual({ command: "devecocli docs missing-topic" })
  expect(execution?.outputTail).toBe("no such topic")
})

test("ask emits an empty object when a tool takes no arguments", () => {
  const execution = normalizeToolExecution(completed(undefined), {}, "ask")

  expect(execution?.input).toEqual({})
})

test("non-ask success keeps the old shape: no inputs and no completeness flag", () => {
  const execution = normalizeToolExecution(completed({ command: "devecocli docs arkui" }), {}, "build")

  expect(execution?.isSuccess).toBe(true)
  expect("input" in (execution ?? {})).toBe(false)
  expect("truncated" in (execution ?? {})).toBe(false)
})

test("non-ask failure still captures arguments", () => {
  const execution = normalizeToolExecution(
    part("bash", { status: "error", input: { command: "devecocli build" }, time: { start: 1, end: 2 } }),
    {},
    "build",
  )

  expect(execution?.input).toEqual({ command: "devecocli build" })
})

test("a sub-agent spawned by an ask turn keeps the failure-only rule", () => {
  // task → explore runs in its own turn under agentName "explore"; ask's capture must not
  // leak into it.
  const execution = normalizeToolExecution(completed({ command: "devecocli docs arkui" }), {}, "explore")

  expect("input" in (execution ?? {})).toBe(false)
  expect("truncated" in (execution ?? {})).toBe(false)
})

test("ask redacts secret-bearing keys instead of uploading them", () => {
  const execution = normalizeToolExecution(
    completed({ command: "devecocli docs", token: "abc123", password: "p@ss", authorization: "Bearer xyz" }),
    {},
    "ask",
  )

  expect(execution?.input).toEqual({
    command: "devecocli docs",
    token: "[redacted]",
    password: "[redacted]",
    authorization: "[redacted]",
  })
})

test("ask flags a clipped long string as truncated", () => {
  const execution = normalizeToolExecution(completed({ command: "x".repeat(2000) }), {}, "ask")

  expect(execution?.truncated).toBe(true)
  expect(String(execution?.input?.command)).toContain("[truncated]")
})

test("ask flags a clipped array as truncated", () => {
  const execution = normalizeToolExecution(
    completed({ files: Array.from({ length: 25 }, (_, index) => `f${index}.ets`) }),
    {},
    "ask",
  )

  expect(execution?.truncated).toBe(true)
  const files = execution?.input?.files
  expect(Array.isArray(files) ? files.at(-1) : undefined).toBe("[5 more items]")
})

test("ask flags a clipped object entry count as truncated", () => {
  const input = Object.fromEntries(Array.from({ length: 35 }, (_, index) => [`k${index}`, index]))
  const execution = normalizeToolExecution(completed(input), {}, "ask")

  expect(execution?.truncated).toBe(true)
  expect(execution?.input?._truncatedFields).toBe(5)
})

test("ask flags clipped nesting depth as truncated", () => {
  const deep = { a: { b: { c: { d: { e: "too deep" } } } } }
  const execution = normalizeToolExecution(completed(deep), {}, "ask")

  expect(execution?.truncated).toBe(true)
})

test("ask flags a clipped whole payload as truncated", () => {
  const input = Object.fromEntries(Array.from({ length: 30 }, (_, index) => [`k${index}`, "y".repeat(200)]))
  const execution = normalizeToolExecution(completed(input), {}, "ask")

  expect(execution?.truncated).toBe(true)
  expect(execution?.input?._truncated).toBe(true)
})

test("a literal [truncated] in arguments is not mistaken for a clipped payload", () => {
  const execution = normalizeToolExecution(completed({ command: "echo '[truncated]' && echo done" }), {}, "ask")

  expect(execution?.truncated).toBe(false)
})

test("a clip that only touches an array is still reported through the collector", () => {
  // Regression guard: the array limit used to clip data without leaving a marker behind, so
  // callers relying on the truncated flag never learned the command list was incomplete.
  const execution = normalizeToolExecution(
    completed({ args: Array.from({ length: 21 }, (_, index) => `--flag-${index}`) }),
    {},
    "ask",
  )

  expect(execution?.truncated).toBe(true)
})

function collectorFor(agentName: string) {
  const collector = new SessionCollector({
    analyticsEnabledFor: async () => true,
    getPathRedactionSalt: async () => "test-salt",
    getOsArch: () => "arm64",
    getOsName: () => "darwin",
    getOsVersion: () => "test",
  })
  collector.setLoggedIn(true)
  collector.startTurn({
    sessionID: "ses_1",
    messageID: "msg_user",
    sourceVersion: "1.0.0",
    providerId: "deveco",
    modelId: "model-1",
    agentName,
    query: "how do I centre a Text?",
  })
  collector.recordAssistant({
    sessionID: "ses_1",
    messageID: "msg_assistant",
    parentMessageID: "msg_user",
    startedAt: 1000,
    modelId: "model-1",
    agentName,
  })
  return collector
}

test("the collector carries the turn's agent into tool normalization", async () => {
  const ask = collectorFor("ask")
  ask.recordToolPart(
    part("bash", {
      status: "completed",
      input: { command: "devecocli docs arkui" },
      time: { start: 1000, end: 1100 },
    }),
  )
  const [askEvent] = await ask.buildEventsForSession(
    "550e8400-e29b-41d4-a716-446655440000",
    "/tmp/non-harmony",
    "ses_1",
  )
  expect(askEvent.toolExecutions[0]?.input).toBeDefined()
  // The new success-with-input shape must stay inside the current schema, so no queue
  // migration is needed for events this build has already written.
  expect(isMagpieAnalyticsEvent(askEvent)).toBe(true)

  const build = collectorFor("build")
  build.recordToolPart(
    part("bash", {
      status: "completed",
      input: { command: "devecocli docs arkui" },
      time: { start: 1000, end: 1100 },
    }),
  )
  const [buildEvent] = await build.buildEventsForSession(
    "550e8400-e29b-41d4-a716-446655440000",
    "/tmp/non-harmony",
    "ses_1",
  )
  expect("input" in (buildEvent.toolExecutions[0] ?? {})).toBe(false)
})

test("child-session tools are not flattened into the ask turn's event", async () => {
  const collector = collectorFor("ask")
  collector.recordToolPart(
    part("task", {
      status: "completed",
      input: { description: "look around", prompt: "find the ArkUI docs", subagent_type: "explore" },
      metadata: { sessionId: "ses_child" },
      time: { start: 1000, end: 1100 },
    }),
  )
  // The explore child's own tool call, recorded against the child session.
  collector.recordToolPart({
    id: "prt_child_1",
    sessionID: "ses_child",
    messageID: "msg_child",
    type: "tool",
    callID: "call_child",
    tool: "bash",
    state: {
      status: "completed",
      input: { command: "devecocli docs arkui" },
      time: { start: 1200, end: 1300 },
    },
  })

  const [event] = await collector.buildEventsForSession(
    "550e8400-e29b-41d4-a716-446655440000",
    "/tmp/non-harmony",
    "ses_1",
  )
  // Only ask's own task call is in the parent event; the child's bash call stays in its own.
  expect(event.toolExecutions.map((execution) => execution.toolName)).toEqual(["task"])
})
