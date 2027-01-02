import { expect, test } from "bun:test"

test("session timer does not install a SIGTERM handler", async () => {
  const moduleUrl = new URL("../../src/context/session-timer.ts", import.meta.url).href
  const proc = Bun.spawn(
    [
      process.execPath,
      "-e",
      `const mod = await import(${JSON.stringify(moduleUrl)}); console.log(JSON.stringify({ sigterm: process.listenerCount("SIGTERM"), flush: typeof mod.flushSessionTimer }))`,
    ],
    { stdout: "pipe", stderr: "pipe" },
  )
  const out = await new Response(proc.stdout).text()
  expect(await proc.exited).toBe(0)
  expect(JSON.parse(out.trim())).toEqual({ sigterm: 0, flush: "function" })
})
