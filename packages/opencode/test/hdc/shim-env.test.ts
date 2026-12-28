import { expect, test } from "bun:test"
import net from "node:net"
import path from "node:path"
import { Global } from "@opencode-ai/core/global"
import { HdcShimEnv } from "@/hdc/shim-env"
import { tmpdir } from "../fixture/fixture"

test.each(["PATH", "Path"] as const)("preserves ambient %s in the TUI worker", async (key) => {
  await using tmp = await tmpdir()
  const current = [path.join(tmp.path, "system-bin"), path.join(tmp.path, "node-bin")]
  const result = await shellEnv(tmp.path, { [key]: current.join(path.delimiter) })

  expect(result.PATH.split(path.delimiter)).toEqual([result.bin, ...current])
})

test.each(["PATH", "Path"] as const)("preserves an earlier hook's %s in the TUI worker", async (key) => {
  await using tmp = await tmpdir()
  const current = [path.join(tmp.path, "other-shim"), path.join(tmp.path, "system-bin")]
  const result = await shellEnv(
    tmp.path,
    { Path: path.join(tmp.path, "ambient-bin") },
    { [key]: current.join(path.delimiter) },
  )

  expect(result.PATH.split(path.delimiter)).toEqual([result.bin, ...current])
})

test("shutdown closes the guard server and leaves the shared shim intact", async () => {
  await using tmp = await tmpdir()
  const armed = await HdcShimEnv.ensureHdcGuardShellEnv({
    sessionID: "ses_shutdown_test",
    callID: undefined,
    currentPath: "/usr/bin",
    directory: tmp.path,
  })
  expect(armed).toBeDefined()
  const shimPath = path.join(Global.Path.bin, process.platform === "win32" ? "hdc.cmd" : "hdc")
  expect(await Bun.file(shimPath).exists()).toBe(true)
  const shimContents = await Bun.file(shimPath).text()

  try {
    const endpoint = armed!.DEVECO_CODE_HDC_ENDPOINT
    await HdcShimEnv.shutdownHdcGuard()
    expect(await Bun.file(shimPath).exists()).toBe(true)
    expect(await Bun.file(shimPath).text()).toBe(shimContents)
    const refused = await Promise.race([
      new Promise<boolean>((resolve) => {
        const socket = net.createConnection(endpoint)
        socket.on("connect", () => {
          socket.destroy()
          resolve(false)
        })
        socket.on("error", () => resolve(true))
      }),
      new Promise<boolean>((resolve) => setTimeout(() => resolve(false), 2_000)),
    ])
    expect(refused).toBe(true)
  } finally {
    await HdcShimEnv.shutdownHdcGuard().catch(() => undefined)
  }
})

test("process exits naturally after arming the guard", async () => {
  await using tmp = await tmpdir()
  const script = path.join(tmp.path, "arm-guard.ts")
  await Bun.write(
    script,
    `import { HdcShimEnv } from ${JSON.stringify(new URL("../../src/hdc/shim-env.ts", import.meta.url).href)}
const env = await HdcShimEnv.ensureHdcGuardShellEnv({
  sessionID: "ses_exit_cleanup",
  callID: undefined,
  currentPath: "/usr/bin",
  directory: ${JSON.stringify(tmp.path)},
})
if (!env) process.exit(2)
`,
  )
  const child = Bun.spawn([process.execPath, "run", "--conditions=browser", script], {
    cwd: path.resolve(import.meta.dirname, "../.."),
    env: {
      ...process.env,
      DEVECO_RUNTIME_MODE: "default",
      DEVECO_TEST_HOME: path.join(tmp.path, "home"),
      DEVECO_STORAGE_ROOT: "",
      DEVECO_CONFIG_DIR: "",
      XDG_CONFIG_HOME: path.join(tmp.path, "config"),
      XDG_CACHE_HOME: path.join(tmp.path, "cache"),
      XDG_DATA_HOME: path.join(tmp.path, "data"),
      XDG_STATE_HOME: path.join(tmp.path, "state"),
    },
    stdout: "pipe",
    stderr: "pipe",
    timeout: 10_000,
  })
  const [code, stderr] = await Promise.all([child.exited, new Response(child.stderr).text()])
  if (code !== 0) throw new Error(`guard child exited ${code}: ${stderr}`)
  const shimPath = path.join(tmp.path, "cache", "deveco", "bin", process.platform === "win32" ? "hdc.cmd" : "hdc")
  expect(await Bun.file(shimPath).exists()).toBe(true)
}, 15_000)

async function shellEnv(directory: string, ambient: Record<string, string>, upstream = {}) {
  const worker = new Worker(
    `data:text/javascript,${encodeURIComponent(`
      import { HdcGuardEnvPlugin } from ${JSON.stringify(new URL("../../src/plugin/hdc-guard-env.ts", import.meta.url).href)};
      import { Global } from "@opencode-ai/core/global";
      const hooks = await HdcGuardEnvPlugin({});
      const output = { env: ${JSON.stringify(upstream)} };
      await hooks["shell.env"]({ cwd: ${JSON.stringify(directory)}, directory: ${JSON.stringify(directory)}, sessionID: "ses_path_test" }, output);
      if (!output.env.DEVECO_CODE_HDC_ENDPOINT) throw new Error("HDC guard did not initialize");
      postMessage({ PATH: output.env.PATH, bin: Global.Path.bin });
    `)}`,
    {
      // Explicit env matches createTuiWorker: Windows keys become case-sensitive.
      env: {
        ...Object.fromEntries(Object.entries(process.env).filter(([key]) => key.toLowerCase() !== "path")),
        DEVECO_RUNTIME_MODE: "default",
        DEVECO_TEST_HOME: path.join(directory, "home"),
        DEVECO_STORAGE_ROOT: "",
        DEVECO_CONFIG_DIR: "",
        XDG_CONFIG_HOME: path.join(directory, "config"),
        XDG_CACHE_HOME: path.join(directory, "cache"),
        XDG_DATA_HOME: path.join(directory, "data"),
        XDG_STATE_HOME: path.join(directory, "state"),
        ...ambient,
      },
    },
  )
  try {
    return await new Promise<{ PATH: string; bin: string }>((resolve, reject) => {
      worker.onmessage = (event) => resolve(event.data)
      worker.onerror = (event) => reject(new Error(event.message))
    })
  } finally {
    await worker.terminate()
  }
}
