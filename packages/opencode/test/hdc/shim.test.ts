import { describe, expect, test } from "bun:test"
import net from "node:net"
import { resolveHdcShimLauncher } from "../../src/hdc/launcher"
import { HdcIpcServer } from "../../src/hdc/ipc-server"
import { HdcProtocol } from "../../src/hdc/protocol"

// Regression tests for the shim's response-frame reader. A response
// frame larger than one transport delivery (macOS UDS splits around
// 8KB) arrives as several socket data events; the shim must buffer
// the partial frame and return to the event loop instead of spinning
// synchronously on the same buffer (AR-HDC-SEC1-003).

async function startSplittingGuardServer(output: string, exitCode: number) {
  const server = net.createServer((socket) => {
    socket.on("error", () => {})
    socket.on("data", () => {})
    const frame = HdcProtocol.encodeFrame({ type: "stdout", data: Buffer.from(output, "utf-8").toString("base64") })
    const split = Math.floor(frame.length / 2)
    socket.write(frame.subarray(0, split))
    // The delayed second half guarantees two separate data events,
    // so the shim always observes a partial frame first.
    setTimeout(() => {
      socket.write(frame.subarray(split))
      socket.write(HdcProtocol.encodeFrame({ type: "exit", code: exitCode }))
    }, 50)
  })
  const endpoint =
    process.platform === "win32"
      ? `\\\\.\\pipe\\deveco-shim-test-${process.pid}-${Date.now()}`
      : `${process.env.TMPDIR ?? "/tmp"}/deveco-shim-test-${process.pid}-${Date.now()}.sock`
  await new Promise<void>((resolve) => server.listen(endpoint, resolve))
  return { server, endpoint }
}

async function runShim(endpoint: string, argv: string[]) {
  const child = Bun.spawn([...resolveHdcShimLauncher(), "__hdc-shim", "--", ...argv], {
    env: {
      ...process.env,
      DEVECO_CODE_HDC_ENDPOINT: endpoint,
      DEVECO_CODE_HDC_TOKEN: "test-token",
      DEVECO_CODE_HDC_SESSION: "ses_shim_split_frame",
    },
    stdin: "ignore",
    stdout: "pipe",
    stderr: "pipe",
    timeout: 10_000,
  })
  const [exitCode, stdout, stderr] = await Promise.all([
    child.exited,
    Bun.readableStreamToText(child.stdout),
    Bun.readableStreamToText(child.stderr),
  ])
  return { exitCode, stdout, stderr }
}

describe("HDC shim response frame reader", () => {
  test("reassembles a stdout frame split across socket data events", async () => {
    // ~12KB body: larger than a single UDS/TCP delivery, mirroring
    // `hdc -h` (~10KB base64) on macOS.
    const output = `hdc help line\n`.repeat(850)
    const { server, endpoint } = await startSplittingGuardServer(output, 0)
    try {
      const result = await runShim(endpoint, ["-h"])
      expect(result.exitCode).toBe(0)
      expect(result.stdout).toBe(output)
      expect(result.stderr).toBe("")
    } finally {
      server.close()
    }
  })

  test("reaches a non-zero exit code after a split stdout frame", async () => {
    const output = "partial then failing\n".repeat(600)
    const { server, endpoint } = await startSplittingGuardServer(output, 3)
    try {
      const result = await runShim(endpoint, ["shell", "cat", "big-file"])
      expect(result.exitCode).toBe(3)
      expect(result.stdout).toBe(output)
    } finally {
      server.close()
    }
  })
})

describe("HDC shim lifecycle", () => {
  test("exits when the guard server closes during a pending request", async () => {
    let started!: () => void
    const requestStarted = new Promise<void>((resolve) => {
      started = resolve
    })
    const server = await HdcIpcServer.startHdcIpcServer(
      (ctx) =>
        new Promise<number>((resolve) => {
          started()
          ctx.signal.addEventListener("abort", () => resolve(1))
        }),
    )
    const child = Bun.spawn([...resolveHdcShimLauncher(), "__hdc-shim", "--", "list", "targets"], {
      env: {
        ...process.env,
        DEVECO_CODE_HDC_ENDPOINT: server.endpoint,
        DEVECO_CODE_HDC_TOKEN: server.token,
        DEVECO_CODE_HDC_SESSION: "ses_shim_lifecycle",
      },
      stdin: "ignore",
      stdout: "pipe",
      stderr: "pipe",
      timeout: 10_000,
    })
    try {
      await requestStarted
      await server.close()
      const [exitCode, stderr] = await Promise.all([child.exited, Bun.readableStreamToText(child.stderr)])
      expect(exitCode).toBe(1)
      expect(stderr).toContain("guard_unavailable")
    } finally {
      await server.close().catch(() => undefined)
    }
  })

  test("aborts the request and exits when stdout is closed", async () => {
    let started!: () => void
    const requestStarted = new Promise<void>((resolve) => {
      started = resolve
    })
    let aborted!: () => void
    const requestAborted = new Promise<void>((resolve) => {
      aborted = resolve
    })
    const server = await HdcIpcServer.startHdcIpcServer((ctx) => {
      started()
      const timer = setInterval(() => ctx.emitStdout(Buffer.alloc(64 * 1024, "x")), 5)
      return new Promise<number>((resolve) => {
        ctx.signal.addEventListener("abort", () => {
          clearInterval(timer)
          aborted()
          resolve(1)
        })
      })
    })
    const child = Bun.spawn([...resolveHdcShimLauncher(), "__hdc-shim", "--", "shell", "cat", "big-file"], {
      env: {
        ...process.env,
        DEVECO_CODE_HDC_ENDPOINT: server.endpoint,
        DEVECO_CODE_HDC_TOKEN: server.token,
        DEVECO_CODE_HDC_SESSION: "ses_shim_broken_pipe",
      },
      stdin: "ignore",
      stdout: "pipe",
      stderr: "pipe",
      timeout: 10_000,
    })
    try {
      await requestStarted
      const reader = child.stdout.getReader()
      const first = await reader.read()
      expect(first.done).toBe(false)
      await reader.cancel()
      expect(await child.exited).toBe(1)
      await requestAborted
    } finally {
      if (child.exitCode === null) child.kill()
      await server.close().catch(() => undefined)
    }
  })
})
