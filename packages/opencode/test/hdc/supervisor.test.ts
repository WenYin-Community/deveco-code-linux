import { afterAll, beforeAll, describe, expect, test } from "bun:test"
import fs from "node:fs/promises"
import os from "node:os"
import path from "node:path"
import { Global } from "@opencode-ai/core/global"
import { HdcExecutor } from "../../src/hdc/executor"

// The real hdc is replaced with a copy of the Bun executable: it can run a
// `-e` script and behaves like a native executable on Windows too.
let fake: { home: string; clean: () => Promise<void> }

beforeAll(async () => {
  const home = await fs.mkdtemp(path.join(os.tmpdir(), "deveco-hdc-supervisor-"))
  await fs.writeFile(path.join(home, "product-info.json"), JSON.stringify({ version: "6.0.0" }))
  const nodeDir = process.platform === "win32" ? path.join(home, "tools", "node") : path.join(home, "tools", "node", "bin")
  await fs.mkdir(nodeDir, { recursive: true })
  await fs.writeFile(path.join(nodeDir, process.platform === "win32" ? "node.exe" : "node"), "")
  const toolchains = path.join(home, "sdk", "default", "openharmony", "toolchains")
  await fs.mkdir(toolchains, { recursive: true })
  const bin = path.join(toolchains, process.platform === "win32" ? "hdc.exe" : "hdc")
  await fs.copyFile(process.execPath, bin)
  if (process.platform !== "win32") await fs.chmod(bin, 0o755)
  fake = {
    home,
    clean: () =>
      fs.rm(home, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 }).catch(() => undefined),
  }
})

afterAll(async () => {
  await fake?.clean()
})

function isAlive(pid: number): boolean {
  try {
    process.kill(pid, 0)
    return true
  } catch {
    return false
  }
}

async function waitFor<T>(read: () => Promise<T | undefined> | T | undefined, label: string, timeoutMs = 10_000): Promise<T> {
  const deadline = Date.now() + timeoutMs
  while (Date.now() < deadline) {
    const value = await read()
    if (value !== undefined) return value
    await Bun.sleep(25)
  }
  throw new Error(`timed out waiting for ${label}`)
}

async function waitForDead(pid: number, timeoutMs = 10_000): Promise<void> {
  await waitFor(() => (isAlive(pid) ? undefined : true), `process ${pid} to exit`, timeoutMs)
}

async function readPid(file: string): Promise<number | undefined> {
  const text = await Bun.file(file).text().catch(() => undefined)
  const pid = Number(text?.trim())
  return Number.isInteger(pid) && pid > 0 ? pid : undefined
}

describe("hdc supervisor", () => {
  test("execHdc runs the real hdc through the supervisor and mirrors output/exit", async () => {
    process.env.DEVECO_HOME = fake.home
    try {
      let stdout = ""
      let stderr = ""
      const code = await HdcExecutor.execHdc({
        argv: ["-e", "console.log('supervised output'); console.error('supervised error'); process.exit(3)"],
        onStdout: (chunk) => {
          stdout += chunk.toString("utf8")
        },
        onStderr: (chunk) => {
          stderr += chunk.toString("utf8")
        },
      })
      expect(code).toBe(3)
      expect(stdout).toContain("supervised output")
      expect(stderr).toContain("supervised error")
    } finally {
      delete process.env.DEVECO_HOME
    }
  })

  test("execHdc forwards stdinBridge writes through the supervisor", async () => {
    process.env.DEVECO_HOME = fake.home
    try {
      const bridge = HdcExecutor.createStdinSink()
      bridge.sink.write(Buffer.from("hello "))
      bridge.sink.write(Buffer.from("world"))
      bridge.sink.end()
      let stdout = ""
      const code = await HdcExecutor.execHdc({
        argv: [
          "-e",
          "let input = ''; process.stdin.setEncoding('utf8'); process.stdin.on('data', (d) => { input += d }); process.stdin.on('end', () => { console.log('received:' + input) })",
        ],
        onStdout: (chunk) => {
          stdout += chunk.toString("utf8")
        },
        onStderr: () => {},
        stdinBridge: bridge,
      })
      expect(code).toBe(0)
      expect(stdout).toContain("received:hello world")
    } finally {
      delete process.env.DEVECO_HOME
    }
  })

  test("execHdc passes only the scrubbed environment through the supervisor", async () => {
    process.env.DEVECO_HOME = fake.home
    const pathKey = process.platform === "win32" ? "Path" : "PATH"
    const originalPath = process.env[pathKey]
    const originalToken = process.env.DEVECO_CODE_HDC_TOKEN
    process.env.DEVECO_CODE_HDC_TOKEN = "must-not-leak"
    process.env[pathKey] = `${Global.Path.bin}${path.delimiter}${originalPath ?? ""}`
    try {
      let stdout = ""
      const code = await HdcExecutor.execHdc({
        argv: [
          "-e",
          [
            "const leaked = Object.keys(process.env).filter((key) => key.toUpperCase().startsWith('DEVECO_CODE_HDC_'));",
            `const sep = ${JSON.stringify(path.delimiter)};`,
            `const pathHasBin = (process.env.PATH ?? process.env.Path ?? '').split(sep).some((entry) => entry === ${JSON.stringify(Global.Path.bin)});`,
            "console.log(JSON.stringify({ leaked, pathHasBin }));",
          ].join(" "),
        ],
        onStdout: (chunk) => {
          stdout += chunk.toString("utf8")
        },
        onStderr: () => {},
      })
      expect(code).toBe(0)
      expect(JSON.parse(stdout)).toEqual({ leaked: [], pathHasBin: false })
    } finally {
      delete process.env.DEVECO_HOME
      if (originalPath === undefined) delete process.env[pathKey]
      else process.env[pathKey] = originalPath
      if (originalToken === undefined) delete process.env.DEVECO_CODE_HDC_TOKEN
      else process.env.DEVECO_CODE_HDC_TOKEN = originalToken
    }
  })

  test("aborting execHdc terminates the supervised hdc", async () => {
    process.env.DEVECO_HOME = fake.home
    const dir = await fs.mkdtemp(path.join(os.tmpdir(), "deveco-hdc-supervisor-abort-"))
    const hdcPidFile = path.join(dir, "hdc.pid")
    const controller = new AbortController()
    try {
      const pending = HdcExecutor.execHdc({
        argv: [
          "-e",
          `const fs = require("node:fs"); fs.writeFileSync(${JSON.stringify(hdcPidFile)}, String(process.pid)); setInterval(() => {}, 1000);`,
        ],
        signal: controller.signal,
        onStdout: () => {},
        onStderr: () => {},
      })
      const hdcPid = await waitFor(() => readPid(hdcPidFile), "fake hdc to start")
      controller.abort()
      await expect(pending).rejects.toMatchObject({ reasonCode: "cancelled" })
      await waitForDead(hdcPid)
    } finally {
      delete process.env.DEVECO_HOME
      await fs.rm(dir, { recursive: true, force: true })
    }
  })

  test("killing the guard host also terminates its real hdc child", async () => {
    const dir = await fs.mkdtemp(path.join(os.tmpdir(), "deveco-hdc-supervisor-host-"))
    const hdcPidFile = path.join(dir, "hdc.pid")
    const hostScript = path.join(dir, "host.ts")
    const hdcScript = [
      'const fs = require("node:fs");',
      `fs.writeFileSync(${JSON.stringify(hdcPidFile)}, String(process.pid));`,
      "setInterval(() => {}, 1000);",
    ].join(" ")
    await Bun.write(
      hostScript,
      [
        `const { HdcExecutor } = await import(${JSON.stringify(new URL("../../src/hdc/executor.ts", import.meta.url).href)})`,
        `void HdcExecutor.execHdc({ argv: ["-e", ${JSON.stringify(hdcScript)}], onStdout() {}, onStderr() {} }).catch((error) => {`,
        "  console.error(error)",
        "  process.exit(1)",
        "})",
      ].join("\n"),
    )

    const host = Bun.spawn([process.execPath, "run", "--conditions=browser", hostScript], {
      cwd: path.resolve(import.meta.dirname, "../.."),
      env: { ...process.env, DEVECO_HOME: fake.home },
      stdin: "ignore",
      stdout: "pipe",
      stderr: "pipe",
      timeout: 20_000,
    })
    let hdcPid: number | undefined
    try {
      hdcPid = await waitFor(() => readPid(hdcPidFile), "fake hdc to start")
      expect(isAlive(hdcPid)).toBe(true)
      process.kill(host.pid, "SIGKILL")
      await host.exited
      await waitForDead(hdcPid)
    } finally {
      if (host.exitCode === null) host.kill("SIGKILL")
      if (hdcPid && isAlive(hdcPid)) process.kill(hdcPid, "SIGKILL")
      await fs.rm(dir, { recursive: true, force: true })
    }
  })
})
