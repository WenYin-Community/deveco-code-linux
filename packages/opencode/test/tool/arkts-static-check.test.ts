import { describe, expect, test } from "bun:test"
import { claimQuestionBudget, parseCheckOutput, resetQuestionBudget } from "@/tool/arkts_static_check"

const TIMEOUT = 20_000

describe("arkts_static_check.parseCheckOutput", () => {
  test("success on stdout goes to ok", () => {
    const result = parseCheckOutput({
      stdout: "No errors found in 1 file(s).",
      stderr: "",
      exitCode: 0,
      timeoutMs: TIMEOUT,
    })
    expect(result.status).toBe("ok")
  })

  test("diagnostics on stderr with ANSI codes are extracted as errors", () => {
    const stderr = [
      "\x1b[31mArkTS check found 1 error(s):\x1b[39m",
      "\x1b[31msnippet.ets:6:7 - error: Cannot find name 'NotExistComponent'.\x1b[39m",
    ].join("\r\n")
    const result = parseCheckOutput({ stdout: "", stderr, exitCode: 1, timeoutMs: TIMEOUT })
    expect(result.status).toBe("errors")
    if (result.status === "errors") {
      expect(result.diagnostics).toHaveLength(1)
      expect(result.diagnostics[0]).toBe("snippet.ets:6:7 - error: Cannot find name 'NotExistComponent'.")
    }
  })

  test("multiple diagnostics with rule suffixes are all extracted", () => {
    const stderr = [
      "ArkTS check found 3 error(s):",
      "snippet.ets:18:7 - error: The struct 'Counter' cannot have the same name as the built-in component 'Counter'. (struct-name-builtin-collision)",
      "snippet.ets:18:8 - error: Cannot redeclare block-scoped variable 'Counter'.",
      "snippet.ets:18:8 - error: The struct name cannot contain reserved tag name: 'Counter'.",
    ].join("\n")
    const result = parseCheckOutput({ stdout: "", stderr, exitCode: 1, timeoutMs: TIMEOUT })
    expect(result.status).toBe("errors")
    if (result.status === "errors") {
      expect(result.diagnostics).toHaveLength(3)
      expect(result.diagnostics[0]).toContain("struct-name-builtin-collision")
    }
  })

  test("a killed checker is never reported as passed", () => {
    const timedOut = parseCheckOutput({
      stdout: "No errors found in 1 file(s).",
      stderr: "",
      exitCode: 0,
      timedOut: true,
      timeoutMs: TIMEOUT,
    })
    expect(timedOut.status).toBe("failed")

    const signalled = parseCheckOutput({
      stdout: "No errors found in 1 file(s).",
      stderr: "",
      exitCode: 0,
      signal: "SIGTERM",
      timeoutMs: TIMEOUT,
    })
    expect(signalled.status).toBe("failed")
  })

  test("diagnostics with an absolute path containing spaces are extracted", () => {
    const stderr = [
      "ArkTS check found 1 error(s):",
      "/tmp/ask check/w1/snippet.ets:6:7 - error: Cannot find name 'NotExistComponent'.",
    ].join("\r\n")
    const result = parseCheckOutput({ stdout: "", stderr, exitCode: 1, timeoutMs: TIMEOUT })
    expect(result.status).toBe("errors")
    if (result.status === "errors") {
      expect(result.diagnostics).toHaveLength(1)
      expect(result.diagnostics[0]).toContain("snippet.ets:6:7 - error: Cannot find name 'NotExistComponent'.")
    }
  })

  test("null exit code is a timeout failure", () => {
    const result = parseCheckOutput({ stdout: "", stderr: "", exitCode: null, timeoutMs: TIMEOUT })
    expect(result.status).toBe("failed")
    if (result.status === "failed") {
      expect(result.stderr).toContain("timed out after 20s")
    }
  })

  test("nonzero exit without parseable diagnostics is a checker failure", () => {
    const result = parseCheckOutput({
      stdout: "",
      stderr: "Error: Not in a valid Harmony project directory",
      exitCode: 1,
      timeoutMs: TIMEOUT,
    })
    expect(result.status).toBe("failed")
    if (result.status === "failed") {
      expect(result.stderr).toContain("Not in a valid Harmony project directory")
    }
  })

  test("nonzero exit with an errors header but zero diagnostic lines is a failure, not errors", () => {
    const result = parseCheckOutput({
      stdout: "",
      stderr: "ArkTS check found 1 error(s):",
      exitCode: 1,
      timeoutMs: TIMEOUT,
    })
    expect(result.status).toBe("failed")
  })
})

describe("arkts_static_check.questionBudget", () => {
  test("allows one check per question and refuses a second one", () => {
    resetQuestionBudget()
    expect(claimQuestionBudget("ses_1:msg_1")).toBe(true)
    expect(claimQuestionBudget("ses_1:msg_1")).toBe(false)
    expect(claimQuestionBudget("ses_1:msg_2")).toBe(true)
    resetQuestionBudget()
  })
})
