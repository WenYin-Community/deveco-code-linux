import { createHash } from "node:crypto"
import fs from "node:fs"
import path from "node:path"
import matter from "gray-matter"

export type EmbeddedSkillFile = string | { encoding: "base64"; content: string }
export type SkillFileMap = Record<string, EmbeddedSkillFile>
export type SkillsData = Record<string, SkillFileMap>

/** Extensions embedded as base64 instead of UTF-8 text. */
const BINARY_EXTENSIONS = new Set([".png", ".jpg", ".jpeg", ".gif", ".webp", ".ico", ".bin", ".wasm"])

function isBinary(filePath: string): boolean {
  return BINARY_EXTENSIONS.has(path.extname(filePath).toLowerCase())
}

export async function readSkillFile(filePath: string): Promise<EmbeddedSkillFile> {
  if (isBinary(filePath)) {
    const buf = await fs.promises.readFile(filePath)
    return { encoding: "base64", content: buf.toString("base64") }
  }
  return await fs.promises.readFile(filePath, "utf8")
}

/**
 * Recursively read one skill directory into `{ relPath: content }`.
 * Symlinks and `.DS_Store` are skipped, matching the runtime extractor.
 */
export async function walkSkillDir(skillPath: string): Promise<SkillFileMap> {
  const files: SkillFileMap = {}
  async function recurse(current: string) {
    for (const entry of await fs.promises.readdir(current, { withFileTypes: true })) {
      if (entry.isSymbolicLink() || entry.name === ".DS_Store") continue
      const full = path.join(current, entry.name)
      if (entry.isDirectory()) {
        await recurse(full)
      } else {
        files[path.relative(skillPath, full).replaceAll("\\", "/")] = await readSkillFile(full)
      }
    }
  }
  await recurse(skillPath)
  return files
}

/** Read every skill directory under `resources/skills/`. */
export async function loadResourceSkills(resourcesDir: string): Promise<SkillsData> {
  if (!fs.existsSync(resourcesDir)) return {}
  // Keep incomplete directories so validateSkills can report a missing SKILL.md.
  const dirs = (await fs.promises.readdir(resourcesDir, { withFileTypes: true })).filter((entry) => entry.isDirectory())
  const pairs = await Promise.all(
    dirs.map(
      async (entry) => [entry.name, await walkSkillDir(path.join(resourcesDir, entry.name))] as [string, SkillFileMap],
    ),
  )
  return Object.fromEntries(pairs)
}

export async function stageNpmSkills(host: string) {
  const skills = await loadResourceSkills(path.resolve(import.meta.dirname, "../resources/skills"))
  if (!Object.keys(skills).length) throw new Error("No built-in Skills found to package")
  const problems = validateSkills(skills)
  if (problems.length) throw new Error(problems.join("\n"))
  const paths: string[] = []
  for (const [name, files] of Object.entries(skills)) {
    for (const [file, data] of Object.entries(files)) {
      const relative = `dist/skill/${name}/${file}`
      const bytes = typeof data === "string" ? data : Buffer.from(data.content, data.encoding)
      await Bun.write(path.toNamespacedPath(path.join(host, relative)), bytes)
      paths.push(relative)
    }
  }
  return paths
}

/**
 * Load host-owned skills and replace same-named skills with a host overlay.
 * The plugin build uses this to ship a plugin-specific `customize-deveco`
 * without changing the CLI/TUI build.
 */
export async function loadBuildSkills(
  resourcesDir: string,
  overlayDir?: string,
  requiredOverrides: readonly string[] = [],
): Promise<SkillsData> {
  const skills = await loadResourceSkills(resourcesDir)
  if (!overlayDir) {
    if (requiredOverrides.length > 0) {
      throw new Error(`skill overlay is required for: ${requiredOverrides.join(", ")}`)
    }
    return skills
  }
  const overlay = await loadResourceSkills(overlayDir)
  const names = Object.keys(overlay)
  if (names.length === 0) throw new Error(`skill overlay is empty: ${overlayDir}`)
  const unknown = names.filter((name) => !Object.hasOwn(skills, name))
  if (unknown.length > 0) {
    throw new Error(`skill overlay replaces unknown skills: ${unknown.join(", ")}`)
  }
  const missing = requiredOverrides.filter((name) => !Object.hasOwn(overlay, name))
  if (missing.length > 0) {
    throw new Error(`skill overlay is missing required skills: ${missing.join(", ")}`)
  }
  return { ...skills, ...overlay }
}

/**
 * Stable content fingerprint. Keys and file names are sorted so the digest does
 * not depend on filesystem iteration order; it changes whenever any embedded
 * skill file changes, which is what re-triggers runtime extraction.
 */
export function digestSkills(data: SkillsData): string {
  const canonical = Object.keys(data)
    .sort()
    .map((name) => [
      name,
      Object.keys(data[name])
        .sort()
        .map((file) => [file, data[name][file]]),
    ])
  return createHash("sha256").update(JSON.stringify(canonical)).digest("hex").slice(0, 16)
}

/** Per-skill digest for build logs, so a CLI upgrade can be diffed by eye. */
export function digestSkill(data: SkillFileMap): string {
  const canonical = Object.keys(data)
    .sort()
    .map((file) => [file, data[file]])
  return createHash("sha256").update(JSON.stringify(canonical)).digest("hex").slice(0, 12)
}

const FRONTMATTER_NAME = /^---\r?\n([\s\S]*?)\r?\n---/

function unsafePaths(files: SkillFileMap): string[] {
  return Object.keys(files).filter((file) => file.startsWith("/") || file.split("/").includes(".."))
}

function skillMdPaths(files: SkillFileMap): string[] {
  return Object.keys(files).filter((file) => file === "SKILL.md" || file.endsWith("/SKILL.md"))
}

function hasDescription(frontmatter: string): boolean {
  try {
    const data = matter(`---\n${frontmatter}\n---\n`).data as Record<string, unknown>
    return typeof data.description === "string" && data.description.trim() !== ""
  } catch {
    return false
  }
}

/**
 * Structural checks for embedded skills. Runs at build time so a malformed
 * package fails the build instead of silently disappearing at runtime.
 *
 * `overlays` are companion files (for example FILES.md) layered onto an
 * existing skill; full-skill replacement for another host is handled by
 * `loadBuildSkills` and must carry its own SKILL.md.
 */
export function validateSkills(
  data: SkillsData,
  required: readonly string[] = [],
  overlays: SkillsData = {},
): string[] {
  const problems: string[] = []
  for (const name of required) {
    if (!Object.hasOwn(data, name)) problems.push(`missing required skill "${name}"`)
  }
  for (const [name, files] of Object.entries(data)) {
    const skill = files["SKILL.md"]
    if (typeof skill !== "string") {
      problems.push(`skill "${name}" has no readable SKILL.md`)
      continue
    }
    const match = FRONTMATTER_NAME.exec(skill)
    if (!match) {
      problems.push(`skill "${name}" SKILL.md has no frontmatter`)
      continue
    }
    const declared = /^name:\s*(.+)$/m
      .exec(match[1])?.[1]
      ?.trim()
      .replace(/^["']|["']$/g, "")
    if (declared !== name) {
      problems.push(`skill "${name}" declares frontmatter name "${declared ?? "<none>"}"`)
    }
    if (!hasDescription(match[1])) {
      problems.push(`skill "${name}" has no description`)
    }
    if (skillMdPaths(files).some((file) => file !== "SKILL.md")) {
      problems.push(`skill "${name}" contains a nested SKILL.md`)
    }
    for (const file of unsafePaths(files)) {
      problems.push(`skill "${name}" contains unsafe path "${file}"`)
    }
  }
  for (const [name, files] of Object.entries(overlays)) {
    if (!Object.hasOwn(data, name)) {
      problems.push(`overlay "${name}" matches no built-in skill`)
      continue
    }
    if (Object.keys(files).length === 0) problems.push(`overlay "${name}" is empty`)
    if (skillMdPaths(files).length > 0) {
      problems.push(`overlay "${name}" must not carry SKILL.md (the skill directory owns it)`)
    }
    for (const file of unsafePaths(files)) {
      problems.push(`overlay "${name}" contains unsafe path "${file}"`)
    }
  }
  return problems
}
