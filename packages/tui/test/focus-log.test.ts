import { expect, test } from "bun:test"
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs"
import os from "node:os"
import path from "node:path"
import { createFocusLog, FOCUS_LOG_MAX_LINES, FOCUS_LOG_MAX_PER_WINDOW, FOCUS_LOG_WINDOW_MS } from "../src/focus-log"

function tempFile() {
  const dir = mkdtempSync(path.join(os.tmpdir(), "deveco-focus-log-"))
  return { dir, file: path.join(dir, "deveco.log"), cleanup: () => rmSync(dir, { recursive: true, force: true }) }
}

test("writes one structured line per transition and ignores repeats", () => {
  const tmp = tempFile()
  try {
    const log = createFocusLog({ file: tmp.file })
    log.record("focused", "source=probe reason=console-owner")
    log.record("focused", "source=probe reason=console-owner")
    log.record("blurred", "source=probe reason=console-owner")

    const lines = readFileSync(tmp.file, "utf8").trimEnd().split("\n")
    expect(lines).toHaveLength(2)
    expect(lines[0]).toMatch(
      new RegExp(`^timestamp="\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}" level=INFO run=tui pid=${process.pid} `),
    )
    expect(lines[0]).toContain('message="attention focus" focus=focused source=probe reason=console-owner')
    expect(lines[1]).toContain("focus=blurred source=probe reason=console-owner")
  } finally {
    tmp.cleanup()
  }
})

test("caps a flood of transitions and reports how many were dropped", () => {
  const tmp = tempFile()
  try {
    let at = 0
    const log = createFocusLog({ file: tmp.file, now: () => at })
    // More transitions than one window allows: only the first N are written.
    for (let i = 0; i < FOCUS_LOG_MAX_PER_WINDOW + 5; i++) {
      log.record(i % 2 === 0 ? "focused" : "blurred", "source=probe")
      at += 10
    }
    let lines = readFileSync(tmp.file, "utf8").trimEnd().split("\n")
    expect(lines).toHaveLength(FOCUS_LOG_MAX_PER_WINDOW)

    // A later transition starts a new window and reports the dropped count.
    at += FOCUS_LOG_WINDOW_MS
    log.record("blurred", "source=probe")
    lines = readFileSync(tmp.file, "utf8").trimEnd().split("\n")
    expect(lines).toHaveLength(FOCUS_LOG_MAX_PER_WINDOW + 1)
    expect(lines.at(-1)).toContain("focus=blurred suppressed=5")
  } finally {
    tmp.cleanup()
  }
})

test("stops after the per-process line cap and says so once", () => {
  const tmp = tempFile()
  try {
    let at = 0
    const log = createFocusLog({ file: tmp.file, now: () => at })
    // Each write lands in a fresh window, so the per-window cap never applies.
    for (let i = 0; i < FOCUS_LOG_MAX_LINES + 5; i++) {
      log.record(i % 2 === 0 ? "focused" : "blurred", "source=probe")
      at += FOCUS_LOG_WINDOW_MS
    }

    const lines = readFileSync(tmp.file, "utf8").trimEnd().split("\n")
    expect(lines).toHaveLength(FOCUS_LOG_MAX_LINES + 1)
    expect(lines.at(-1)).toContain('message="attention log muted"')
  } finally {
    tmp.cleanup()
  }
})

test("swallows filesystem errors so delivery never breaks", () => {
  const tmp = tempFile()
  try {
    // A regular file where the directory should be makes mkdir fail.
    const blocked = path.join(tmp.file, "deveco.log")
    writeFileSync(tmp.file, "occupied")
    const log = createFocusLog({ file: blocked })
    expect(() => log.record("focused", "source=probe")).not.toThrow()
  } finally {
    tmp.cleanup()
  }
})

test("records delivery diagnostics without collapsing repeats", () => {
  const tmp = tempFile()
  try {
    const log = createFocusLog({ file: tmp.file })
    log.diagnostic?.("backend=winrt-shim ok=true event=permission engine=shim")
    log.diagnostic?.("backend=winrt-shim ok=true event=permission engine=shim")

    const lines = readFileSync(tmp.file, "utf8").trimEnd().split("\n")
    expect(lines).toHaveLength(2)
    expect(lines[0]).toContain('message="attention delivery"')
    expect(lines[0]).toContain("backend=winrt-shim ok=true event=permission engine=shim")
  } finally {
    tmp.cleanup()
  }
})

test("delivery diagnostics share the per-window budget with focus lines", () => {
  const tmp = tempFile()
  try {
    let at = 0
    const log = createFocusLog({ file: tmp.file, now: () => at })
    for (let i = 0; i < FOCUS_LOG_MAX_PER_WINDOW + 2; i++) log.diagnostic?.("backend=osascript ok=true")

    let lines = readFileSync(tmp.file, "utf8").trimEnd().split("\n")
    expect(lines).toHaveLength(FOCUS_LOG_MAX_PER_WINDOW)

    // Once the window rolls over, the dropped count is reported on the next
    // line, whichever kind it is.
    at += FOCUS_LOG_WINDOW_MS
    log.record("focused", "source=probe")
    lines = readFileSync(tmp.file, "utf8").trimEnd().split("\n")
    expect(lines.at(-1)).toContain("focus=focused")
    expect(lines.at(-1)).toContain("suppressed=2")
  } finally {
    tmp.cleanup()
  }
})

test("records AUMID notes with their own message tag", () => {
  const tmp = tempFile()
  try {
    const log = createFocusLog({ file: tmp.file })
    log.note?.("result=registered changed=1")
    log.note?.("result=skipped reason=deveco-studio")

    const lines = readFileSync(tmp.file, "utf8").trimEnd().split("\n")
    expect(lines).toHaveLength(2)
    expect(lines[0]).toContain('message="attention aumid"')
    expect(lines[0]).toContain("result=registered changed=1")
    expect(lines[1]).toContain("reason=deveco-studio")
  } finally {
    tmp.cleanup()
  }
})
