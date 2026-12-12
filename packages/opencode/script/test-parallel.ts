#!/usr/bin/env bun
import path from "path"

const dir = path.resolve(import.meta.dirname, "..")
process.chdir(dir)

// Measured wall-clock weights (seconds) from a full --isolate run; used to
// balance shards so one bucket doesn't inherit every slow integration file.
const weights: Record<string, number> = {
  "test/provider/provider.test.ts": 465,
  "test/control-plane/workspace.test.ts": 133,
  "test/server/httpapi-session.test.ts": 95,
  "test/snapshot/snapshot.test.ts": 95,
  "test/agent/agent.test.ts": 80,
  "test/server/httpapi-provider.test.ts": 71,
  "test/session/processor.test.ts": 66,
  "test/provider/amazon-bedrock.test.ts": 63,
  "test/server/httpapi-sdk.test.ts": 57,
  "test/tool/registry.test.ts": 54,
  "test/session/debug-state.test.ts": 52,
  "test/project/worktree.test.ts": 51,
  "test/tool/task.test.ts": 51,
  "test/session/prompt.test.ts": 50,
  "test/tool/shell.test.ts": 49,
  "test/server/httpapi-workspace.test.ts": 45,
  "test/session/processor-effect.test.ts": 41,
  "test/tool/edit.test.ts": 40,
  "test/project/project.test.ts": 40,
  "test/server/session-messages.test.ts": 33,
  "test/tool/apply_patch.test.ts": 32,
  "test/session/compaction.test.ts": 31,
  "test/server/httpapi-instance-context.test.ts": 30,
  "test/cli/run/goal-process.test.ts": 29,
  "test/tool/read.test.ts": 29,
  "test/server/httpapi-schema-error-body.test.ts": 28,
  "test/tool/write.test.ts": 27,
  "test/session/llm.test.ts": 26,
  "test/permission/next.test.ts": 25,
  "test/plugin/analytics/code-attribution/tracker.test.ts": 25,
  "test/server/httpapi-experimental.test.ts": 24,
  "test/server/httpapi-instance.test.ts": 22,
  "test/server/session-actions.test.ts": 22,
  "test/provider/digitalocean.test.ts": 21,
  "test/skill/skill.test.ts": 21,
  "test/server/session-select.test.ts": 21,
  "test/server/httpapi-v2-pty.test.ts": 20,
  "test/project/instance-bootstrap.test.ts": 20,
  "test/plugin/analytics/d2a-controller.test.ts": 20,
  "test/server/httpapi-pty.test.ts": 19,
}

const glob = process.env.DEVECO_TEST_GLOB ?? "test/**/*.test.{ts,tsx}"
const files = [...new Bun.Glob(glob).scanSync(".")].sort()
if (files.length === 0) throw new Error(`no test files matched: ${glob}`)
const shardCount = Math.max(1, Math.min(Number(process.env.DEVECO_TEST_SHARDS ?? 4) || 4, files.length))
const buckets = Array.from({ length: shardCount }, () => ({ weight: 0, files: [] as string[] }))
for (const file of files.sort((a, b) => (weights[b] ?? 1) - (weights[a] ?? 1))) {
  const bucket = buckets.reduce((min, item) => (item.weight < min.weight ? item : min))
  bucket.files.push(file)
  bucket.weight += weights[file] ?? 1
}

const children = buckets.map((bucket) =>
  Bun.spawn(
    [
      "bun",
      "test",
      "--isolate",
      "--max-concurrency=4",
      "--timeout",
      // heavy live-server tests (httpapi-sdk: real server + git init) take ~77s on
      // slow CI runners regardless of shard count; 180s gives ~2.3x headroom.
      "180000",
      "--only-failures",
      ...bucket.files.map((file) => `./${file}`),
    ],
    {
      cwd: dir,
      stdout: "pipe",
      stderr: "pipe",
    },
  ),
)
const shutdown = () => children.forEach((child) => child.kill())
process.on("SIGINT", shutdown)
process.on("SIGTERM", shutdown)

const outputs: string[][] = children.map(() => [])
const decoder = new TextDecoder()
const pump = async (stream: ReadableStream<Uint8Array>, shard: number) => {
  const reader = stream.getReader()
  let buffer = ""
  while (true) {
    const { done, value } = await reader.read()
    if (done) break
    buffer += decoder.decode(value, { stream: true })
    const lines = buffer.split("\n")
    buffer = lines.pop() ?? ""
    for (const line of lines) {
      outputs[shard].push(line)
      process.stdout.write(`[shard ${shard + 1}] ${line}\n`)
    }
  }
  if (buffer) {
    outputs[shard].push(buffer)
    process.stdout.write(`[shard ${shard + 1}] ${buffer}\n`)
  }
}

const results = await Promise.all(
  children.map(async (child, shard) => {
    await Promise.all([pump(child.stdout, shard), pump(child.stderr, shard)])
    const code = await child.exited
    // bun's exit code is unreliable in both directions (nonzero after a clean
    // run, zero with failures); trust the "N fail" summary when it exists.
    const summary = outputs[shard].findLast((line) => /^\s*\d+ fail$/.test(line))
    return summary ? Number(summary.trim().split(" ")[0]) > 0 : code !== 0
  }),
)

await Bun.write(
  "/tmp/deveco-test-stdout.log",
  outputs.flatMap((lines, shard) => lines.map((line) => `[shard ${shard + 1}] ${line}`)).join("\n"),
)
process.exit(results.some(Boolean) ? 1 : 0)
