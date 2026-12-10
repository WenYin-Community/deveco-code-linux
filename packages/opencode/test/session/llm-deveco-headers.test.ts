import { describe, expect, test } from "bun:test"
import { InstallationChannel, InstallationVersion } from "@opencode-ai/core/installation/version"
import { LLMRequestPrep } from "@/session/llm/request"

const deveco = LLMRequestPrep.devecoAffinityHeaders
const development = !["latest", "prod", "beta"].includes(InstallationChannel)
const creditDebug: Record<string, string> = development
  ? { "X-DevEco-Credit-Debug": "deveco-code-tui-debug" }
  : {}

describe("deveco proxy headers", () => {
  test("main agent request carries task, session, client, agent and project headers", () => {
    const headers = deveco({ sessionID: "ses_main", messageID: "msg_abc", agentName: "build" }, "prj_abc")
    expect(headers).toEqual({
      ...creditDebug,
      "x-deveco-project": "prj_abc",
      "x-deveco-session": "ses_main",
      "x-deveco-task": "msg_abc",
      "x-deveco-agent": "build",
      "x-deveco-client": `deveco-code@${InstallationVersion}`,
      "User-Agent": `deveco/${InstallationVersion}`,
    })
  })

  test("development builds bypass credit admission for built-in model requests", () => {
    const headers = deveco({ sessionID: "ses_main", messageID: "msg_abc", agentName: "build" }, undefined)
    if (development) expect(headers["X-DevEco-Credit-Debug"]).toBe("deveco-code-tui-debug")
    else expect(headers).not.toHaveProperty("X-DevEco-Credit-Debug")
  })

  test("no longer emits the legacy x-deveco-request header", () => {
    const headers = deveco({ sessionID: "ses_main", messageID: "msg_abc", agentName: "build" }, undefined)
    expect(headers).not.toHaveProperty("x-deveco-request")
  })

  test("labels the client as deveco-code with the running version", () => {
    const headers = deveco({ sessionID: "ses_main", messageID: "msg_abc", agentName: "build" }, undefined)
    expect(headers["x-deveco-client"]).toMatch(/^deveco-code@\S+$/)
    expect(headers["x-deveco-client"]).toBe(`deveco-code@${InstallationVersion}`)
    expect(["cli", "intellij", "desktop", "acp"]).not.toContain(headers["x-deveco-client"])
  })

  test("subagent request points x-deveco-parent-session at the spawning session", () => {
    const headers = deveco(
      { sessionID: "ses_child", parentSessionID: "ses_main", messageID: "msg_abc", agentName: "explore" },
      undefined,
    )
    expect(headers["x-deveco-session"]).toBe("ses_child")
    expect(headers["x-deveco-parent-session"]).toBe("ses_main")
  })

  test("main agent request omits the parent session header", () => {
    const headers = deveco({ sessionID: "ses_main", messageID: "msg_abc", agentName: "build" }, undefined)
    expect(headers).not.toHaveProperty("x-deveco-parent-session")
  })

  test("omits the project header when the project is unknown", () => {
    const headers = deveco({ sessionID: "ses_main", messageID: "msg_abc", agentName: "build" }, undefined)
    expect(headers).not.toHaveProperty("x-deveco-project")
  })

  test("derives x-deveco-agent from the request agent name", () => {
    for (const agentName of ["build", "compaction", "title", "summary", "explore", "memory"]) {
      const headers = deveco({ sessionID: "ses_main", messageID: "msg_abc", agentName }, undefined)
      expect(headers["x-deveco-agent"]).toBe(agentName)
    }
  })

  test("encodes non-ASCII agent names so Headers accepts the value", () => {
    const headers = deveco({ sessionID: "ses_main", messageID: "msg_abc", agentName: "标题代理" }, undefined)
    expect(headers["x-deveco-agent"]).toBe(encodeURIComponent("标题代理"))
    expect(decodeURIComponent(headers["x-deveco-agent"]!)).toBe("标题代理")
    expect(() => new Headers(headers)).not.toThrow()
  })
})
