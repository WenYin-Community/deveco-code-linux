import path from "path"
import fs from "fs/promises"
import { fileURLToPath } from "url"
import { Effect } from "effect"
import type { FSUtil } from "@opencode-ai/core/fs-util"
import { Global } from "@opencode-ai/core/global"
import { InstallationPackage, InstallationScope, InstallationVersion } from "@opencode-ai/core/installation/version"
import { Runtime } from "@opencode-ai/core/runtime"

type EmbeddedSkillFile = string | { encoding: "base64"; content: string }

declare const DEVECO_DEFAULT_SKILLS: Record<string, Record<string, EmbeddedSkillFile>> | undefined
declare const DEVECO_DEFAULT_SKILLS_HASH: string | undefined

/**
 * Dev-mode fallback: read skills from resources/skills/ on disk when the
 * compile-time DEVECO_DEFAULT_SKILLS constant is not injected (i.e. bun dev).
 */
async function loadSkillsFromDisk(): Promise<Record<string, Record<string, string>>> {
  const packageRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..", "..")
  const skillsDir = path.join(packageRoot, "resources", "skills")
  const result: Record<string, Record<string, string>> = {}
  try {
    for (const entry of await fs.readdir(skillsDir, { withFileTypes: true })) {
      if (!entry.isDirectory()) continue
      const files: Record<string, string> = {}
      const skillPath = path.join(skillsDir, entry.name)
      await walk(skillPath, skillPath, files)
      if (!files["SKILL.md"]) continue
      result[entry.name] = files
    }
  } catch {
    // resources/skills/ may not exist in some installations
  }
  return result
}

async function walk(root: string, current: string, result: Record<string, string>): Promise<void> {
  for (const entry of await fs.readdir(current, { withFileTypes: true })) {
    if (entry.isSymbolicLink() || entry.name === ".DS_Store") continue
    const full = path.join(current, entry.name)
    if (entry.isDirectory()) await walk(root, full, result)
    else result[path.relative(root, full).replaceAll("\\", "/")] = await fs.readFile(full, "utf-8")
  }
}

async function loadDefaultSkills() {
  return typeof DEVECO_DEFAULT_SKILLS !== "undefined" ? DEVECO_DEFAULT_SKILLS : loadSkillsFromDisk()
}

function embeddedSkillsHash(): string | undefined {
  // `typeof` is the only safe read: the define is absent under `bun dev` and in tests.
  return typeof DEVECO_DEFAULT_SKILLS_HASH === "string" ? DEVECO_DEFAULT_SKILLS_HASH : undefined
}

/**
 * Content-aware `.version` marker: a same-version rebuild (hotfix, nightly) must
 * refresh the extracted skills when their embedded content changed. Dev has no
 * injected hash and keeps the plain version, so "local" always re-extracts.
 */
export function versionMarker(version: string, hash: string | undefined = embeddedSkillsHash()): string {
  return hash === undefined ? version : `${version}+${hash}`
}

// npm may launch a nested or hoisted platform binary instead of the main package's copy.
export async function npmSkillDir(version = InstallationVersion, executable = process.execPath) {
  if (Runtime.current.mode !== "default") return
  const root = path.resolve(path.dirname(executable), "..")
  const platform =
    path.basename(root).startsWith("deveco-code-") && path.basename(path.dirname(root)) === `@${InstallationScope}`
  const candidates = platform ? [path.resolve(root, "../../.."), path.resolve(root, "../deveco-code")] : [root]
  for (const host of candidates) {
    const dir = path.join(host, "dist", "skill")
    if (!(await fs.stat(dir).catch(() => undefined))?.isDirectory()) continue
    const pkg = await fs
      .readFile(path.join(host, "package.json"), "utf8")
      .then(JSON.parse)
      .catch(() => undefined)
    if (pkg?.name !== InstallationPackage || pkg.version !== version) continue
    const required: string[] = []
    const workflow = "scripts/workflow.mjs"
    for (const [name, files] of Object.entries(await loadDefaultSkills())) {
      required.push(path.join(dir, name, "SKILL.md"))
      if (Object.hasOwn(files, workflow)) required.push(path.join(dir, name, workflow))
    }
    if (!required.length) return
    const files = await Promise.all(required.map((file) => fs.stat(file).catch(() => undefined)))
    if (files.every((file) => file?.isFile())) return dir
  }
}

export namespace Defaults {
  export const ensure = Effect.fn("Skill.Defaults.ensure")(function* (
    version: string,
    fsys: FSUtil.Interface,
    executable = process.execPath,
  ) {
    const packaged = yield* Effect.promise(() => npmSkillDir(version, executable))
    if (packaged) return packaged
    const dir = path.join(Global.Path.data, "skills")
    const versionFile = path.join(dir, ".version")
    const marker = versionMarker(version)

    // Version match check - skip if already extracted for this version
    const current = yield* Effect.gen(function* () {
      const exists = yield* fsys.existsSafe(versionFile)
      if (!exists) return ""
      const buf = yield* fsys.readFile(versionFile)
      return new TextDecoder().decode(buf)
    }).pipe(Effect.catch(() => Effect.succeed("")))
    if (current === marker && current !== "local") {
      return dir
    }

    yield* Effect.logInfo("extracting default skills", { version })

    // Backup user-installed skills before cleaning built-in skills
    const userSkillBackupDir = path.join(Global.Path.config, "skills")
    yield* Effect.tryPromise(() => fs.readdir(dir, { withFileTypes: true })).pipe(
      Effect.flatMap((entries) =>
        Effect.forEach(
          entries.filter((e) => e.isDirectory()),
          (entry) =>
            Effect.gen(function* () {
              const subVersionFile = path.join(dir, entry.name, ".version")
              const isBuiltin = yield* fsys.existsSafe(subVersionFile)
              if (isBuiltin) return // skip built-in skills
              // Copy user-installed skill to config directory
              const src = path.join(dir, entry.name)
              const dest = path.join(userSkillBackupDir, entry.name)
              yield* Effect.tryPromise(() => fs.cp(src, dest, { recursive: true })).pipe(
                Effect.catch(() => Effect.void),
              )
            }),
          { concurrency: "unbounded" },
        ),
      ),
      Effect.catch(() => Effect.void),
    )

    // Clean up built-in skill subdirectories only, preserving user skills
    const data = yield* Effect.promise(loadDefaultSkills)

    yield* Effect.tryPromise(() => fs.readdir(dir, { withFileTypes: true })).pipe(
      Effect.flatMap((entries) =>
        Effect.forEach(
          entries.filter((e) => e.isDirectory()),
          (entry) =>
            Effect.gen(function* () {
              const subVersionFile = path.join(dir, entry.name, ".version")
              const isBuiltin = yield* fsys.existsSafe(subVersionFile)
              if (!isBuiltin) return
              yield* Effect.tryPromise(() => fs.rm(path.join(dir, entry.name), { recursive: true, force: true })).pipe(
                Effect.catch(() => Effect.void),
              )
            }),
          { concurrency: "unbounded" },
        ),
      ),
      Effect.catch(() => Effect.void),
    )

    // Extract from embedded data

    for (const [skillName, files] of Object.entries(data)) {
      yield* fsys.writeWithDirs(path.join(dir, skillName, ".version"), skillName)
      for (const [fileName, content] of Object.entries(files)) {
        yield* fsys.writeWithDirs(
          path.join(dir, skillName, fileName),
          typeof content === "string" ? content : Uint8Array.from(Buffer.from(content.content, content.encoding)),
        )
      }
    }

    // Write version marker
    yield* fsys.writeWithDirs(versionFile, marker)

    return dir
  })
}
