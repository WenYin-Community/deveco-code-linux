import { expect, test } from "bun:test"
import fs from "node:fs/promises"
import os from "node:os"
import path from "node:path"

// Project Skills committed to .deveco/skills must also load in DevEco Studio
// mode. The mode comes from DEVECO_RUNTIME_MODE at module load, so the
// scenario runs in a child process and is asserted from the statuses dump.
test("discovers project .deveco/skills in deveco-studio mode", async () => {
  const root = await fs.mkdtemp(path.join(os.tmpdir(), "deveco-skill-studio-"))
  try {
    await fs.mkdir(path.join(root, "project"), { recursive: true })
    const project = await fs.realpath(path.join(root, "project"))
    const skillDir = path.join(project, ".deveco", "skills", "studio-project-skill")
    await fs.mkdir(skillDir, { recursive: true })
    await Bun.write(
      path.join(skillDir, "SKILL.md"),
      "---\nname: studio-project-skill\ndescription: A project Skill committed to the repository.\n---\n\n# Studio Project Skill\n",
    )
    // A git root keeps worktree discovery inside the project (tmpdirScoped pattern).
    for (const args of [
      ["init"],
      ["config", "core.fsmonitor", "false"],
      ["config", "commit.gpgsign", "false"],
      ["config", "user.email", "test@opencode.test"],
      ["config", "user.name", "Test"],
      ["commit", "--allow-empty", "-m", "root commit"],
    ]) {
      const proc = Bun.spawn(["git", ...args], { cwd: project, stdout: "pipe", stderr: "pipe" })
      const code = await proc.exited
      if (code !== 0) throw new Error(`git ${args[0]} failed: ${await new Response(proc.stderr).text()}`)
    }

    const output = path.join(root, "statuses.json")
    const child = Bun.spawn(
      [
        process.execPath,
        "run",
        "--conditions=browser",
        path.join(import.meta.dir, "../fixture/studio-skill-statuses-worker.ts"),
        project,
        output,
      ],
      {
        env: {
          ...process.env,
          DEVECO_RUNTIME_MODE: "deveco-studio",
          DEVECO_STORAGE_ROOT: path.join(root, "storage"),
          DEVECO_TEST_HOME: path.join(root, "home"),
          DEVECO_DISABLE_ANALYTICS: "1",
          DEVECO_DISABLE_DEFAULT_PLUGINS: "1",
        },
        stdout: "pipe",
        stderr: "pipe",
      },
    )
    const killTimer = setTimeout(() => child.kill(), 90_000)
    try {
      const [exitCode, stdout, stderr] = await Promise.all([
        child.exited,
        new Response(child.stdout).text(),
        new Response(child.stderr).text(),
      ])
      if (exitCode !== 0) throw new Error(`studio-mode worker failed (${exitCode}): ${stderr || stdout}`)
    } finally {
      clearTimeout(killTimer)
      child.kill()
    }

    const statuses = JSON.parse(await Bun.file(output).text()) as Array<{ name: string; scope: string; location: string }>
    expect(statuses.find((item) => item.name === "studio-project-skill")).toMatchObject({
      scope: "project",
      location: path.join(project, ".deveco", "skills", "studio-project-skill", "SKILL.md"),
    })
  } finally {
    await fs.rm(root, { recursive: true, force: true })
  }
}, 120_000)
