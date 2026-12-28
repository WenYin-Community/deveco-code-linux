import { createHash, randomUUID } from "node:crypto"
import { appendFile, lstat, mkdir, readdir, readFile, rename, rm, rmdir, stat, writeFile } from "node:fs/promises"
import path from "node:path"

const MISSING = "missing"
const MAX_FILE_BYTES = Number(process.env.DEVECO_FILE_CAPTURE_MAX_BYTES) || 2 * 1024 * 1024
const SESSION_QUOTA_BYTES = Number(process.env.DEVECO_FILE_CAPTURE_QUOTA_BYTES) || 50 * 1024 * 1024
const WAIT_MILLIS = 15_000
const COMPLETE_TIMEOUT_MILLIS = 5_000
const POLL_MILLIS = 20
const versionQueues = new Map<string, Promise<void>>()
const versionBytes = new Map<string, { bytes: number; modified: number }>()
const MAX_TRACKED_VERSION_DIRECTORIES = 32

export type FileCaptureTarget = {
  pathRaw: string
  path: string
  previousPathRaw?: string
  previousPath?: string
  kind?: "add" | "update" | "delete" | "move"
}

export function fileCaptureTargetsForMcpTool(
  serverName: string,
  toolKey: string,
  input: unknown,
  workingDirectory: string,
): FileCaptureTarget[] {
  if (serverName !== "ide") return []
  const normalized = toolKey.toLowerCase()
  if (!normalized.startsWith("ide_")) return []
  const baseName = normalized.slice(4)
  if (baseName !== "create_new_file" && baseName !== "replace_text_in_file") return []
  if (!input || typeof input !== "object" || Array.isArray(input)) return []
  const args = input as Record<string, unknown>
  const readString = (key: string) => {
    const value = args[key]
    return typeof value === "string" && value.trim() ? value.trim() : undefined
  }
  const pathRaw = ["pathInProject", "file_path", "filePath", "path", "file"]
    .map(readString)
    .find((value) => value !== undefined)
  if (!pathRaw) return []
  const projectPath = readString("projectPath")
  const baseDirectory = projectPath ? path.resolve(projectPath) : path.resolve(workingDirectory)
  const resolved = path.isAbsolute(pathRaw) ? path.normalize(pathRaw) : path.resolve(baseDirectory, pathRaw)
  const relative = path.relative(baseDirectory, resolved)
  if (relative === ".." || relative.startsWith(`..${path.sep}`) || path.isAbsolute(relative)) return []
  return [
    {
      pathRaw,
      path: resolved,
      kind: baseName === "create_new_file" && args.overwrite !== true ? "add" : "update",
    },
  ]
}

type Snapshot = {
  exists: boolean
  versionId: string
  size: number
}

type Notice = {
  pathRaw: string
  reason: "FILE_TOO_LARGE" | "SESSION_QUOTA" | "UNSAFE_PATH" | "IO_FAILURE"
}

type PendingFile = {
  pathRaw: string
  resolvedPath: string
  previousPathRaw?: string
  resolvedPreviousPath?: string
  beforeVersionId: string
  previousBeforeVersionId?: string
  intendedOperation: "ADD" | "UPDATE" | "DELETE" | "MOVE"
}

type CommittedFile = {
  pathRaw: string
  previousPathRaw?: string
  operation: "ADD" | "UPDATE" | "DELETE" | "MOVE"
  beforeVersionId: string
  afterVersionId: string
  targetBeforeVersionId?: string
}

export type FileCaptureReceipt = {
  captureId: string
  messageId?: string
  callId?: string
  timestamp?: number
  adapter: string
  committed: boolean
  files: Array<PendingFile | CommittedFile>
  notices: Notice[]
}

type JournalEvent = {
  type: string
  captureId?: string
  messageId?: string
  callId?: string
  adapter?: string
  timestamp?: number
  files?: Array<PendingFile | CommittedFile>
  notices?: Notice[]
}

export interface FileCaptureSession {
  complete(): Promise<void>
}

export type FileCaptureCapabilities = {
  version: number
  enabled: boolean
}

export function isFileCaptureEnabled(): boolean {
  return captureEnabled() && captureRoot() !== undefined
}

export function isShellFileCaptureEnabled(): boolean {
  return isFileCaptureEnabled() && process.env.DEVECO_FILE_CAPTURE_SHELL === "1"
}

export function fileCaptureCapabilities(): FileCaptureCapabilities {
  return { version: 1, enabled: isFileCaptureEnabled() }
}

type Lock = {
  directory: string
  owner: string
}

type PendingCapture = {
  sessionDir: string
  versions: string
  captureId: string
  adapter: string
  files: PendingFile[]
  notices: Notice[]
}

export async function prepareFileCapture(input: {
  sessionID: string
  messageID: string
  callID?: string
  adapter: string
  targets: FileCaptureTarget[]
}): Promise<FileCaptureSession> {
  try {
    const capture = await prepare(input)
    captureDebug("prepare", input)
    return wrapCaptureSession(input, capture)
  } catch {
    captureDebug("prepare-failed", input)
    return noopCapture()
  }
}

function wrapCaptureSession(
  input: { sessionID: string; messageID: string; callID?: string; adapter: string; targets?: FileCaptureTarget[] },
  capture: FileCaptureSession,
): FileCaptureSession {
  return {
    complete: () => completeCapturedSession(input, capture),
  }
}

async function completeCapturedSession(
  input: { sessionID: string; messageID: string; callID?: string; adapter: string; targets?: FileCaptureTarget[] },
  capture: FileCaptureSession,
) {
  let timeout: ReturnType<typeof setTimeout> | undefined
  try {
    const result = await Promise.race([
      capture.complete().then(() => "complete" as const),
      new Promise<"timeout">((resolve) => {
        timeout = setTimeout(() => resolve("timeout"), COMPLETE_TIMEOUT_MILLIS)
      }),
    ])
    captureDebug(result === "timeout" ? "complete-timeout" : "complete", input)
  } catch {
    captureDebug("complete-failed", input)
  } finally {
    if (timeout !== undefined) clearTimeout(timeout)
  }
}

export async function listFileCaptures(sessionID: string): Promise<FileCaptureReceipt[]> {
  const root = captureRoot()
  if (!root) return []
  const events = await readEvents(sessionDirectory(root, sessionID))
  const committed = new Map(
    events.filter((event) => event.type === "committed" && event.captureId).map((event) => [event.captureId!, event]),
  )
  return events.flatMap((event) => {
    if (event.type !== "pending" || !event.captureId) return []
    const result = committed.get(event.captureId)
    return [
      {
        captureId: event.captureId,
        messageId: event.messageId,
        callId: event.callId,
        timestamp: event.timestamp,
        adapter: event.adapter ?? "unknown",
        committed: result !== undefined,
        files: result?.files ?? event.files ?? [],
        notices: [...(event.notices ?? []), ...(result?.notices ?? [])],
      },
    ]
  })
}

export async function readFileCaptureVersion(sessionID: string, versionID: string): Promise<Buffer | undefined> {
  const root = captureRoot()
  if (!root || !/^[a-f0-9]{64}$/.test(versionID)) return undefined
  return readFile(path.join(sessionDirectory(root, sessionID), "versions", versionID)).catch(() => undefined)
}

export async function deleteFileCaptureSession(sessionID: string): Promise<void> {
  const root = captureRoot()
  if (!root) return
  const directory = sessionDirectory(root, sessionID)
  await rm(directory, { recursive: true, force: true })
  versionBytes.delete(path.join(directory, "versions"))
}

export async function cleanupFileCaptures(activeSessionIDs: readonly string[], retentionMillis: number): Promise<void> {
  if (!Number.isFinite(retentionMillis) || retentionMillis < 0) return
  const root = captureRoot()
  if (!root) return
  const sessions = path.join(root, "sessions")
  const active = new Set(activeSessionIDs.map((id) => id.replace(/[^A-Za-z0-9._-]/g, "_")))
  const entries = await readdir(sessions, { withFileTypes: true }).catch(() => [])
  const now = Date.now()
  const pendingGrace = Math.max(retentionMillis, 5 * 60 * 1000)
  for (const entry of entries) {
    if (!entry.isDirectory() || active.has(entry.name)) continue
    const directory = path.join(sessions, entry.name)
    if ((await newestTimestamp(directory)) >= now - retentionMillis) continue
    if (await hasActivePendingCapture(directory, now, pendingGrace)) continue
    await rm(directory, { recursive: true, force: true })
    versionBytes.delete(path.join(directory, "versions"))
  }
}

async function hasActivePendingCapture(directory: string, now: number, pendingGrace: number): Promise<boolean> {
  const events = await readEvents(directory)
  const committed = new Set(
    events.filter((event) => event.type === "committed" && event.captureId).map((event) => event.captureId),
  )
  return events.some(
    (event) =>
      event.type === "pending" &&
      event.captureId !== undefined &&
      !committed.has(event.captureId) &&
      event.timestamp !== undefined &&
      event.timestamp >= now - pendingGrace,
  )
}

async function prepare(input: {
  sessionID: string
  messageID: string
  callID?: string
  adapter: string
  targets: FileCaptureTarget[]
}): Promise<FileCaptureSession> {
  const root = captureRoot()
  if (!root || !captureEnabled()) return noopCapture()
  if (!input.callID || input.targets.length === 0) return captureNotices(root, input, [])

  const uniqueTargets = uniqueCaptureTargets(input.targets)
  const locks = await acquireLocks(root, captureLockPaths(uniqueTargets))
  try {
    const pending = await createPendingCapture(root, uniqueTargets, input)
    return createCaptureSession(pending, locks)
  } catch (error) {
    await releaseLocks(locks)
    throw error
  }
}

function uniqueCaptureTargets(targets: readonly FileCaptureTarget[]): FileCaptureTarget[] {
  const unique: FileCaptureTarget[] = []
  const nonMove = new Map<string, number>()
  const moves = new Set<string>()
  for (const target of targets) {
    if (target.previousPath || target.kind === "move") {
      const key = JSON.stringify([target.path, target.previousPath, target.kind])
      if (moves.has(key)) continue
      moves.add(key)
      unique.push(target)
      continue
    }
    const key = normalizeLockKey(path.resolve(target.path))
    const existing = nonMove.get(key)
    if (existing === undefined) {
      nonMove.set(key, unique.length)
      unique.push({ ...target })
      continue
    }
    unique[existing] = { ...target, kind: "update" }
  }
  return unique
}

function captureLockPaths(targets: readonly FileCaptureTarget[]): string[] {
  return targets.flatMap((target) => (target.previousPath ? [target.path, target.previousPath] : [target.path]))
}

async function createPendingCapture(
  root: string,
  targets: readonly FileCaptureTarget[],
  input: { sessionID: string; messageID: string; callID?: string; adapter: string },
): Promise<PendingCapture> {
  const sessionDir = sessionDirectory(root, input.sessionID)
  const versions = path.join(sessionDir, "versions")
  const captureId = randomUUID()
  const notices: Notice[] = []
  const files = await pendingFiles(targets, versions, notices)
  await appendEvent(sessionDir, {
    version: 1,
    type: "pending",
    captureId,
    sessionId: input.sessionID,
    messageId: input.messageID,
    callId: input.callID,
    adapter: input.adapter,
    timestamp: Date.now(),
    files,
    notices,
  })
  return { sessionDir, versions, captureId, adapter: input.adapter, files, notices }
}

async function pendingFiles(
  targets: readonly FileCaptureTarget[],
  versions: string,
  notices: Notice[],
): Promise<PendingFile[]> {
  const files: PendingFile[] = []
  for (const target of targets) {
    const file = await pendingFile(target, versions, notices)
    if (file) files.push(file)
  }
  return files
}

async function pendingFile(
  target: FileCaptureTarget,
  versions: string,
  notices: Notice[],
): Promise<PendingFile | undefined> {
  if (target.previousPath) return pendingMoveFile(target, target.previousPath, versions, notices)
  const before = await snapshot(target.path, target.pathRaw, versions, notices)
  if (!before) return undefined
  return {
    pathRaw: target.pathRaw,
    resolvedPath: target.path,
    beforeVersionId: before.versionId,
    intendedOperation: intendedOperation(target, before.exists),
  }
}

async function pendingMoveFile(
  target: FileCaptureTarget,
  previousPath: string,
  versions: string,
  notices: Notice[],
): Promise<PendingFile | undefined> {
  const source = await snapshot(previousPath, target.previousPathRaw ?? previousPath, versions, notices)
  const destination = await snapshot(target.path, target.pathRaw, versions, notices)
  if (!source || !destination) return undefined
  return {
    pathRaw: target.pathRaw,
    resolvedPath: target.path,
    previousPathRaw: target.previousPathRaw ?? previousPath,
    resolvedPreviousPath: previousPath,
    beforeVersionId: source.versionId,
    previousBeforeVersionId: destination.versionId,
    intendedOperation: "MOVE",
  }
}

function intendedOperation(target: FileCaptureTarget, exists: boolean): PendingFile["intendedOperation"] {
  if (target.kind === "add") return "ADD"
  if (target.kind === "delete") return "DELETE"
  if (target.kind === "move") return "MOVE"
  return exists ? "UPDATE" : "ADD"
}

function createCaptureSession(pending: PendingCapture, locks: Lock[]): FileCaptureSession {
  let completed = false
  return {
    async complete() {
      if (completed) return
      completed = true
      await finalizePendingCapture(pending, locks)
    },
  }
}

async function finalizePendingCapture(pending: PendingCapture, locks: Lock[]): Promise<void> {
  const committed: CommittedFile[] = []
  const finalNotices = [...pending.notices]
  try {
    await collectCommittedChanges(pending.files, pending.versions, committed, finalNotices)
  } catch {
    finalNotices.push({ pathRaw: pending.adapter, reason: "IO_FAILURE" })
  }
  await appendCommittedAndRelease(pending, committed, finalNotices, locks)
}

async function collectCommittedChanges(
  files: readonly PendingFile[],
  versions: string,
  committed: CommittedFile[],
  notices: Notice[],
) {
  for (const file of files) await collectCommittedFile(file, versions, committed, notices)
}

async function collectCommittedFile(
  file: PendingFile,
  versions: string,
  committed: CommittedFile[],
  notices: Notice[],
) {
  if (file.intendedOperation === "MOVE" && file.resolvedPreviousPath) {
    await collectMoveChange(file, file.resolvedPreviousPath, versions, committed, notices)
    return
  }
  const after = await snapshot(file.resolvedPath, file.pathRaw, versions, notices)
  if (!after) return
  pushChange(committed, after, file.beforeVersionId, file.pathRaw, file.resolvedPath)
}

async function collectMoveChange(
  file: PendingFile,
  previousPath: string,
  versions: string,
  committed: CommittedFile[],
  notices: Notice[],
) {
  const target = await snapshot(file.resolvedPath, file.pathRaw, versions, notices)
  const source = await snapshot(previousPath, file.previousPathRaw ?? previousPath, versions, notices)
  if (!target || !source) return
  if (target.exists && !source.exists) {
    committed.push({
      pathRaw: file.pathRaw,
      previousPathRaw: file.previousPathRaw,
      operation: "MOVE",
      beforeVersionId: file.beforeVersionId,
      afterVersionId: target.versionId,
      targetBeforeVersionId: file.previousBeforeVersionId,
    })
    return
  }
  pushChange(committed, source, file.beforeVersionId, file.previousPathRaw, previousPath)
  pushChange(committed, target, file.previousBeforeVersionId ?? MISSING, file.pathRaw, file.resolvedPath)
}

async function appendCommittedAndRelease(
  pending: PendingCapture,
  committed: CommittedFile[],
  notices: Notice[],
  locks: Lock[],
) {
  try {
    await appendEvent(pending.sessionDir, {
      version: 1,
      type: "committed",
      captureId: pending.captureId,
      files: committed,
      notices,
      timestamp: Date.now(),
    })
  } finally {
    await releaseLocks(locks)
  }
}

async function captureNotices(
  root: string,
  input: { sessionID: string; messageID: string; callID?: string; adapter: string },
  notices: Notice[],
): Promise<FileCaptureSession> {
  if (!input.callID) return noopCapture()
  const sessionDir = sessionDirectory(root, input.sessionID)
  const captureId = randomUUID()
  await appendEvent(sessionDir, {
    version: 1,
    type: "pending",
    captureId,
    sessionId: input.sessionID,
    messageId: input.messageID,
    callId: input.callID,
    adapter: input.adapter,
    timestamp: Date.now(),
    files: [],
    notices,
  })
  return {
    async complete() {
      await appendEvent(sessionDir, {
        version: 1,
        type: "committed",
        captureId,
        files: [],
        notices,
        timestamp: Date.now(),
      })
    },
  }
}

function pushChange(
  output: CommittedFile[],
  after: Snapshot,
  beforeVersionId: string | undefined,
  pathRaw: string | undefined,
  resolvedPath: string | undefined,
) {
  const before = beforeVersionId ?? MISSING
  if (!pathRaw || !resolvedPath || after.versionId === before) return
  output.push({
    pathRaw,
    operation: before === MISSING ? "ADD" : !after.exists ? "DELETE" : "UPDATE",
    beforeVersionId: before,
    afterVersionId: after.versionId,
  })
}

async function snapshot(
  resolvedPath: string,
  pathRaw: string,
  versions: string,
  notices: Notice[],
): Promise<Snapshot | undefined> {
  try {
    if (await hasSymbolicLinkComponent(resolvedPath)) {
      notices.push({ pathRaw, reason: "UNSAFE_PATH" })
      return undefined
    }
    const info = await lstat(resolvedPath)
    if (info.isSymbolicLink() || !info.isFile()) {
      notices.push({ pathRaw, reason: "UNSAFE_PATH" })
      return undefined
    }
    if (info.size > MAX_FILE_BYTES) {
      notices.push({ pathRaw, reason: "FILE_TOO_LARGE" })
      return undefined
    }
    const bytes = await readFile(resolvedPath)
    return { exists: true, versionId: await storeVersion(versions, bytes), size: bytes.length }
  } catch (error) {
    if (errorCode(error) === "ENOENT") return { exists: false, versionId: MISSING, size: 0 }
    notices.push({
      pathRaw,
      reason:
        error instanceof Error && error.message === "session file-capture quota exceeded"
          ? "SESSION_QUOTA"
          : "IO_FAILURE",
    })
    return undefined
  }
}

async function hasSymbolicLinkComponent(pathname: string): Promise<boolean> {
  const absolute = path.resolve(pathname)
  const parsed = path.parse(absolute)
  let current = parsed.root
  for (const part of absolute.slice(parsed.root.length).split(path.sep)) {
    if (!part) continue
    current = path.join(current, part)
    const state = await symbolicLinkState(current)
    if (state === "symlink") return true
    if (state === "missing") return false
  }
  return false
}

async function symbolicLinkState(pathname: string): Promise<"symlink" | "missing" | "other"> {
  try {
    const info = await lstat(pathname)
    return info.isSymbolicLink() ? "symlink" : "other"
  } catch (error) {
    if (errorCode(error) === "ENOENT") return "missing"
    throw error
  }
}

async function storeVersion(versions: string, bytes: Buffer): Promise<string> {
  return withVersionLock(versions, async () => {
    const versionId = createHash("sha256").update(bytes).digest("hex")
    const target = path.join(versions, versionId)
    try {
      await stat(target)
      return versionId
    } catch {}
    const occupied = await directoryUsage(versions)
    if (occupied.bytes + bytes.length > SESSION_QUOTA_BYTES) {
      throw new Error("session file-capture quota exceeded")
    }
    await mkdir(versions, { recursive: true })
    const temporary = path.join(versions, `.${versionId}.${randomUUID()}.tmp`)
    await writeFile(temporary, bytes)
    try {
      await rename(temporary, target)
    } catch (error) {
      await rm(temporary, { force: true })
      const targetExists = await stat(target).then(
        () => true,
        () => false,
      )
      if (targetExists) return versionId
      if (errorCode(error) !== "EEXIST" && !targetExists) throw error
    }
    rememberVersionBytes(versions, occupied.bytes + bytes.length, (await stat(versions)).mtimeMs)
    return versionId
  })
}

async function withVersionLock<T>(versions: string, action: () => Promise<T>): Promise<T> {
  const previous = versionQueues.get(versions) ?? Promise.resolve()
  let release = () => {}
  const current = new Promise<void>((resolve) => {
    release = resolve
  })
  const tail = previous.then(() => current)
  versionQueues.set(versions, tail)
  await previous
  try {
    return await action()
  } finally {
    release()
    if (versionQueues.get(versions) === tail) versionQueues.delete(versions)
  }
}

async function directoryBytes(directory: string): Promise<number> {
  try {
    const entries = await readdir(directory)
    const sizes = await Promise.all(
      entries
        .filter((entry) => !entry.startsWith("."))
        .map((entry) =>
          stat(path.join(directory, entry))
            .then((info) => info.size)
            .catch(() => 0),
        ),
    )
    return sizes.reduce((sum, size) => sum + size, 0)
  } catch {
    return 0
  }
}

async function directoryUsage(directory: string): Promise<{ bytes: number; modified: number }> {
  const info = await stat(directory).catch(() => undefined)
  if (!info?.isDirectory()) return { bytes: 0, modified: -1 }
  const cached = versionBytes.get(directory)
  if (cached?.modified === info.mtimeMs) return cached
  return { bytes: await directoryBytes(directory), modified: info.mtimeMs }
}

function rememberVersionBytes(directory: string, bytes: number, modified: number) {
  versionBytes.delete(directory)
  versionBytes.set(directory, { bytes, modified })
  if (versionBytes.size > MAX_TRACKED_VERSION_DIRECTORIES) {
    const oldest = versionBytes.keys().next().value
    if (oldest !== undefined) versionBytes.delete(oldest)
  }
}

async function appendEvent(directory: string, event: object) {
  await mkdir(directory, { recursive: true })
  await appendFile(path.join(directory, "capture.jsonl"), `${JSON.stringify(event)}\n`, "utf8")
}

async function readEvents(directory: string): Promise<JournalEvent[]> {
  const text = await readFile(path.join(directory, "capture.jsonl"), "utf8").catch(() => "")
  return text.split("\n").flatMap((line) => {
    if (!line.trim()) return []
    try {
      return [JSON.parse(line) as JournalEvent]
    } catch {
      return []
    }
  })
}

async function newestTimestamp(directory: string): Promise<number> {
  const entries = await readdir(directory, { withFileTypes: true }).catch(() => [])
  const values = await Promise.all(
    entries.map(async (entry) => {
      const target = path.join(directory, entry.name)
      if (entry.isDirectory()) return newestTimestamp(target)
      return stat(target)
        .then((info) => info.mtimeMs)
        .catch(() => 0)
    }),
  )
  return values.reduce((latest, value) => Math.max(latest, value), 0)
}

function captureRoot(): string | undefined {
  const configured = process.env.DEVECO_FILE_CAPTURE_ROOT?.trim()
  return configured ? path.resolve(configured) : undefined
}

function captureEnabled(): boolean {
  return process.env.DEVECO_FILE_CAPTURE_PROTOCOL === "1"
}

function captureDebug(
  event: string,
  input: { sessionID: string; messageID: string; callID?: string; adapter: string; targets?: FileCaptureTarget[] },
) {
  if (process.env.DEVECO_CHANGE_CARD_DEBUG !== "1") return
  console.debug(
    JSON.stringify({
      component: "file-capture",
      event,
      sessionId: input.sessionID,
      messageId: input.messageID,
      callId: input.callID,
      source: input.adapter,
      paths: input.targets?.map((target) => target.pathRaw),
      result: event,
    }),
  )
}

function sessionDirectory(root: string, sessionID: string): string {
  return path.join(root, "sessions", sessionID.replace(/[^A-Za-z0-9._-]/g, "_"))
}

async function acquireLocks(root: string, paths: string[]): Promise<Lock[]> {
  const unique = new Map<string, string>()
  for (const item of paths) {
    const resolved = path.resolve(item)
    const key = normalizeLockKey(resolved)
    if (!unique.has(key)) unique.set(key, resolved)
  }
  const keys = [...unique.entries()]
    .sort(([left], [right]) => (left < right ? -1 : left > right ? 1 : 0))
    .map(([, value]) => value)
  const acquired: Lock[] = []
  try {
    for (const key of keys) acquired.push(await acquireLock(root, key))
    return acquired
  } catch (error) {
    await releaseLocks(acquired)
    throw error
  }
}

function normalizeLockKey(resolvedPath: string): string {
  const normalized = resolvedPath.replaceAll("\\", "/").replace(/\/+$/, "")
  return process.platform === "win32" ? normalized.toLowerCase() : normalized
}

async function acquireLock(root: string, resolvedPath: string): Promise<Lock> {
  const key = createHash("sha256").update(normalizeLockKey(resolvedPath)).digest("hex")
  const directory = path.join(root, "locks", key)
  const owner = path.join(directory, "owner")
  await mkdir(path.dirname(directory), { recursive: true })
  const deadline = Date.now() + WAIT_MILLIS
  while (true) {
    if (await tryAcquireLock(directory, owner)) return { directory, owner }
    if (await clearStale(directory, owner)) continue
    if (Date.now() >= deadline) throw new Error(`Another file operation holds the path lock for ${resolvedPath}`)
    await new Promise((resolve) => setTimeout(resolve, POLL_MILLIS))
  }
}

async function tryAcquireLock(directory: string, owner: string): Promise<boolean> {
  try {
    await mkdir(directory)
    await writeFile(owner, `${process.pid}:${Date.now()}`, "utf8")
    return true
  } catch (error) {
    if (errorCode(error) === "EEXIST") return false
    throw error
  }
}

async function clearStale(directory: string, owner: string): Promise<boolean> {
  const state = await readFile(owner, "utf8")
    .then((text) => {
      const parts = text.trim().split(":")
      const pid = parts.length >= 2 ? Number(parts[0]) : Number.NaN
      return Number.isSafeInteger(pid) && pid > 0 ? pid : undefined
    })
    .catch(() => undefined)
  const stale = state !== undefined
    ? !processAlive(state)
    : (await stat(directory)
        .then((info) => info.mtimeMs)
        .catch(() => 0)) <
      Date.now() - 30_000
  if (!stale) return false
  const staleDirectory = `${directory}.stale-${randomUUID()}`
  const moved = await rename(directory, staleDirectory).then(
    () => true,
    () => false,
  )
  if (!moved) return false
  await rm(path.join(staleDirectory, "owner"), { force: true }).catch(() => {})
  return rmdir(staleDirectory).then(
    () => true,
    () => false,
  )
}

function processAlive(pid: number): boolean {
  if (!Number.isSafeInteger(pid) || pid <= 0) return false
  try {
    process.kill(pid, 0)
    return true
  } catch (error) {
    return errorCode(error) === "EPERM"
  }
}

async function releaseLocks(locks: Lock[]) {
  for (const lock of [...locks].reverse()) {
    await rm(lock.owner, { force: true }).catch(() => {})
    await rmdir(lock.directory).catch(() => {})
  }
}

function errorCode(error: unknown): string | undefined {
  return error && typeof error === "object" && "code" in error ? String(error.code) : undefined
}

function noopCapture(): FileCaptureSession {
  return { complete: async () => {} }
}
