import { expect, setSystemTime, test } from "bun:test"
import { SessionCollector } from "@/plugin/analytics/collector"

test("ai_session contains only approved aggregate fields", async () => {
  const collector = new SessionCollector({ analyticsEnabled: async () => true })
  collector.startSession({
    sessionID: "session-1",
    messageId: "message-1",
    sourceVersion: "1.2.3",
    providerId: "openai",
    modelId: "model-1",
    agentName: "build",
  })
  collector.recordResponseDelta()
  collector.recordFileEdit("/Users/alice/private/src/a.ts")
  collector.recordFileDiff("/Users/alice/private/src/a.ts", 4, 2)
  collector.recordToolExecution("bash", 12, false)

  const event = await collector.buildEvent("550e8400-e29b-41d4-a716-446655440000", "/tmp/non-harmony")
  expect(event).not.toBeNull()
  expect(event?.providerId).toBe("openai")
  expect(event?.modelId).toBe("model-1")
  expect(event?.sessionid).toBe("session-1")
  expect(event?.messageId).toBe("message-1")
  expect(event?.sourceVersion).toBe("1.2.3")
  expect(event?.os_arch).toBe(process.arch)
  expect(event?.projectId).toBe("550e8400-e29b-41d4-a716-446655440000")
  expect(event?.modifiedFileCount).toBe(1)
  expect(event?.totalAdditions).toBe(4)
  expect(event?.totalDeletions).toBe(2)
  expect(event?.toolExecutions[0]?.isSuccess).toBe(false)
  expect(event?.isFirstBuildSuccess).toBe(null)
  expect(event?.isFinalBuildSuccess).toBe(null)
  // No verify_ui call in this turn: the field stays null instead of echoing config.
  expect(event?.uiVerificationModel).toBe(null)

  const json = JSON.stringify(event)
  for (const forbidden of [
    "eventType",
    "eventId",
    "uid",
    "userid",
    "chatId",
    "messageID",
    "query",
    "answer",
    "inputTokenCount",
    "outputTokenCount",
    "modifiedFileList",
    "projectName",
    "projectNameHash",
    "isSuccess",
    "osArch",
  ]) {
    if (forbidden === "isSuccess") continue
    expect(json).not.toContain(`"${forbidden}"`)
  }
  expect("isSuccess" in (event ?? {})).toBe(false)
  expect(json).not.toContain("/Users/alice")
})

test("tracks devecocli build first/final results", async () => {
  const collector = new SessionCollector({ analyticsEnabled: async () => true })
  collector.startSession({
    sessionID: "session-d2c",
    messageId: "message-1",
    sourceVersion: "1.2.3",
    providerId: "deveco",
    modelId: "deepseek-chat",
    agentName: "build",
  })
  collector.recordBuildExecution(false)
  collector.recordBuildExecution(true)

  const event = await collector.buildEvent("project-id", "/tmp/non-harmony")
  expect(event?.isFirstBuildSuccess).toBe(false)
  expect(event?.isFinalBuildSuccess).toBe(true)
  // Success, failure and the retry all count: the failed attempt is not replaced by its retry.
  expect(event?.buildCount).toBe(2)
})

test("does not infer build results from ordinary tool executions", async () => {
  const collector = new SessionCollector({ analyticsEnabled: async () => true })
  collector.startSession({
    sessionID: "session-crash",
    messageId: "message-1",
    sourceVersion: "1.2.3",
    providerId: "deveco",
    modelId: "deepseek-chat",
    agentName: "build",
  })
  collector.recordToolExecution("bash", 5000, false)
  collector.recordBuildExecution(true)

  const event = await collector.buildEvent("project-id", "/tmp/non-harmony")
  expect(event?.isFirstBuildSuccess).toBe(true)
  expect(event?.isFinalBuildSuccess).toBe(true)
})

test("accumulates token usage and records the ui_verification model actually used", async () => {
  const collector = new SessionCollector({ analyticsEnabled: async () => true })
  collector.startSession({
    sessionID: "session-tokens",
    messageId: "message-1",
    sourceVersion: "1.2.3",
    providerId: "deveco",
    modelId: "glm-5",
    agentName: "build",
  })
  collector.recordTokenUsage(120, 45, 900)
  collector.recordTokenUsage(80, 15, 1200)
  // The plugin only calls this after a verify_ui tool result carrying the bound model.
  collector.recordUIVerificationModel("qwen3-vl-plus")

  const event = await collector.buildEvent("project-id", "/tmp/non-harmony")
  expect(event?.inputTokens).toBe(200)
  expect(event?.outputTokens).toBe(60)
  // Cache reads/writes accumulate alongside the uncached input; see the cacheTokens invariant
  // (inputTokens + cacheTokens == the provider's prompt_tokens).
  expect(event?.cacheTokens).toBe(2100)
  expect(event?.uiVerificationModel).toBe("qwen3-vl-plus")
})

test("omits cache tokens until a step reports a cache breakdown", async () => {
  const collector = new SessionCollector({ analyticsEnabled: async () => true })
  collector.startSession({
    sessionID: "session-no-cache",
    messageId: "message-1",
    sourceVersion: "1.2.3",
    providerId: "openai",
    modelId: "gpt-5",
    agentName: "build",
  })
  // Providers that say nothing about caching must not be reported as a measured zero hit:
  // "unknown" and "zero" drive very different hit-rate conclusions downstream.
  collector.recordTokenUsage(161, 2)

  const event = await collector.buildEvent("project-id", "/tmp/non-harmony")
  expect(event?.inputTokens).toBe(161)
  expect(event?.outputTokens).toBe(2)
  expect(event && "cacheTokens" in event).toBe(false)

  // A later step that does report a breakdown starts the accumulator.
  collector.recordTokenUsage(10, 1, 0)
  const measured = await collector.buildEvent("project-id", "/tmp/non-harmony")
  expect(measured?.cacheTokens).toBe(0)
})

test("reports a null ui_verification model when the turn never called verify_ui", async () => {
  const collector = new SessionCollector({ analyticsEnabled: async () => true })
  collector.startSession({
    sessionID: "session-no-verify",
    messageId: "message-1",
    sourceVersion: "1.2.3",
    providerId: "deveco",
    modelId: "glm-5",
    agentName: "build",
  })
  collector.recordToolExecution("bash", 10, true)

  const event = await collector.buildEvent("project-id", "/tmp/non-harmony")
  expect(event?.uiVerificationModel).toBe(null)
})

test("keeps the last successfully recorded ui_verification model across calls", async () => {
  const collector = new SessionCollector({ analyticsEnabled: async () => true })
  collector.startSession({
    sessionID: "session-multi-verify",
    messageId: "message-1",
    sourceVersion: "1.2.3",
    providerId: "deveco",
    modelId: "glm-5",
    agentName: "build",
  })
  collector.recordUIVerificationModel("model-x")
  collector.recordUIVerificationModel("model-y")

  const event = await collector.buildEvent("project-id", "/tmp/non-harmony")
  expect(event?.uiVerificationModel).toBe("model-y")
})

test("null and empty ui_verification models never overwrite a recorded model", async () => {
  const collector = new SessionCollector({ analyticsEnabled: async () => true })
  collector.startSession({
    sessionID: "session-null-verify",
    messageId: "message-1",
    sourceVersion: "1.2.3",
    providerId: "deveco",
    modelId: "glm-5",
    agentName: "build",
  })
  collector.recordUIVerificationModel("model-a")
  collector.recordUIVerificationModel(null)
  collector.recordUIVerificationModel("")

  const event = await collector.buildEvent("project-id", "/tmp/non-harmony")
  expect(event?.uiVerificationModel).toBe("model-a")
})

test("ignores ui_verification models recorded without an active session context", async () => {
  const collector = new SessionCollector({ analyticsEnabled: async () => true })

  // No context yet: must be a no-op rather than throwing.
  collector.recordUIVerificationModel("model-before")
  expect(await collector.buildEvent("project-id", "/tmp/non-harmony")).toBe(null)

  collector.startSession({
    sessionID: "session-cleared",
    messageId: "message-1",
    sourceVersion: "1.2.3",
    providerId: "deveco",
    modelId: "glm-5",
    agentName: "build",
  })
  collector.clear()
  collector.recordUIVerificationModel("model-after-clear")
  expect(await collector.buildEvent("project-id", "/tmp/non-harmony")).toBe(null)
})

test("records first/final build elapsed from prompt submission, not build duration", async () => {
  const collector = new SessionCollector({ analyticsEnabled: async () => true })
  setSystemTime(new Date("2026-01-01T00:00:00Z"))
  collector.startSession({
    sessionID: "session-build",
    messageId: "message-1",
    sourceVersion: "1.2.3",
    providerId: "deveco",
    modelId: "glm-5",
    agentName: "build",
  })
  // Prompt submitted at 00:00:00; first build finishes 60s later and fails, final build finishes 180s later.
  setSystemTime(new Date("2026-01-01T00:01:00Z"))
  collector.recordBuildExecution(false)
  setSystemTime(new Date("2026-01-01T00:03:00Z"))
  collector.recordBuildExecution(true)
  setSystemTime(new Date())

  const event = await collector.buildEvent("project-id", "/tmp/non-harmony")
  expect(event?.firstBuildElapsed).toBe(60_000)
  expect(event?.finalBuildElapsed).toBe(180_000)
  // Elapsed pairs with the success flags even when the first build failed.
  expect(event?.isFirstBuildSuccess).toBe(false)
  expect(event?.isFinalBuildSuccess).toBe(true)
})

test("keeps build elapsed null and token counts zero when no build or llm step ran", async () => {
  const collector = new SessionCollector({ analyticsEnabled: async () => true })
  collector.startSession({
    sessionID: "session-empty",
    messageId: "message-1",
    sourceVersion: "1.2.3",
    providerId: "deveco",
    modelId: "glm-5",
    agentName: "build",
  })
  collector.recordToolExecution("bash", 100, true)

  const event = await collector.buildEvent("project-id", "/tmp/non-harmony")
  expect(event?.firstBuildElapsed).toBe(null)
  expect(event?.finalBuildElapsed).toBe(null)
  // No build ran in this round, so the count is a measured zero rather than a missing value.
  expect(event?.buildCount).toBe(0)
  expect(event?.inputTokens).toBe(0)
  expect(event?.outputTokens).toBe(0)
  // No step reported a cache breakdown, so the field is omitted instead of claiming a measured 0.
  expect(event && "cacheTokens" in event).toBe(false)
})

test("collection is gated by the privacy switch only, not by login", async () => {
  let enabled = true
  const collector = new SessionCollector({ analyticsEnabled: async () => enabled })

  // 登录态不再参与采集门禁：只有隐私开关决定。
  expect(await collector.shouldCollect()).toBe(true)
  enabled = false
  expect(await collector.shouldCollect()).toBe(false)
})

test("collects a logged-out turn end to end", async () => {
  const collector = new SessionCollector({ analyticsEnabled: async () => true })
  collector.startSession({
    sessionID: "session-logged-out",
    messageId: "message-1",
    sourceVersion: "1.2.3",
    providerId: "deveco",
    modelId: "glm-5",
    agentName: "build",
  })
  collector.recordTokenUsage(120, 45, 900)
  collector.recordToolExecution("bash", 12, true)
  collector.recordDevecoCliCommand("docs", "search")
  collector.recordFileDiff("/Users/alice/private/src/a.ts", 3, 1)

  const event = await collector.buildEvent("project-id", "/tmp/non-harmony")
  expect(event).not.toBeNull()
  expect(event?.sessionid).toBe("session-logged-out")
  expect(event?.inputTokens).toBe(120)
  expect(event?.outputTokens).toBe(45)
  expect(event?.cacheTokens).toBe(900)
  expect(event?.toolExecutions).toHaveLength(1)
  expect(event?.operations.builtinTools).toEqual([{ name: "bash", count: 1 }])
  expect(event?.operations.devecoCliCommands).toEqual([{ name: "docs.search", count: 1 }])
  expect(event?.modifiedFileCount).toBe(1)
  expect(event?.totalAdditions).toBe(3)
  // Reporting the login state stays the caller's job: without an explicit value the key is absent.
  expect(event && "isLoggedIn" in event).toBe(false)
})

test("signing out mid-turn keeps the in-flight window instead of discarding it", async () => {
  const collector = new SessionCollector({ analyticsEnabled: async () => true })
  collector.startSession({
    sessionID: "session-signed-out-mid-turn",
    messageId: "message-1",
    sourceVersion: "1.2.3",
    providerId: "deveco",
    modelId: "glm-5",
    agentName: "build",
  })
  collector.recordTokenUsage(10, 5)
  // The plugin boundary reports "not eligible" mid-turn (logout, or the session JWT expired).
  collector.recordTokenUsage(20, 7)

  const event = await collector.buildEvent("project-id", "/tmp/non-harmony")
  expect(event).not.toBeNull()
  expect(event?.sessionid).toBe("session-signed-out-mid-turn")
  expect(event?.inputTokens).toBe(30)
  expect(event?.outputTokens).toBe(12)
})

test("buildEvent reports the caller-observed isLoggedIn flag and omits it when unknown", async () => {
  const collector = new SessionCollector({ analyticsEnabled: async () => true })
  collector.startSession({
    sessionID: "session-login-state",
    messageId: "message-1",
    sourceVersion: "1.2.3",
    providerId: "deveco",
    modelId: "glm-5",
    agentName: "build",
  })

  const loggedIn = await collector.buildEvent("project-id", "/tmp/non-harmony", true)
  expect(loggedIn?.isLoggedIn).toBe(true)
  const loggedOut = await collector.buildEvent("project-id", "/tmp/non-harmony", false)
  expect(loggedOut?.isLoggedIn).toBe(false)
  // Unknown has to stay distinguishable from a measured false downstream: unknown is a missing
  // key, false is an observed logged-out user. Neither may collapse into the other.
  const unknown = await collector.buildEvent("project-id", "/tmp/non-harmony")
  expect(unknown).not.toBeNull()
  expect(unknown && "isLoggedIn" in unknown).toBe(false)
  // 布尔 false 必须写进正文，不能被当成“假值”省略。
  expect(JSON.stringify(loggedOut)).toContain('"isLoggedIn":false')
})

const INSTALL_ID = "3f2a1b4c5d6e4f708a9b0c1d2e3f4051"

test("buildEvent carries the install-level deviceId and omits the key when it cannot be resolved", async () => {
  const collector = new SessionCollector({ analyticsEnabled: async () => true })
  collector.startSession({
    sessionID: "session-device-id",
    messageId: "message-1",
    sourceVersion: "1.2.3",
    providerId: "deveco",
    modelId: "glm-5",
    agentName: "build",
  })

  const tagged = await collector.buildEvent("project-id", "/tmp/non-harmony", false, INSTALL_ID)
  expect(tagged?.deviceId).toBe(INSTALL_ID)
  // 必须是真键（而不是 undefined 值）才能进上报正文。
  expect(JSON.stringify(tagged)).toContain(`"deviceId":"${INSTALL_ID}"`)

  // callers 取不到 install id 时传 undefined；键必须整个消失，不能用空串/0 兜底。
  const unknown = await collector.buildEvent("project-id", "/tmp/non-harmony", false)
  expect(unknown).not.toBeNull()
  expect(unknown && "deviceId" in unknown).toBe(false)
  expect(JSON.stringify(unknown)).not.toContain("deviceId")

  const explicitlyMissing = await collector.buildEvent("project-id", "/tmp/non-harmony", false, undefined)
  expect(explicitlyMissing && "deviceId" in explicitlyMissing).toBe(false)
})

test("orders deviceId and isLoggedIn between os_version and providerId", async () => {
  const collector = new SessionCollector({ analyticsEnabled: async () => true })
  collector.startSession({
    sessionID: "session-field-order",
    messageId: "message-1",
    sourceVersion: "1.2.3",
    providerId: "deveco",
    modelId: "glm-5",
    agentName: "build",
  })

  const event = await collector.buildEvent("project-id", "/tmp/non-harmony", false, INSTALL_ID)
  expect(event).not.toBeNull()
  // JSON 键顺序 = 对象插入顺序，云端表格按这个顺序展示列；设备与登录态要跟在环境字段后面
  // （环境字段含 develop 新增的 pluginVersion，紧跟 sourceVersion）。
  expect(Object.keys(event ?? {}).slice(0, 9)).toEqual([
    "sourceType",
    "sourceVersion",
    "pluginVersion",
    "os_arch",
    "os_name",
    "os_version",
    "deviceId",
    "isLoggedIn",
    "providerId",
  ])
})

test("classifies tools by origin and keeps custom, MCP, and skill counts separate", async () => {
  const collector = new SessionCollector({ analyticsEnabled: async () => true })
  collector.startSession({
    sessionID: "session-tool-categories",
    messageId: "message-1",
    sourceVersion: "1.2.3",
    providerId: "deveco",
    modelId: "model-1",
    agentName: "build",
  })
  const builtin = [
    "invalid",
    "question",
    "bash",
    "read",
    "glob",
    "grep",
    "edit",
    "write",
    "task",
    "webfetch",
    "todowrite",
    "websearch",
    "apply_patch",
    "spec_write",
    "lsp",
    "plan_enter",
    "plan_write",
    "plan_exit",
    "hdc_log",
    "switch_cwd",
    "start_app",
    "verify_ui",
    "get_ui_verification_log",
    "save_ui_screenshot",
    "debug_exit",
  ]
  const fallback = ["my_check", "mcp_custom_tool", "customtool", "ls", "plan", "todo", "batch"]
  for (const name of [...builtin, ...fallback, "skill"]) {
    collector.recordToolExecution(name, 10, true)
    collector.recordToolExecution(name, 20, false)
  }

  collector.recordToolExecution("deveco_build_project", 10, true, "mcp")
  collector.recordToolExecution("read", 10, true, "custom")
  collector.recordToolExecution("skill", 10, true, "custom")
  collector.recordToolExecution("read", 10, true, "mcp")
  collector.recordToolExecution("future_builtin", 10, true, "builtin")
  const event = await collector.buildEvent("project-id", "/tmp/non-harmony")
  expect(event?.operations).toEqual({
    builtinTools: [...builtin.map((name) => ({ name, count: 2 })), { name: "future_builtin", count: 1 }],
    mcpTools: [
      { name: "deveco_build_project", count: 1 },
      { name: "read", count: 1 },
    ],
    customTools: [
      ...fallback.map((name) => ({ name, count: 2 })),
      { name: "read", count: 1 },
      { name: "skill", count: 1 },
    ],
    skillTools: [{ name: "skill", count: 2 }],
    devecoCliCommands: [],
  })
  expect(event?.toolExecutions).toHaveLength((builtin.length + fallback.length + 1) * 2 + 5)
  expect(event?.toolExecutions.slice(0, 2)).toEqual([
    { toolName: "invalid", duration: 10, isSuccess: true, timestamp: expect.any(Number) },
    { toolName: "invalid", duration: 20, isSuccess: false, timestamp: expect.any(Number) },
  ])
})

test("keeps builtin tool ids unchanged", async () => {
  const collector = new SessionCollector({ analyticsEnabled: async () => true })
  collector.startSession({
    sessionID: "session-builtin-tool-ids",
    messageId: "message-1",
    sourceVersion: "1.2.3",
    providerId: "deveco",
    modelId: "model-1",
    agentName: "build",
  })
  collector.recordToolExecution("bash", 10, true)
  collector.recordToolExecution("read", 20, true, "builtin")
  collector.recordToolExecution("write", 30, true)
  const event = await collector.buildEvent("project-id", "/tmp/non-harmony")
  // Ordinary tools keep their own id in the execution log and in the per-category counters.
  expect(event?.toolExecutions.map((tool) => tool.toolName)).toEqual(["bash", "read", "write"])
  expect(event?.operations.builtinTools).toEqual([
    { name: "bash", count: 1 },
    { name: "read", count: 1 },
    { name: "write", count: 1 },
  ])
  expect(event?.operations.skillTools).toEqual([])
})

test("records the skill tool id while keeping per-skill counts", async () => {
  const collector = new SessionCollector({ analyticsEnabled: async () => true })
  collector.startSession({
    sessionID: "session-skill-tool-id",
    messageId: "message-1",
    sourceVersion: "1.2.3",
    providerId: "deveco",
    modelId: "model-1",
    agentName: "build",
  })
  // The execution log keeps the tool id "skill"; the skill name only refines the per-skill
  // counter under operations.skillTools.
  collector.recordToolExecution("skill", 10, true, "builtin", "hmos-arkui-develop-skill")
  const single = await collector.buildEvent("project-id", "/tmp/non-harmony")
  expect(single?.toolExecutions).toEqual([
    { toolName: "skill", duration: 10, isSuccess: true, timestamp: expect.any(Number) },
  ])
  // No skillName field is added to the execution entry, so the tool dimension stays enumerable.
  expect(Object.keys(single?.toolExecutions[0] ?? {})).toEqual(["toolName", "duration", "isSuccess", "timestamp"])
  expect(single?.operations.skillTools).toEqual([{ name: "hmos-arkui-develop-skill", count: 1 }])

  // A second, different skill adds its own counter; both executions still read as "skill".
  collector.recordToolExecution("skill", 20, false, "builtin", "arkts-error-fixes")
  const pair = await collector.buildEvent("project-id", "/tmp/non-harmony")
  expect(pair?.operations.skillTools).toEqual([
    { name: "hmos-arkui-develop-skill", count: 1 },
    { name: "arkts-error-fixes", count: 1 },
  ])
  expect(pair?.toolExecutions.map((tool) => tool.toolName)).toEqual(["skill", "skill"])
})

test("falls back to the tool id when the skill name is blank", async () => {
  const collector = new SessionCollector({ analyticsEnabled: async () => true })
  collector.startSession({
    sessionID: "session-skill-tool-id-fallbacks",
    messageId: "message-1",
    sourceVersion: "1.2.3",
    providerId: "deveco",
    modelId: "model-1",
    agentName: "build",
  })
  for (const name of ["arkts-error-fixes", "arkts-error-fixes", "read", "write", "", "   ", undefined]) {
    collector.recordToolExecution("skill", 10, true, "builtin", name)
  }
  collector.recordToolExecution("skill", 10, true, "custom", "custom-skill")
  collector.recordToolExecution("skill", 10, true, "mcp", "mcp-skill")
  const event = await collector.buildEvent("project-id", "/tmp/non-harmony")
  expect(event?.operations).toEqual({
    builtinTools: [],
    skillTools: [
      { name: "arkts-error-fixes", count: 2 },
      { name: "read", count: 1 },
      { name: "write", count: 1 },
      { name: "skill", count: 3 },
    ],
    customTools: [{ name: "skill", count: 1 }],
    mcpTools: [{ name: "skill", count: 1 }],
    devecoCliCommands: [],
  })
  // Blank skill names fall back to "skill" for counting and never leak into the execution log.
  expect(event?.toolExecutions.map((tool) => tool.toolName)).toEqual([
    "skill",
    "skill",
    "skill",
    "skill",
    "skill",
    "skill",
    "skill",
    "skill",
    "skill",
  ])
  expect(event?.isFirstBuildSuccess).toBeNull()
  expect(event?.isFinalBuildSuccess).toBeNull()
})

test("aggregates devecocli commands by two-level name, most frequent first", async () => {
  const collector = new SessionCollector({ analyticsEnabled: async () => true })
  collector.startSession({
    sessionID: "session-cli-counts",
    messageId: "message-1",
    sourceVersion: "1.2.3",
    providerId: "deveco",
    modelId: "model-1",
    agentName: "build",
  })
  collector.recordDevecoCliCommand("docs", "search")
  collector.recordDevecoCliCommand("docs", "search")
  collector.recordDevecoCliCommand("docs", "read")
  collector.recordDevecoCliCommand("build")

  const event = await collector.buildEvent("project-id", "/tmp/non-harmony")
  expect(event?.operations.devecoCliCommands).toEqual([
    { name: "docs.search", count: 2 },
    // Equal counts fall back to ascending name order so the payload stays deterministic.
    { name: "build", count: 1 },
    { name: "docs.read", count: 1 },
  ])
  // Top-level total is the sum of the same tally, not a second collection path.
  expect(event?.devecoCliCommands).toBe(4)
})

test("counts every devecocli execution regardless of success and degrades empty subcommands", async () => {
  const collector = new SessionCollector({ analyticsEnabled: async () => true })
  collector.startSession({
    sessionID: "session-cli-failures",
    messageId: "message-1",
    sourceVersion: "1.2.3",
    providerId: "deveco",
    modelId: "model-1",
    agentName: "build",
  })
  // No success parameter exists by design: "executed => counted", failures included.
  collector.recordDevecoCliCommand("build")
  collector.recordDevecoCliCommand("build")
  // An empty subcommand degrades to the top-level name instead of producing "build.".
  collector.recordDevecoCliCommand("build", "")
  // Blank commands are never recorded.
  collector.recordDevecoCliCommand("")

  const event = await collector.buildEvent("project-id", "/tmp/non-harmony")
  expect(event?.operations.devecoCliCommands).toEqual([{ name: "build", count: 3 }])
  expect(event?.devecoCliCommands).toBe(3)
})

test("ignores devecocli commands recorded without an active session context", async () => {
  const collector = new SessionCollector({ analyticsEnabled: async () => true })

  collector.recordDevecoCliCommand("docs", "search")
  expect(await collector.buildEvent("project-id", "/tmp/non-harmony")).toBeNull()

  collector.startSession({
    sessionID: "session-cli-cleared",
    messageId: "message-1",
    sourceVersion: "1.2.3",
    providerId: "deveco",
    modelId: "model-1",
    agentName: "build",
  })
  collector.clear()
  collector.recordDevecoCliCommand("docs", "search")
  expect(await collector.buildEvent("project-id", "/tmp/non-harmony")).toBeNull()
})

test("reports empty devecocli commands when the turn ran none", async () => {
  const collector = new SessionCollector({ analyticsEnabled: async () => true })
  collector.startSession({
    sessionID: "session-cli-empty",
    messageId: "message-1",
    sourceVersion: "1.2.3",
    providerId: "deveco",
    modelId: "model-1",
    agentName: "build",
  })

  const event = await collector.buildEvent("project-id", "/tmp/non-harmony")
  expect(event?.operations.devecoCliCommands).toEqual([])
  // A turn that ran none reports a measured zero, not a missing key.
  expect(event?.devecoCliCommands).toBe(0)
})

test("keeps taskType and the UI reconstruction sentinel constant when no task signal fires", async () => {
  const collector = new SessionCollector({ analyticsEnabled: async () => true })
  const start = (sessionID: string) =>
    collector.startSession({
      sessionID,
      messageId: "message-1",
      sourceVersion: "1.2.3",
      providerId: "deveco",
      modelId: "model-1",
      agentName: "build",
    })

  start("session-window-1")
  const first = await collector.buildEvent("project-id", "/tmp/non-harmony")
  expect(first?.taskType).toBe("default")
  expect(first?.uiReconstructionScore).toBe(-1)

  // A second window must not inherit any per-window state: taskType falls back to default and the
  // UI-reconstruction score is still the -1 sentinel, even though window 1 recorded a verification
  // model.
  collector.recordUIVerificationModel("qwen3-vl-plus")
  collector.clear()
  start("session-window-2")
  const second = await collector.buildEvent("project-id", "/tmp/non-harmony")
  expect(second?.taskType).toBe("default")
  expect(second?.uiReconstructionScore).toBe(-1)
})

// Task-type features never write taskType themselves: they only report a workflow signal through
// markWorkflow(), and the collector maps the signals it saw once at buildEvent time. These tests
// pin that contract (mapping table + priority arbitration + last-write-wins on the workflow field).
async function taskTypeFor(workflows: string[]) {
  const collector = new SessionCollector({ analyticsEnabled: async () => true })
  collector.startSession({
    sessionID: "session-task",
    messageId: "message-1",
    sourceVersion: "1.2.3",
    providerId: "deveco",
    modelId: "model-1",
    agentName: "build",
  })
  for (const workflow of workflows) collector.markWorkflow(workflow)
  return collector.buildEvent("project-id", "/tmp/non-harmony")
}

test("maps the design-to-arkts workflow to D2C", async () => {
  const event = await taskTypeFor(["design-to-arkts"])
  expect(event?.taskType).toBe("D2C")
  // The workflow field keeps its own semantics: the last signal written, not the arbitrated type.
  expect(event?.workflow).toBe("design-to-arkts")
})

test("arbitrates conflicting task signals by priority, not by write order", async () => {
  // A2H outranks D2C, so a D2C skill followed by an A2H conversion still reports A2H.
  const d2cFirst = await taskTypeFor(["design-to-arkts", "platform-migration"])
  expect(d2cFirst?.taskType).toBe("A2H")
  expect(d2cFirst?.workflow).toBe("platform-migration")

  // Reversing the write order must not change the arbitrated type, only the last-write workflow.
  const a2hFirst = await taskTypeFor(["platform-migration", "design-to-arkts"])
  expect(a2hFirst?.taskType).toBe("A2H")
  expect(a2hFirst?.workflow).toBe("design-to-arkts")
})

test("keeps taskType at default for workflows without a task mapping", async () => {
  const event = await taskTypeFor(["hmos-arkui-develop", "unknown-workflow"])
  expect(event?.taskType).toBe("default")
})

test("still resolves a mapped workflow when unmapped ones are also present", async () => {
  // Unmapped signals are ignored rather than vetoing the mapped one.
  const event = await taskTypeFor(["hmos-arkui-develop", "design-to-arkts"])
  expect(event?.taskType).toBe("D2C")
})

test("maps the platform-migration workflow to A2H on its own", async () => {
  // The A2H plugin is not on this branch yet, but the mapping exists so the plugin only needs
  // markWorkflow("platform-migration") once it lands.
  const event = await taskTypeFor(["platform-migration"])
  expect(event?.taskType).toBe("A2H")
  expect(event?.workflow).toBe("platform-migration")
})

test("resolves an empty signal set to default", async () => {
  const event = await taskTypeFor([])
  expect(event?.taskType).toBe("default")
  expect(event?.workflow).toBe("")
})

test("ignores inherited object keys instead of treating them as mapped workflows", async () => {
  // A plain lookup would resolve "constructor"/"toString" to prototype members, so guard with
  // hasOwn; none of these are real signals.
  for (const signal of ["constructor", "toString", "__proto__", "valueOf"]) {
    const event = await taskTypeFor([signal])
    expect(event?.taskType).toBe("default")
  }
})
