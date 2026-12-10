import { describe, expect, test } from "bun:test"
import { shouldInject } from "../../src/plugin/deveco-mcp-guide"

const allowedConfig = {
  permission: {
    "deveco-mcp_codebaseQuery": "allow",
    "deveco-mcp_codebaseMap": "allow",
  },
  agent: {
    build: { prompt: "You are the build agent." },
    debug: { prompt: "You are the debug agent." },
    plan: { prompt: "You are the plan agent." },
    title: { prompt: "Generate a title." },
    summary: { prompt: "Generate a summary." },
    compaction: { prompt: "Summarize the conversation." },
  },
}

const liveStatus = {
  "deveco-mcp": { status: "connected" },
  homegraph: { status: "disabled" },
}

const ready = {
  sessionID: "ses_guide",
  system: ["You are the build agent.\n\n# more prompt"],
  config: allowedConfig,
  status: liveStatus,
}

describe("deveco-mcp guide gate", () => {
  test("injects when both tools are allowed, deveco-mcp is connected and homegraph is off", () => {
    expect(shouldInject(ready)).toBe(true)
    expect(shouldInject({ ...ready, system: ["You are the debug agent."] })).toBe(true)
  })

  test("skips calls without a session id", () => {
    expect(shouldInject({ ...ready, sessionID: undefined })).toBe(false)
  })

  test("the tool names in the prompt do not gate injection", () => {
    expect(shouldInject({ ...ready, system: [...ready.system, "`deveco-mcp_codebaseQuery` answers."] })).toBe(true)
  })

  test("requires both tools to be allowed", () => {
    const onlyQuery = { permission: { "deveco-mcp_codebaseQuery": "allow" } }
    expect(shouldInject({ ...ready, config: onlyQuery })).toBe(false)
  })

  test("wildcard rules open both tools at once", () => {
    expect(shouldInject({ ...ready, config: { permission: { "deveco-mcp_*": "allow" } } })).toBe(true)
    expect(shouldInject({ ...ready, config: { permission: { "*": "allow" } } })).toBe(true)
  })

  test("object-form rules count when they cover every pattern", () => {
    const scoped = {
      permission: {
        "deveco-mcp_codebaseQuery": { "*": "allow" },
        "deveco-mcp_codebaseMap": { "*": "allow" },
      },
    }
    expect(shouldInject({ ...ready, config: scoped })).toBe(true)
    const narrowed = {
      permission: {
        "deveco-mcp_codebaseQuery": { "*": "allow" },
        "deveco-mcp_codebaseMap": { "src/*": "allow" },
      },
    }
    expect(shouldInject({ ...ready, config: narrowed })).toBe(false)
  })

  test("the last matching rule wins", () => {
    const config = { permission: { "*": "allow", "deveco-mcp_codebaseMap": "deny" } }
    expect(shouldInject({ ...ready, config })).toBe(false)
  })

  test("a denied tool is not an enabled tool", () => {
    const denied = { permission: { ...allowedConfig.permission, "deveco-mcp_codebaseMap": "deny" } }
    expect(shouldInject({ ...ready, config: denied })).toBe(false)
  })

  test("agent-scoped tools do not open the gate", () => {
    const scoped = {
      permission: {},
      agent: { build: { prompt: "You are the build agent.", permission: allowedConfig.permission } },
    }
    expect(shouldInject({ ...ready, config: scoped })).toBe(false)
  })

  test("skips while deveco-mcp is not connected", () => {
    expect(shouldInject({ ...ready, status: { ...liveStatus, "deveco-mcp": { status: "disabled" } } })).toBe(false)
    expect(shouldInject({ ...ready, status: { homegraph: { status: "disabled" } } })).toBe(false)
  })

  test("homegraph wins whenever its server is connected", () => {
    expect(shouldInject({ ...ready, status: { ...liveStatus, homegraph: { status: "connected" } } })).toBe(false)
  })

  test("skips the internal helper agents", () => {
    expect(shouldInject({ ...ready, system: ["Generate a title."] })).toBe(false)
    expect(shouldInject({ ...ready, system: ["Generate a summary."] })).toBe(false)
    expect(shouldInject({ ...ready, system: ["Summarize the conversation."] })).toBe(false)
    expect(shouldInject({ ...ready, system: ["Generated a title already, unrelated"] })).toBe(true)
  })

  test("injects for every other agent", () => {
    expect(shouldInject({ ...ready, system: ["You are the plan agent."] })).toBe(true)
    expect(shouldInject({ ...ready, system: ["unrelated system prompt"] })).toBe(true)
  })

  test("skips when a probe failed", () => {
    expect(shouldInject({ ...ready, config: undefined })).toBe(false)
    expect(shouldInject({ ...ready, status: undefined })).toBe(false)
  })
})
