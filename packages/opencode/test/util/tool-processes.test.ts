import { expect, test } from "bun:test"
import { spawn } from "node:child_process"
import { terminateTrackedToolProcesses, trackToolProcess } from "../../src/util/tool-processes"

const detached = process.platform !== "win32"

function sleeper() {
  const proc = spawn(process.execPath, ["-e", "setInterval(() => {}, 1000)"], {
    stdio: "ignore",
    detached,
  })
  const exited = new Promise<number | null>((resolve) => proc.once("exit", (code) => resolve(code)))
  return { proc, exited }
}

function alive(pid: number) {
  try {
    process.kill(pid, 0)
    return true
  } catch {
    return false
  }
}

test("kills tracked detached process groups on shutdown", async () => {
  const { proc, exited } = sleeper()
  trackToolProcess(proc.pid!, detached)
  await terminateTrackedToolProcesses()
  const code = await Promise.race([exited, new Promise<"timeout">((r) => setTimeout(() => r("timeout"), 3000))])
  expect(code).not.toBe("timeout")
  expect(alive(proc.pid!)).toBe(false)
})

test("forgetting a process leaves it running", async () => {
  const { proc } = sleeper()
  const untrack = trackToolProcess(proc.pid!, detached)
  untrack()
  await terminateTrackedToolProcesses()
  await Bun.sleep(100)
  expect(alive(proc.pid!)).toBe(true)
  proc.kill("SIGKILL")
  await new Promise((resolve) => proc.once("exit", resolve))
})
