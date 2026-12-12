import { and, desc, eq, inArray, isNull } from "drizzle-orm"
import path from "path"
import { WorkspaceTable } from "@opencode-ai/core/control-plane/workspace.sql"
import { Database } from "@opencode-ai/core/database/database"
import { ProjectV2 } from "@opencode-ai/core/project"
import { MessageTable, PartTable, SessionTable } from "@opencode-ai/core/session/sql"
import { SessionSchema } from "@opencode-ai/core/session/schema"
import { WorkspaceV2 } from "@opencode-ai/core/workspace"
import { Effect, Schema } from "effect"

export const ARTIFACT_KINDS = [
  "word",
  "pdf",
  "ppt",
  "html",
  "markdown",
  "code",
  "image",
  "video",
  "table",
  "other",
] as const
export const ArtifactKind = Schema.Literals(ARTIFACT_KINDS)
export type ArtifactKind = Schema.Schema.Type<typeof ArtifactKind>

export const Scope = Schema.Struct({
  projectID: Schema.String,
  workspaceID: Schema.optional(Schema.String),
  directory: Schema.String,
  displayName: Schema.String,
}).annotate({ identifier: "SearchScope" })

export const SessionHit = Schema.Struct({
  sessionID: Schema.String,
  title: Schema.String,
  scope: Scope,
  snippet: Schema.String,
  updatedAt: Schema.Finite,
  archived: Schema.Boolean,
  matchCount: Schema.Finite,
}).annotate({ identifier: "SearchSessionHit" })

export const GroupHit = Schema.Struct({
  scope: Scope,
  name: Schema.String,
  sessionCount: Schema.Finite,
  updatedAt: Schema.Finite,
}).annotate({ identifier: "SearchGroupHit" })

export const ArtifactHit = Schema.Struct({
  scope: Scope,
  sessionID: Schema.String,
  path: Schema.String,
  relativePath: Schema.String,
  name: Schema.String,
  kind: ArtifactKind,
  sizeBytes: Schema.optional(Schema.Finite),
  updatedAt: Schema.Finite,
  status: Schema.Literal("added"),
}).annotate({ identifier: "SearchArtifactHit" })

export const Totals = Schema.Struct({
  all: Schema.Finite,
  sessions: Schema.Finite,
  groups: Schema.Finite,
  artifacts: Schema.Finite,
}).annotate({ identifier: "SearchTotals" })

export const Result = Schema.Struct({
  sessions: Schema.Array(SessionHit),
  groups: Schema.Array(GroupHit),
  artifacts: Schema.Array(ArtifactHit),
  totals: Totals,
}).annotate({ identifier: "SearchResult" })
export type Result = Schema.Schema.Type<typeof Result>

export type Kind = "all" | "session" | "group" | "artifact"

export type Input = {
  projectID: string
  projectName?: string
  projectDirectory: string
  q: string
  kind?: Kind
  workspaceID?: string
  artifactKinds?: ArtifactKind[]
  limit?: number
  offset?: number
}

type CachedDoc = {
  projectID: string
  updatedAt: number
  title: string
  body: string
  artifacts: {
    path: string
    relativePath: string
    name: string
    kind: ArtifactKind
  }[]
}

const cache = new Map<string, CachedDoc>()

export function clearCache() {
  cache.clear()
}

export const search = Effect.fn("SessionSearch.search")(function* (input: Input) {
  const { db } = yield* Database.Service
  const terms = keywords(input.q)
  if (!terms.length) return empty()

  const projectID = ProjectV2.ID.make(input.projectID)
  const workspaceID = input.workspaceID ? WorkspaceV2.ID.make(input.workspaceID) : undefined
  const conditions = [eq(SessionTable.project_id, projectID), isNull(SessionTable.parent_id)]
  if (workspaceID) conditions.push(eq(SessionTable.workspace_id, workspaceID))
  const sessions = yield* db
    .select()
    .from(SessionTable)
    .where(and(...conditions))
    .orderBy(desc(SessionTable.time_updated))
    .all()
    .pipe(Effect.orDie)

  const workspaces = yield* db
    .select()
    .from(WorkspaceTable)
    .where(eq(WorkspaceTable.project_id, projectID))
    .all()
    .pipe(Effect.orDie)
  const workspaceByID = new Map(workspaces.map((workspace) => [workspace.id, workspace]))

  const missing = sessions.filter((session) => cache.get(session.id)?.updatedAt !== session.time_updated)
  if (missing.length) {
    const ids = missing.map((session) => SessionSchema.ID.make(session.id))
    const [messages, parts] = yield* Effect.all(
      [
        db
          .select({ sessionID: MessageTable.session_id, id: MessageTable.id, data: MessageTable.data })
          .from(MessageTable)
          .where(inArray(MessageTable.session_id, ids))
          .all()
          .pipe(Effect.orDie),
        db
          .select({ sessionID: PartTable.session_id, messageID: PartTable.message_id, data: PartTable.data })
          .from(PartTable)
          .where(inArray(PartTable.session_id, ids))
          .all()
          .pipe(Effect.orDie),
      ],
      { concurrency: "unbounded" },
    )
    const roles = new Map(messages.map((message) => [message.id, message.data.role]))
    const text = new Map<string, string[]>()
    for (const part of parts) {
      if (roles.get(part.messageID) !== "user" && roles.get(part.messageID) !== "assistant") continue
      if (part.data.type !== "text" || !("text" in part.data) || typeof part.data.text !== "string") continue
      if ("synthetic" in part.data && part.data.synthetic) continue
      if ("ignored" in part.data && part.data.ignored) continue
      const value = part.data.text.trim()
      if (!value) continue
      const current = text.get(part.sessionID)
      if (current) current.push(value)
      else text.set(part.sessionID, [value])
    }
    const artifacts = new Map<string, CachedDoc["artifacts"]>()
    for (const message of messages) {
      if (message.data.role !== "user" || !("summary" in message.data)) continue
      const summary = message.data.summary
      if (!summary || typeof summary !== "object") continue
      for (const diff of summary.diffs ?? []) {
        if (diff.status !== "added" || !diff.file) continue
        const session = missing.find((item) => item.id === message.sessionID)
        if (!session) continue
        const absolute = resolveArtifactPath(diff.file, session.directory)
        const next = {
          path: absolute,
          relativePath: relativeArtifactPath(absolute, session.directory),
          name: path.basename(absolute),
          kind: artifactKind(absolute),
        }
        const current = artifacts.get(message.sessionID)
        if (current) {
          if (!current.some((artifact) => artifact.path === next.path)) current.push(next)
        } else {
          artifacts.set(message.sessionID, [next])
        }
      }
    }
    for (const session of missing) {
      cache.set(session.id, {
        projectID: input.projectID,
        updatedAt: session.time_updated,
        title: session.title,
        body: normalize((text.get(session.id) ?? []).join(" ")),
        artifacts: (artifacts.get(session.id) ?? []).sort((a, b) => a.relativePath.localeCompare(b.relativePath)),
      })
    }
  }
  if (!workspaceID) {
    const live = new Set<string>(sessions.map((session) => session.id))
    for (const [sessionID, doc] of cache) {
      if (doc.projectID === input.projectID && !live.has(sessionID)) cache.delete(sessionID)
    }
  }

  const scope = (session: (typeof sessions)[number]) => sessionScope(session, input, workspaceByID)
  const sessionHits = sessions
    .flatMap((session) => {
      const doc = cache.get(session.id)
      if (!doc) return []
      const title = doc.title.toLowerCase()
      const body = doc.body.toLowerCase()
      const bodyMatch = matches(body, terms)
      if (!matches(`${title}\n${body}`, terms)) return []
      const base = exactTitleScore(title, input.q) + countMatches(title, terms) * 20 + countMatches(body, terms)
      return [
        {
          sessionID: session.id,
          title: session.title,
          scope: scope(session),
          snippet: bodyMatch ? snippet(doc.body, terms) : "",
          updatedAt: session.time_updated,
          archived: session.time_archived !== null,
          matchCount: countMatches(title, terms) + countMatches(body, terms),
          score: base,
        },
      ]
    })
    .sort((a, b) => b.score - a.score || b.updatedAt - a.updatedAt)

  const groupData = new Map<string, { scope: ReturnType<typeof scope>; sessionCount: number; updatedAt: number }>()
  for (const session of sessions) {
    const sessionScope = scope(session)
    const key = scopeKey(sessionScope)
    const current = groupData.get(key)
    if (current) {
      current.sessionCount++
      current.updatedAt = Math.max(current.updatedAt, session.time_updated)
    } else {
      groupData.set(key, { scope: sessionScope, sessionCount: 1, updatedAt: session.time_updated })
    }
  }
  const groupHits = [...groupData.values()]
    .flatMap((group) => {
      const name = group.scope.displayName.toLowerCase()
      if (!matches(name, terms)) return []
      return [
        {
          scope: group.scope,
          name: group.scope.displayName,
          sessionCount: group.sessionCount,
          updatedAt: group.updatedAt,
          score: exactTitleScore(name, input.q),
        },
      ]
    })
    .sort((a, b) => b.score - a.score || b.updatedAt - a.updatedAt)

  const kinds = new Set(input.artifactKinds ?? [])
  const artifactMap = new Map<string, Result["artifacts"][number] & { score: number }>()
  for (const session of sessions) {
    const doc = cache.get(session.id)
    if (!doc) continue
    const sessionScope = scope(session)
    for (const artifact of doc.artifacts) {
      if (kinds.size && !kinds.has(artifact.kind)) continue
      const relative = artifact.relativePath.toLowerCase()
      const name = artifact.name.toLowerCase()
      if (!matches(relative, terms)) continue
      const key = `${scopeKey(sessionScope)}\u0000${artifact.path}`
      const next = {
        scope: sessionScope,
        sessionID: session.id,
        path: artifact.path,
        relativePath: artifact.relativePath,
        name: artifact.name,
        kind: artifact.kind,
        updatedAt: session.time_updated,
        status: "added" as const,
        score: countMatches(name, terms) * 20 + countMatches(relative, terms),
      }
      const current = artifactMap.get(key)
      if (!current || current.updatedAt < next.updatedAt) artifactMap.set(key, next)
    }
  }
  const artifactHits = [...artifactMap.values()].sort((a, b) => b.score - a.score || b.updatedAt - a.updatedAt)

  const limit = Math.min(Math.max(input.limit ?? 20, 1), 100)
  const offset = Math.max(input.offset ?? 0, 0)
  const kindsToReturn = input.kind ?? "all"
  const page = <T extends { score: number }>(items: T[]) =>
    items.slice(offset, offset + limit).map(({ score: _, ...item }) => item)
  const result = {
    sessions: kindsToReturn === "all" || kindsToReturn === "session" ? page(sessionHits) : [],
    groups: kindsToReturn === "all" || kindsToReturn === "group" ? page(groupHits) : [],
    artifacts: kindsToReturn === "all" || kindsToReturn === "artifact" ? page(artifactHits) : [],
    totals: {
      all: sessionHits.length + groupHits.length + artifactHits.length,
      sessions: sessionHits.length,
      groups: groupHits.length,
      artifacts: artifactHits.length,
    },
  }
  return result satisfies Result
})

function empty(): Result {
  return {
    sessions: [],
    groups: [],
    artifacts: [],
    totals: { all: 0, sessions: 0, groups: 0, artifacts: 0 },
  }
}

function keywords(value: string) {
  return value.trim().toLowerCase().split(/\s+/).filter(Boolean).slice(0, 20)
}

function normalize(value: string) {
  return value.replace(/\s+/g, " ").trim()
}

function matches(value: string, terms: string[]) {
  return terms.every((term) => value.includes(term))
}

function countMatches(value: string, terms: string[]) {
  return terms.reduce((total, term) => total + value.split(term).length - 1, 0)
}

function exactTitleScore(title: string, query: string) {
  const value = query.trim().toLowerCase()
  if (!value) return 0
  if (title === value) return 400
  if (title.startsWith(value)) return 300
  if (title.includes(value)) return 200
  return 0
}

function snippet(value: string, terms: string[]) {
  const lower = value.toLowerCase()
  const first = terms
    .map((term) => lower.indexOf(term))
    .filter((index) => index >= 0)
    .sort((a, b) => a - b)[0]
  if (first === undefined) return value.slice(0, 120)
  const start = Math.max(0, first - 48)
  const end = Math.min(value.length, first + 72)
  return `${start > 0 ? "..." : ""}${value.slice(start, end).trim()}${end < value.length ? "..." : ""}`
}

function sessionScope(
  session: typeof SessionTable.$inferSelect,
  input: Input,
  workspaces: Map<string, typeof WorkspaceTable.$inferSelect>,
) {
  const workspace = session.workspace_id ? workspaces.get(session.workspace_id) : undefined
  const projectName = input.projectName?.trim() || path.basename(input.projectDirectory) || "Project"
  const displayName = workspace
    ? `${projectName} / ${workspace.name.trim() || workspace.id}`
    : path.resolve(session.directory) === path.resolve(input.projectDirectory)
      ? projectName
      : path.basename(session.directory)
  return {
    projectID: session.project_id,
    workspaceID: session.workspace_id ?? undefined,
    directory: workspace?.directory || session.directory,
    displayName,
  }
}

function scopeKey(scope: Result["sessions"][number]["scope"]) {
  if (scope.workspaceID) return `${scope.projectID}:${scope.workspaceID}`
  return `${scope.projectID}:dir:${scope.directory.replaceAll("\\", "/")}`
}

function resolveArtifactPath(file: string, directory: string) {
  if (path.isAbsolute(file)) return path.normalize(file)
  return path.resolve(directory, file)
}

function relativeArtifactPath(file: string, directory: string) {
  const relative = path.relative(directory, file).replaceAll("\\", "/")
  return relative && !relative.startsWith("../") ? relative : file.replaceAll("\\", "/")
}

function artifactKind(file: string): ArtifactKind {
  const ext = path.extname(file).toLowerCase()
  if ([".doc", ".docx", ".odt", ".rtf"].includes(ext)) return "word"
  if (ext === ".pdf") return "pdf"
  if ([".ppt", ".pptx", ".odp"].includes(ext)) return "ppt"
  if ([".html", ".htm"].includes(ext)) return "html"
  if ([".md", ".markdown", ".mdx"].includes(ext)) return "markdown"
  if (ext === ".csv" || ext === ".tsv" || ext === ".xls" || ext === ".xlsx" || ext === ".ods") return "table"
  if ([".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg", ".bmp", ".ico"].includes(ext)) return "image"
  if ([".mp4", ".mov", ".mkv", ".webm", ".avi", ".m4v"].includes(ext)) return "video"
  if (
    [
      ".js",
      ".jsx",
      ".ts",
      ".tsx",
      ".kt",
      ".kts",
      ".java",
      ".c",
      ".h",
      ".cpp",
      ".hpp",
      ".rs",
      ".go",
      ".py",
      ".rb",
      ".php",
      ".swift",
      ".gradle",
      ".json",
      ".json5",
      ".yaml",
      ".yml",
      ".toml",
      ".xml",
      ".sh",
      ".zsh",
      ".bash",
      ".css",
      ".scss",
      ".sql",
      ".ets",
    ].includes(ext)
  )
    return "code"
  return "other"
}

export * as SessionSearch from "./search"
