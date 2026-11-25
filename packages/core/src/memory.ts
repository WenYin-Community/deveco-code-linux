export * as Memory from "./memory"

import path from "path"
import fs from "fs/promises"
import { Hash } from "./util/hash"
import { Path } from "./global"

export type MemoryType = "user" | "feedback" | "project" | "reference"

export interface MemoryHeader {
  name: string
  description: string
  type: MemoryType
  created?: number
  updated?: number
  filepath?: string
  mtime?: number
  pin?: boolean
  ttl?: number
}

export interface MemoryFrontmatter {
  name: string
  description: string
  type: MemoryType
  created?: number
  updated?: number
  pin?: boolean
  ttl?: number
}

export interface MemoryIndexEntry {
  name: string
  filename: string
  description: string
  type: MemoryType
}

export const ENTRYPOINT_NAME = "MEMORY.md"
export const MEMORY_DIR_NAME = "memory"
export const FRONTMATTER_MAX_LINES = 30

// XDG data dir ($XDG_DATA_HOME/deveco, default ~/.local/share/deveco). Reads through
// global.ts so XDG_DATA_HOME, Runtime.storageRoot, and test preloads all apply.
export function getGlobalDataDir(): string {
  return Path.data
}

export function normalizeProjectPath(raw: string): string {
  if (raw === "default") return raw
  return path.resolve(raw).replace(/\\/g, "/")
}

export function slugifyProjectID(id: string): string {
  const hash = Hash.sha256(id).slice(0, 12)
  const safeName = id
    .replace(/[\\/:]/g, "_")
    .replace(/[^a-zA-Z0-9_-]/g, "")
    .slice(0, 64)
  return safeName + "_" + hash
}

export function computeLegacyHash(rawPath: string): string {
  const normalized = rawPath.replace(/\\/g, "/")
  const hash = Hash.sha256(normalized).slice(0, 12)
  const safeName = normalized
    .replace(/[\\/:]/g, "_")
    .replace(/[^a-zA-Z0-9_-]/g, "")
    .slice(0, 64)
  return safeName + "_" + hash
}

export function getEntrypointPath(memoryPath: string): string {
  return path.join(memoryPath, ENTRYPOINT_NAME)
}

/**
 * Filename allowlist: letters, digits, and combining marks from any script.
 * Path separators, dots (so ".."), colons, controls, punctuation, and emoji
 * all fall outside these Unicode categories and collapse to "_", which keeps
 * the output free of filesystem metacharacters by construction.
 */
const MEMORY_FILENAME_UNSAFE = /[^\p{L}\p{N}\p{M}]+/gu
/**
 * UTF-8 byte budget for the sanitized name: APFS/ext4 cap filenames at 255
 * bytes and CJK runs 3 bytes per char, so budget-length names still fit
 * ".md" and deep memory directories on path-length-limited platforms.
 */
const MEMORY_FILENAME_MAX_BYTES = 200
const WINDOWS_RESERVED_BASENAME = /^(con|prn|aux|nul|com[1-9]|lpt[1-9]|clock\$)$/i
const utf8 = new TextEncoder()

export function memoryNameToFilename(name: string): string {
  // Every symbol — brackets included — folds to "_" exactly like the
  // pre-allowlist ASCII derivation, so legacy files written by it ("a]b" ->
  // a_b.md, "plan[v2]" -> plan_v2.md) stay addressable by name. Letters,
  // digits, and combining marks from any script survive, keeping CJK and
  // accented names readable and distinct. Read-after-write holds because
  // write() stores names raw: the same spelling derives the same file.
  const sanitized = name
    .toLowerCase()
    .normalize("NFC")
    .replace(MEMORY_FILENAME_UNSAFE, "_")
    .replace(/^_+|_+$/g, "")
  if (
    sanitized &&
    !WINDOWS_RESERVED_BASENAME.test(sanitized) &&
    utf8.encode(sanitized).length <= MEMORY_FILENAME_MAX_BYTES
  ) {
    return sanitized + ".md"
  }
  // Pure-symbol/emoji names, Windows-reserved slugs, and names over the UTF-8
  // byte budget fall back to a short hash of the original name so distinct
  // names never share a file (and never land on the hidden ".md" path that
  // isMemoryFile excludes).
  return Hash.sha256(name).slice(0, 16) + ".md"
}

/** Names longer than this would push filenames toward filesystem limits. */
export const MEMORY_NAME_MAX_CHARS = 100
export const MEMORY_DESCRIPTION_MAX_CHARS = 200

/**
 * Collapse a description onto a single line within the length budget.
 * Multi-line descriptions break the one-entry-per-line index format, and an
 * empty one makes the entry unparseable by the index reader.
 */
export function normalizeMemoryDescription(description: string): string {
  const singleLine = description.replace(/\s+/g, " ").trim()
  if (singleLine.length > MEMORY_DESCRIPTION_MAX_CHARS) {
    return singleLine.slice(0, MEMORY_DESCRIPTION_MAX_CHARS - 3) + "..."
  }
  return singleLine
}

function parseFrontmatterLine(line: string): { key: string; value: string | number | boolean } | null {
  const colonIndex = line.indexOf(":");
  if (colonIndex === -1) { return null }
  const key = line.slice(0, colonIndex).trim();
  const rawValue = line.slice(colonIndex + 1).trim();
  return { key, value: parseFrontmatterValue(rawValue) };
}

function buildParsedFrontmatter(
  parsed: Record<string, string | number | boolean>,
): MemoryFrontmatter | null {
  if (!parsed.name || !parsed.description || !parsed.type) { return null }
  return {
    name: parsed.name as string,
    description: parsed.description as string,
    type: parsed.type as MemoryType,
    created: parsed.created as number | undefined,
    updated: parsed.updated as number | undefined,
    pin: parsed.pin as boolean | undefined,
    ttl: parsed.ttl as number | undefined,
  };
}

export function parseFrontmatter(content: string): {
  frontmatter: MemoryFrontmatter | null
  body: string
} {
  const frontmatterRegex = /^---\s*\n([\s\S]*?)\n---\s*\n([\s\S]*)$/;
  const match = content.match(frontmatterRegex);
  if (!match) {
    return { frontmatter: null, body: content };
  }
  const [, frontmatterStr, body] = match;
  const parsed: Record<string, string | number | boolean> = {};
  for (const line of frontmatterStr.split('\n')) {
    const result = parseFrontmatterLine(line);
    if (result) { parsed[result.key] = result.value }
  }
  const frontmatter = buildParsedFrontmatter(parsed);
  if (!frontmatter) {
    return { frontmatter: null, body: content };
  }
  return { frontmatter, body };
}

export function escapeFrontmatterValue(value: string): string {
  return value.replace(/\\/g, "\\\\").replace(/"/g, '\\"').replace(/\n/g, "\\n");
}

export function serializeFrontmatter(frontmatter: MemoryFrontmatter): string {
  const lines = ["---"];
  lines.push('name: "' + escapeFrontmatterValue(frontmatter.name) + '"');
  lines.push('description: "' + escapeFrontmatterValue(frontmatter.description) + '"');
  lines.push("type: " + frontmatter.type);
  if (frontmatter.created) {
    lines.push("created: " + frontmatter.created);
  }
  if (frontmatter.updated) {
    lines.push("updated: " + frontmatter.updated);
  }
  if (frontmatter.pin) {
    lines.push("pin: true");
  }
  if (frontmatter.ttl !== undefined) {
    lines.push("ttl: " + frontmatter.ttl);
  }
  lines.push("---");
  return lines.join("\n");
}

export function createMemoryContent(frontmatter: MemoryFrontmatter, body: string): string {
  return serializeFrontmatter(frontmatter) + "\n\n" + body.trim() + "\n";
}

/**
 * Read a memory file's header. The name is returned exactly as stored —
 * write() keeps the caller's spelling, so read mirrors it without
 * normalizing (legacy or hand-edited files return their raw names too,
 * and the file itself is never rewritten).
 */
export async function readFrontmatter(
  filepath: string,
  maxLines: number = FRONTMATTER_MAX_LINES,
): Promise<MemoryHeader | null> {
  try {
    const content = await fs.readFile(filepath, "utf-8");
    const lines = content.split("\n").slice(0, maxLines).join("\n");
    const { frontmatter } = parseFrontmatter(lines);

    if (!frontmatter) {
      return null;
    }

    const stats = await fs.stat(filepath);

    return {
      name: frontmatter.name,
      description: frontmatter.description,
      type: frontmatter.type,
      created: frontmatter.created,
      updated: frontmatter.updated,
      filepath,
      mtime: frontmatter.updated ?? frontmatter.created ?? stats.mtimeMs,
      pin: frontmatter.pin,
      ttl: frontmatter.ttl,
    };
  } catch {
    return null;
  }
}

export function formatMemoryIndexEntry(header: MemoryHeader): string {
  // The display name is the stored name verbatim — no normalization for
  // now, so names keep the caller's exact spelling. A name containing "]"
  // or a line break therefore emits an index line the parser cannot read
  // back (skipped or mis-parsed depending on shape; the entry stays
  // readable by name until the index format escapes those characters).
  // The basename fallback covers empty names. Descriptions are still
  // single-lined and placeholder-backed so the "- [name](file)
  // description" one-entry-per-line format holds.
  const displayName =
    header.name ||
    path.basename(header.filepath || "", ".md") ||
    "(unnamed)"
  const description = normalizeMemoryDescription(header.description) || "(no description)"
  return "- [" + displayName + "](" + path.basename(header.filepath || "") + ") " + description;
}

export function formatMemoryManifest(headers: MemoryHeader[]): string {
  return headers
    .map((h) => {
      const type = h.type.toUpperCase();
      const time = h.mtime ? new Date(h.mtime).toISOString() : "unknown";
      return "- [" + type + "] " + h.name + " (" + time + "): " + h.description;
    })
    .join("\n");
}

const MEMORY_INDEX_HEADER_LINES = [
  "# Project Memory Index",
  "",
  "This file serves as an index to all project memories.",
  "Memories are automatically loaded when relevant to the current context.",
  "",
  "## Memory Types",
  "",
  "- **user**: User preferences, role, and working style",
  "- **feedback**: Behavioral guidance (do's and don'ts)",
  "- **project**: Project context, goals, and technical decisions",
  "- **reference**: External resources and documentation",
  "",
  "## Memories",
  "",
];

export function buildMemoryIndexContent(entries: MemoryIndexEntry[]): string {
  const lines = [...MEMORY_INDEX_HEADER_LINES];
  for (const entry of entries) {
    lines.push(
      formatMemoryIndexEntry({
        name: entry.name,
        description: entry.description,
        type: entry.type,
        filepath: entry.filename,
      }),
    );
  }
  return lines.join("\n");
}

export function truncateMemoryIndexContent(content: string, maxLines: number, maxBytes: number): string {
  const contentLines = content.split("\n");
  let truncated = contentLines.length > maxLines ? contentLines.slice(0, maxLines).join("\n") : content;
  if (Buffer.byteLength(truncated, "utf-8") > maxBytes) {
    const kept: string[] = [];
    let totalBytes = 0;
    for (const line of truncated.split("\n")) {
      const lineBytes = Buffer.byteLength(line + "\n", "utf-8");
      if (totalBytes + lineBytes > maxBytes) break;
      kept.push(line);
      totalBytes += lineBytes;
    }
    truncated = kept.join("\n");
  }
  return truncated;
}

export function isMemoryFile(filepath: string): boolean {
  const basename = path.basename(filepath);
  return basename.endsWith(".md") && basename !== ENTRYPOINT_NAME && !basename.startsWith(".");
}

function parseFrontmatterValue(rawValue: string): string | number | boolean {
  let value: string | number | boolean = rawValue;
  if ((value.startsWith('"') && value.endsWith('"')) || (value.startsWith("'") && value.endsWith("'"))) {
    value = (value as string).slice(1, -1).replace(/\\n/g, "\n").replace(/\\"/g, '"').replace(/\\\\/g, "\\");
  }
  if (/^-?\d+(\.\d+)?$/.test(value as string)) {
    value = Number(value);
  }
  if (value === "true" || value === "True") { return true }
  if (value === "false" || value === "False") { return false }
  return value;
}
