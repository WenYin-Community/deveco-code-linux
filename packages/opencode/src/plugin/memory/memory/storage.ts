/**
 * Memory Storage Module
 * Handles file-based memory storage following ClaudeCode's pattern
 */
import fs from "fs/promises"
import path from "path"
import type {
  Memory,
  MemoryHeader,
  MemoryFrontmatter,
  MemoryConfig,
  MemoryIndexEntry,
  TruncationConfig,
  MemoryType,
  PendingExpiryEntry,
  PendingExpiryFile,
} from "./types"
import {
  DEFAULT_MEMORY_CONFIG,
  DEFAULT_TRUNCATION_CONFIG,
} from "./types"
import {
  getMemoryPath,
  getEntrypointPath,
  ensureMemoryDir,
  memoryNameToFilename,
  normalizeMemoryDescription,
  MEMORY_NAME_MAX_CHARS,
  parseFrontmatter,
  createMemoryContent,
  readFrontmatter,
  isMemoryFile,
  buildMemoryIndexContent,
  truncateMemoryIndexContent,
  ENTRYPOINT_NAME,
} from "../util/path"
import { logger } from "../util/logger"

export class MemoryStorage {
  private memoryPath: string
  private config: MemoryConfig

  constructor(
    private projectID: string,
    rawDirectory: string,
    config: Partial<MemoryConfig> = {},
  ) {
    this.config = { ...DEFAULT_MEMORY_CONFIG, ...config }
    this.memoryPath = getMemoryPath(projectID, rawDirectory, this.config.storageMode, this.config.customMemoryDir)
  }

  async init(): Promise<void> {
    await ensureMemoryDir(this.memoryPath)
    await this.ensureEntrypoint()
  }

  /**
   * Get memory directory path
   */
  getMemoryPath(): string {
    return this.memoryPath
  }

  /**
   * Ensure MEMORY.md entrypoint exists
   */
  private async ensureEntrypoint(): Promise<void> {
    const entrypointPath = getEntrypointPath(this.memoryPath)
    try {
      await fs.access(entrypointPath)
    } catch {
      await this.writeEntrypoint([])
    }
  }

  /**
   * Resolve a memory name to a file path inside this.memoryPath.
   * memoryNameToFilename only emits [a-z0-9_] slugs or hex hashes, so path
   * separators and ".." cannot survive it; the resolve+prefix assert is
   * defense-in-depth in case that contract ever regresses.
   */
  private resolveMemoryFile(name: string): string {
    const filename = memoryNameToFilename(name)
    const root = path.resolve(this.memoryPath)
    const filepath = path.resolve(root, filename)
    if (filepath === root || !filepath.startsWith(root + path.sep)) {
      throw new Error(`Memory name resolves outside the memory directory: ${JSON.stringify(name)}`)
    }
    return filepath
  }

  /**
   * Read a specific memory by name. Only names are accepted — passing a raw
   * filename no longer reaches the filesystem, which used to allow
   * "../../x.md" style traversal outside the memory directory. The stored
   * name is returned exactly as written — mirroring what write() stores.
   */
  async read(name: string): Promise<Memory | null> {
    let filepath: string
    try {
      filepath = this.resolveMemoryFile(name)
    } catch (e) {
      logger.warn('[MemoryStorage]', 'Blocked memory read:', e instanceof Error ? e.message : String(e))
      return null
    }

    try {
      const content = await fs.readFile(filepath, "utf-8")
      const { frontmatter, body } = parseFrontmatter(content)

      if (!frontmatter) {
        return null
      }

      const stats = await fs.stat(filepath)

      return {
        name: frontmatter.name,
        description: frontmatter.description,
        type: frontmatter.type,
        created: frontmatter.created,
        updated: frontmatter.updated,
        content: body.trim(),
        filepath,
        mtime: frontmatter.updated ?? frontmatter.created ?? stats.mtimeMs,
        pin: frontmatter.pin,
        ttl: frontmatter.ttl,
      }
    } catch {
      return null
    }
  }

  /**
   * Write a new memory or update existing
   */
  async write(memory: Omit<Memory, "filepath" | "mtime">): Promise<Memory> {
    // Names are stored exactly as provided — no bracket stripping or
    // whitespace collapsing — so the caller's spelling is preserved
    // verbatim for every write path (main agent, extraction fork, dream
    // fork). A name containing "]" or a line break still lands on a safe
    // derived filename (memoryNameToFilename folds both away) but emits an
    // index line the parser cannot read back, until the index format learns
    // to escape those characters. Descriptions are still single-lined here
    // so the one-entry-per-line index format holds.
    const name = memory.name
    if (!name.trim()) throw new Error("Memory name must not be empty")
    if (name.length > MEMORY_NAME_MAX_CHARS) {
      throw new Error(`Memory name exceeds ${MEMORY_NAME_MAX_CHARS} characters (got ${name.length})`)
    }
    const description = normalizeMemoryDescription(memory.description)
    if (!description) throw new Error("Memory description must not be empty")
    const filepath = this.resolveMemoryFile(name)
    const now = Date.now()

    // Validate timestamps: if created is in the future (> now + 1 day), use now instead.
    // This prevents LLM-generated future timestamps from being stored.
    const createdTs = memory.created && memory.created <= now + 86400000 ? memory.created : now

    const frontmatter: MemoryFrontmatter = {
      name,
      description,
      type: memory.type,
      created: createdTs,
      updated: now,
      pin: memory.pin,
      ttl: memory.ttl,
    }

    const content = createMemoryContent(frontmatter, memory.content)
    // Atomic write: write to temp file then rename to prevent corruption on crash
    const tmpPath = filepath + '.tmp'
    await fs.writeFile(tmpPath, content, "utf-8")
    await fs.rename(tmpPath, filepath)

    // Update entrypoint
    await this.updateEntrypoint()

    const stats = await fs.stat(filepath)

    return {
      ...memory,
      name,
      description,
      created: frontmatter.created,
      updated: frontmatter.updated,
      pin: frontmatter.pin,
      ttl: frontmatter.ttl,
      filepath,
      mtime: stats.mtimeMs,
    }
  }

  /**
   * Delete a memory by name
   */
  async delete(name: string): Promise<boolean> {
    try {
      const filepath = this.resolveMemoryFile(name)
      await fs.unlink(filepath)
      await this.updateEntrypoint()
      return true
    } catch {
      return false
    }
  }

  async readPendingExpiry(): Promise<PendingExpiryFile | null> {
    const filepath = path.join(this.memoryPath, '.pending-expiry.json')
    try {
      const content = await fs.readFile(filepath, 'utf-8')
      const parsed = JSON.parse(content)
      if (!parsed || !Array.isArray(parsed.pendingDeletions)) { return null }
      // Entries whose memory file is already gone (deleted via the memory dialog or by hand)
      // would otherwise inflate every pending-expiry count; drop them at this choke point.
      // One readdir + Set lookup beats read()-ing each entry; existence (not parseability) is the filter.
      const existing = new Set(await fs.readdir(this.memoryPath))
      const pendingDeletions = (parsed.pendingDeletions as PendingExpiryEntry[])
        .filter((entry) => existing.has(memoryNameToFilename(entry.name)))
      return { ...parsed, pendingDeletions }
    } catch {
      return null
    }
  }

  async writePendingExpiry(data: PendingExpiryFile): Promise<void> {
    const filepath = path.join(this.memoryPath, '.pending-expiry.json')
    await fs.writeFile(filepath, JSON.stringify(data, null, 2), 'utf-8')
  }

  async clearPendingExpiry(): Promise<void> {
    const filepath = path.join(this.memoryPath, '.pending-expiry.json')
    try {
      await fs.unlink(filepath)
    } catch (e) { logger.warn('[MemoryStorage]', 'clearPendingExpiry failed:', e instanceof Error ? e.message : String(e)); }
  }

  /**
   * Check if memory exists
   */
  async exists(name: string): Promise<boolean> {
    try {
      const filepath = this.resolveMemoryFile(name)
      await fs.access(filepath)
      return true
    } catch {
      return false
    }
  }

  /**
   * Read MEMORY.md entrypoint
   */
  async readEntrypoint(): Promise<string> {
    const entrypointPath = getEntrypointPath(this.memoryPath)
    try {
      return await fs.readFile(entrypointPath, "utf-8")
    } catch {
      return ""
    }
  }

  /**
   * Parse MEMORY.md index entries
   * Returns MemoryHeader objects from index entries (without full content)
   */
  async parseEntrypoint(): Promise<MemoryHeader[]> {
    const content = await this.readEntrypoint()
    if (!content) return []

    const headers = await Promise.all(
      this.parseIndexEntries(content).map((entry) => this.readEntryHeader(entry)),
    )
    const valid = headers.filter((h): h is MemoryHeader => h !== null)

    // Sort by modification time, newest first
    valid.sort((a, b) => (b.mtime || 0) - (a.mtime || 0))

    return valid
  }

  private parseIndexEntries(content: string): { name: string; filename: string; description: string }[] {
    const lines = content.split("\n")

    // Find the "## Memories" section and collect entries
    let inMemoriesSection = false
    const entries: { name: string; filename: string; description: string }[] = []

    for (const line of lines) {
      if (line.trim() === "## Memories") {
        inMemoriesSection = true
        continue
      }

      if (!inMemoriesSection) continue

      // Stop at next section header
      if (line.startsWith("## ") && line.trim() !== "## Memories") {
        break
      }

      // Parse entry format: - [name](filename.md) description
      // Description may be empty: hand-edited indexes lose entries silently
      // otherwise.
      const match = line.match(/^- \[([^\]]+)\]\(([^)]+)\) (.*)$/)
      if (match) {
        entries.push({ name: match[1], filename: match[2], description: match[3] })
      } else if (line.startsWith("- [")) {
        logger.warn('[MemoryStorage]', 'Skipping malformed index entry:', JSON.stringify(line))
      }
    }

    return entries
  }

  /**
   * Build a header from one index entry. MEMORY.md is hand-editable and, in
   * project storage mode, travels with the repo — a crafted filename must not
   * read outside the memory directory, so only bare memory-file names are
   * honored and anything else skips the entry.
   */
  private async readEntryHeader(entry: { name: string; filename: string; description: string }): Promise<MemoryHeader | null> {
    if (path.basename(entry.filename) !== entry.filename || !isMemoryFile(entry.filename)) {
      logger.warn('[MemoryStorage]', 'Skipping index entry with unsafe filename:', JSON.stringify(entry.filename))
      return null
    }
    const filepath = path.join(this.memoryPath, entry.filename)
    const header = await readFrontmatter(filepath)
    if (header) return header
    // Fallback: create header from parsed info with unknown type
    return {
      name: entry.name,
      description: entry.description,
      type: "project" as const,
      filepath,
    }
  }

  /**
   * List all memory files
   * Uses MEMORY.md index as primary source if truncation enabled
   */
  async list(): Promise<MemoryHeader[]> {
    let indexHeaders: MemoryHeader[] = []
    const truncationEnabled = this.config.truncation?.enabled !== false
    logger.info('[MemoryStorage]', 'list() called — truncationEnabled:', truncationEnabled, 'memoryPath:', this.memoryPath)

    if (truncationEnabled) {
      indexHeaders = await this.parseEntrypoint()
      logger.info('[MemoryStorage]', 'parseEntrypoint() returned:', indexHeaders.length, 'entries')
      if (indexHeaders.length > 0) {
        const result = indexHeaders.slice(0, this.config.maxMemoryFiles)
        logger.info('[MemoryStorage]', 'list() returning from index:', result.length, 'names:', result.map(h => h.name).join(','))
        return result
      }
      logger.warn('[MemoryStorage]', 'parseEntrypoint() returned empty, falling back to listFromDirectory()', 'memoryPath:', this.memoryPath)
      try {
        const entrypointContent = await this.readEntrypoint()
        logger.warn('[MemoryStorage]', 'MEMORY.md content length:', entrypointContent.length, 'first 200 chars:', entrypointContent.slice(0, 200))
      } catch (e) {
        logger.warn('[MemoryStorage]', 'Failed to read MEMORY.md:', e instanceof Error ? e.message : String(e))
      }
    }

    const dirHeaders = await this.listFromDirectory()
    logger.info('[MemoryStorage]', 'listFromDirectory() returned:', dirHeaders.length, 'entries')
    if (dirHeaders.length === 0 && indexHeaders.length === 0) {
      logger.warn('[MemoryStorage]', 'list() returning EMPTY — both index and directory scan found nothing', 'memoryPath:', this.memoryPath)
      try {
        const files = await fs.readdir(this.memoryPath)
        const entrypointExists = files.includes(ENTRYPOINT_NAME)
        const mdFiles = files.filter(f => f.endsWith('.md') && f !== ENTRYPOINT_NAME && !f.startsWith('.'))
        logger.warn('[MemoryStorage]', 'directory contents:', JSON.stringify(files), 'entrypointExists:', entrypointExists, 'mdFilesCount:', mdFiles.length, 'mdFiles:', mdFiles.join(','))
      } catch (e) {
        logger.warn('[MemoryStorage]', 'cannot read directory:', e instanceof Error ? e.message : String(e))
      }
    } else {
      logger.info('[MemoryStorage]', 'list() returning:', dirHeaders.length, 'names:', dirHeaders.map(h => h.name).join(','))
    }
    return dirHeaders
  }

  /**
   * Scan directory directly for memory files (bypasses MEMORY.md)
   */
  private async listFromDirectory(): Promise<MemoryHeader[]> {
    let files: string[]
    try {
      files = await fs.readdir(this.memoryPath)
    } catch (e) {
      if ((e as NodeJS.ErrnoException).code === "ENOENT") return []
      throw e
    }
    const memoryFiles = files.filter(isMemoryFile)

    const results = await Promise.all(
      memoryFiles.map(f => readFrontmatter(path.join(this.memoryPath, f)))
    )
    const headers = results.filter((h): h is MemoryHeader => h !== null)

    // Sort by modification time, newest first
    headers.sort((a, b) => (b.mtime || 0) - (a.mtime || 0))

    // Limit to max files
    return headers.slice(0, this.config.maxMemoryFiles)
  }

  /**
   * Update MEMORY.md entrypoint with current memories
   * Always scans directory directly to avoid circular dependency
   */
  private async updateEntrypoint(): Promise<void> {
    const headers = await this.listFromDirectory()
    const entries: MemoryIndexEntry[] = headers.map((h) => ({
      name: h.name,
      filename: path.basename(h.filepath || ""),
      description: h.description,
      type: h.type,
    }))
    await this.writeEntrypoint(entries)
  }

  /**
   * Write MEMORY.md entrypoint
   */
  private async writeEntrypoint(entries: MemoryIndexEntry[]): Promise<void> {
    const entrypointPath = getEntrypointPath(this.memoryPath)
    const content = truncateMemoryIndexContent(
      buildMemoryIndexContent(entries),
      this.config.maxEntrypointLines,
      this.config.maxEntrypointBytes,
    )
    await fs.writeFile(entrypointPath, content + "\n", "utf-8")
  }

  /**
   * Get memory statistics
   */
  async getStats(): Promise<{
    total: number
    byType: Record<string, number>
    oldestMemory: number | null
    newestMemory: number | null
  }> {
    const headers = await this.list()
    const byType: Record<string, number> = {}

    for (const h of headers) {
      byType[h.type] = (byType[h.type] || 0) + 1
    }

    const mtimes = headers.map((h) => h.mtime).filter((m): m is number => m !== undefined)

    return {
      total: headers.length,
      byType,
      oldestMemory: mtimes.length > 0 ? Math.min(...mtimes) : null,
      newestMemory: mtimes.length > 0 ? Math.max(...mtimes) : null,
    }
  }
}

// ============================================================================
// Token Estimation Utilities
// ============================================================================

/**
 * Detect if string contains Chinese characters
 */
function containsChinese(str: string): boolean {
  return /[\u4e00-\u9fff\u3400-\u4dbf]/.test(str)
}

/**
 * Estimate token count for a string
 * Uses configurable character-to-token ratio
 * 
 * @param text - Text to estimate tokens for
 * @param config - Truncation config with estimateRatio
 * @returns Estimated token count
 */
export function estimateTokens(
  text: string,
  config: TruncationConfig = DEFAULT_TRUNCATION_CONFIG,
): number {
  if (!text) return 0
  
  const hasChinese = containsChinese(text)
  const ratio = hasChinese ? config.estimateRatio.chinese : config.estimateRatio.english
  
  return Math.ceil(text.length / ratio)
}

/**
 * Estimate total tokens for multiple texts
 */
function estimateTotalTokens(
  texts: string[],
  config: TruncationConfig = DEFAULT_TRUNCATION_CONFIG,
): number {
  return texts.reduce((sum, text) => sum + estimateTokens(text, config), 0)
}

// ============================================================================
// Truncation Functions
// ============================================================================

/**
 * Truncate a single memory content to fit token limit
 * Adds truncation marker if content was reduced
 */
function truncateMemoryContent(
  content: string,
  maxTokens: number,
  config: TruncationConfig = DEFAULT_TRUNCATION_CONFIG,
): { content: string; truncated: boolean; originalTokens: number; finalTokens: number } {
  const originalTokens = estimateTokens(content, config)
  
  if (originalTokens <= maxTokens) {
    return { content, truncated: false, originalTokens, finalTokens: originalTokens }
  }
  
  // Calculate max characters based on ratio
  const hasChinese = containsChinese(content)
  const ratio = hasChinese ? config.estimateRatio.chinese : config.estimateRatio.english
  const maxChars = maxTokens * ratio
  
  // Truncate and add marker
  const truncatedContent = content.slice(0, maxChars)
  const marker = "\n\n[...truncated...]"
  const finalContent = truncatedContent + marker
  const finalTokens = estimateTokens(finalContent, config)
  
  return { content: finalContent, truncated: true, originalTokens, finalTokens }
}

/**
 * Truncated memory entry with metadata
 */
interface TruncatedMemory {
  header: MemoryHeader
  content: string
  tokens: number
  truncated: boolean
}

/**
 * Truncate memory entries by type priority
 * When total exceeds limit, removes lowest priority entries first
 * 
 * @param memories - Full memory objects with content
 * @param config - Truncation configuration
 * @returns Truncated memories with total within limits
 */
export function truncateEntrypointContent(
  memories: Memory[],
  config: TruncationConfig = DEFAULT_TRUNCATION_CONFIG,
): TruncatedMemory[] {
  if (!config.enabled) {
    // Return all memories without truncation
    return memories.map((m) => ({
      header: m,
      content: m.content,
      tokens: estimateTokens(m.content, config),
      truncated: false,
    }))
  }
  
  // Step 1: Sort by type priority (highest first)
  const sorted = [...memories].sort((a, b) => {
    const priorityA = config.typePriority[a.type] || 0
    const priorityB = config.typePriority[b.type] || 0
    return priorityB - priorityA // Higher priority first
  })
  
  // Step 2: Truncate individual items and collect results
  const truncated: TruncatedMemory[] = []
  let totalTokens = 0
  
  for (const memory of sorted) {
    // Truncate per-item if needed
    const itemResult = truncateMemoryContent(memory.content, config.maxTokensPerItem, config)
    
    // Check if adding this would exceed total limit
    if (totalTokens + itemResult.finalTokens > config.maxTotalTokens) {
      // Skip this memory (too much content, lower priority)
      continue
    }
    
    truncated.push({
      header: memory,
      content: itemResult.content,
      tokens: itemResult.finalTokens,
      truncated: itemResult.truncated,
    })
    
    totalTokens += itemResult.finalTokens
  }
  
  return truncated
}
