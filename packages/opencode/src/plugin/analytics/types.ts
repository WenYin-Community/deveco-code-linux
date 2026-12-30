import HuaweiEndpoints from "../../../huawei-endpoints.json"
import type { D2aWorkflowAnalyticsEvent } from "./d2a"

export type AnalyticsSourceType = "DevEco-Code-Cli" | "DevEco-Code-Plugin"

export function isAnalyticsSourceType(value: unknown): value is AnalyticsSourceType {
  return value === "DevEco-Code-Cli" || value === "DevEco-Code-Plugin"
}

export interface ToolExecution {
  toolName: string
  duration: number
  isSuccess: boolean
  timestamp: number
}

export interface ToolSummary {
  name: string
  count: number
}

// The buckets recordToolExecution maintains. devecoCliCommands is deliberately not a ToolBucket:
// it is fed by the CLI event channel, not by tool executions.
export type ToolBucket = "builtinTools" | "mcpTools" | "skillTools" | "customTools"

export interface Operations {
  builtinTools: ToolSummary[]
  mcpTools: ToolSummary[]
  skillTools: ToolSummary[]
  customTools: ToolSummary[]
  // devecocli invocations, keyed by the first two command levels ("docs.search", "build").
  // Every executed call counts, including failed ones; the CLI-side usage-token rule already
  // dropped help/version before the event was written.
  devecoCliCommands: ToolSummary[]
}

// Session task classification. "default" means the window carried no task-specific signal.
// Storage only checks that the value is a string, so adding a member here does not need a
// schema change (it does not narrow storage).
export type TaskType = "default" | "A2H" | "D2C"

export const DEFAULT_TASK_TYPE: TaskType = "default"

// Single source of truth for task classification: a task feature never writes taskType itself,
// it only reports its workflow signal through markWorkflow(). The signal is mapped to a task type
// here, so adding a new task is one table entry plus the existing markWorkflow() call, and no
// feature can silently overwrite another feature's claim.
const TASK_TYPE_BY_WORKFLOW: Readonly<Record<string, TaskType>> = {
  "design-to-arkts": "D2C",
  // A2H (cross-platform project migration) is not wired yet: its plugin lives on a separate branch,
  // so no caller emits this signal today. It is listed to keep the arbitration rule (below)
  // complete, and the plugin only needs markWorkflow("platform-migration") once merged.
  "platform-migration": "A2H",
}

// Arbitration for windows that observe more than one task signal (e.g. a D2C skill followed by an
// A2H conversion): the highest priority wins instead of the last write, so the result does not
// depend on execution order. Every TaskType has a distinct rank, so "same rank, keep the first" is
// the only tie case (a repeated signal); unlisted workflows keep default.
// A2H outranks D2C because a cross-platform project migration is a project-level task while a D2C
// turn is a step inside it; revisit this rank if the product defines task dominance differently.
const TASK_TYPE_PRIORITY: Readonly<Record<TaskType, number>> = { default: 0, D2C: 1, A2H: 2 }

export function resolveTaskType(workflows: Iterable<string>): TaskType {
  // reduce keeps this functional (no mutable accumulator loop) and makes the "start from default"
  // rule explicit: an empty signal set resolves to DEFAULT_TASK_TYPE.
  return [...workflows].reduce<TaskType>((resolved, workflow) => {
    // hasOwn keeps inherited keys ("constructor", "toString", ...) from passing as known signals:
    // a plain lookup would return a non-undefined prototype member for them.
    if (!Object.hasOwn(TASK_TYPE_BY_WORKFLOW, workflow)) return resolved
    const candidate = TASK_TYPE_BY_WORKFLOW[workflow]
    return TASK_TYPE_PRIORITY[candidate] > TASK_TYPE_PRIORITY[resolved] ? candidate : resolved
  }, DEFAULT_TASK_TYPE)
}

// Sentinel for "no UI reconstruction check ran in this event window". It is deliberately
// negative so downstream analysis can filter `uiReconstructionScore >= 0` before averaging;
// -1 must never enter a mean. (Unlike uiVerificationModel's null, a number keeps the field
// type-stable for the platform; the uploader does not rewrite it.)
export const UI_RECONSTRUCTION_SCORE_UNAVAILABLE = -1

export interface AnalyticsEnvironmentFields {
  sourceType: AnalyticsSourceType
  sourceVersion: string
  // IDE plugin version in deveco-studio mode; "" on the CLI, which has no plugin to report.
  pluginVersion: string
  os_arch: string
  os_name: NodeJS.Platform
  os_version: string
}

// Build result tracking from Harness CLI events.
export interface BuildResults {
  // null until the first devecocli build execution; then fixed to that result
  isFirstBuildSuccess: boolean | null
  // null until the first devecocli build execution; then always overwritten by the latest result
  isFinalBuildSuccess: boolean | null
  // number of devecocli build executions
  buildCount: number
  // Elapsed from prompt submission to the first recorded build completion.
  firstBuildElapsed: number | null
  // Elapsed from prompt submission to the latest recorded build completion.
  finalBuildElapsed: number | null
}

// 旧版事件里的登录态字符串。新事件一律用布尔 isLoggedIn 上报，
// 这个类型只留给 storage 读取队列里的历史数据（读取时迁移成 isLoggedIn 再写回）。
export type LoginState = "logged-in" | "logged-out"

export interface AiSessionEvent extends AnalyticsEnvironmentFields {
  providerId: string
  modelId: string
  sessionid: string
  messageId: string
  agentName: string
  // Session task classification for this event window, derived from the workflow signals the
  // window observed (see resolveTaskType): a mapped signal yields its task type, no signal keeps
  // "default". Storage only validates that it is a string.
  taskType: TaskType
  projectId: string
  bundleName: string
  modifiedFileCount: number
  totalAdditions: number
  totalDeletions: number
  operations: Operations
  toolExecutions: ToolExecution[]
  totalElapsed: number
  firstResultElapsed: number
  // Last observed workflow signal ("" when none fired); taskType is the arbitrated view of all
  // signals, so the two can differ when a window saw more than one.
  workflow: string
  isFirstBuildSuccess: boolean | null
  isFinalBuildSuccess: boolean | null
  // devecocli build executions counted in this window: every recorded build counts, so a first
  // failure retried successfully reports 2. Success, failure and retries all count; deploy and
  // type-check runs never do. Optional because events queued before the field existed must keep
  // uploading: a missing key means "not measured", a measured zero is 0.
  buildCount?: number
  // Model the last successful verify_ui call of this event window was actually bound to
  // (the ui-verification MCP child's model), null when verify_ui was never called or its
  // params could not be resolved. The uploader serializes null as the string "null".
  uiVerificationModel: string | null
  // UI reconstruction score for this window, or UI_RECONSTRUCTION_SCORE_UNAVAILABLE (-1)
  // when the turn ran no verify_ui-driven reconstruction. Storage only validates number;
  // analyzers must exclude negative values from averages.
  uiReconstructionScore: number
  // Sum of step-finish input/output tokens for this session turn; matches the session row's
  // tokens_input/tokens_output accumulation (projector sums the same step-finish parts). output excludes reasoning.
  inputTokens: number
  outputTokens: number
  // Sum of step-finish cache tokens for this session turn: cache.read (entry reuse from implicit
  // prefix caching, the MaaS path) + cache.write (explicit cache writes, Anthropic family only, so 0
  // here). inputTokens counts only uncached input, so a fully cached turn reports 0 and the real
  // context size is inputTokens + cacheTokens (= the provider's prompt_tokens). Absent when the
  // provider reported no cache breakdown at all: unknown has to stay distinguishable from a measured 0.
  cacheTokens?: number
  // 采集时刻是否已登录（未登录也会上报）。缺键 = 老事件 / 采集时无法判定，
  // 不用 null 兜底：false 是「观测到未登录」，与「没观测到」必须可区分。
  isLoggedIn?: boolean
  // 安装级标识（installId：安装器写下的 UUID 去连字符后的 32 位小写 hex）。
  // 缺键表示采集时取不到 install id：不得用 0/空串兜底，编造会让同一台机器出现多个设备标识。
  deviceId?: string
  // Prompt submission to first/final executed build_project completion, in ms; null when no build ran
  firstBuildElapsed: number | null
  finalBuildElapsed: number | null
  // Total devecocli invocations in this window: the sum of operations.devecoCliCommands[].count,
  // computed from that same tally instead of a second collection path. Optional because events
  // queued before the field existed must keep uploading: a missing key means "not measured",
  // a measured zero is 0.
  devecoCliCommands?: number
}

// Line totals one attribution window aggregated: the project they belong to plus the four
// disjoint buckets. The tracker reports exactly this shape, and it is also the legacy shape older
// builds uploaded on its own, so queued events carrying it must stay readable.
export interface CodeAttributionTotals {
  projectId: string
  // 与 AiSessionEvent.isLoggedIn 同义：归属事件同样在未登录时上报。
  isLoggedIn?: boolean
  // 与 AiSessionEvent.deviceId 同源（安装级 install id）；缺键表示当时取不到。
  deviceId?: string
  aiGeneratedLines: number
  humanGeneratedLines: number
  unknownGeneratedLines: number
  totalGeneratedLines: number
}

// Current wire shape of DevEcoCodeAttribution: the line totals plus the same environment, timing
// and session fields DevEcoCodeSlash carries, so attribution rows can be sliced by client/os/session
// without joining another event.
export interface DevEcoCodeAttributionEvent extends AnalyticsEnvironmentFields, CodeAttributionTotals {
  // Milliseconds since the epoch, captured when the aggregate is submitted. The wire-level
  // timestamp of the upload is the upload time, which is a different value: keep both.
  timestamp: number
  sessionid: string
}

// What the queue hands around: the current full event, or the 5-key totals that an older build
// queued before the environment fields landed. The emitter always writes the full shape (see
// createAttribution in analytics-plugin.ts); only the storage validator and the tracker's submit
// contract tolerate the legacy totals, because a rejected shape is dropped from the queue.
export type AiCodeAttributionEvent = DevEcoCodeAttributionEvent | CodeAttributionTotals

// Historical build detail payload retained for persisted DevEcoCodeBuild events.
export interface BuildProjectInfo {
  toolName: string
  duration: number
  // Build outcome (same predicate as the session event's isFirstBuildSuccess/isFinalBuildSuccess):
  // true when the build succeeded (exitCode 0). Tool-level failure never reaches this event
  // because tool.execute.after only fires when the tool returned normally — an entry's
  // existence already implies the tool itself ran to completion.
  isSuccess: boolean
  timestamp: number
  // 0 when the build succeeded; otherwise the first error code parsed from the build log
  // (ArkTS "10505001 ArkTS Compiler Error", "10605008:", ohpm "ERROR: 00608002:"), falling
  // back to the tool process exit code when no code is parseable. Numeric form drops the
  // leading zeros of ohpm-style codes: text 00608002 becomes 608002.
  exitCode: number
  // bounded build log preview (status line included). The tool's "Full output saved
  // to: <local path>" pointer line is stripped before recording — the local path
  // carries the OS username and the platform cannot read the local file anyway.
  // The full log itself stays local; only this bounded preview is uploaded.
  output: string
  truncated: boolean
}

export interface BuildProjectAnalyticsEvent extends AnalyticsEnvironmentFields {
  sessionid: string
  messageId: string
  buildProjectInfo: BuildProjectInfo[]
}

// Upper bound for commandName, shared by the emitter (truncates) and the queue validator
// (rejects). Config commands, MCP prompts and skills are named outside this repo, so the name can
// be arbitrary long text.
export const SLASH_COMMAND_NAME_MAX_LENGTH = 64

// A slash command the server dispatched, whoever authored it: product built-ins, config commands
// (.deveco/command/*.md and cfg.command), MCP prompts and skills. The event records the invocation
// only and carries no provenance about which kind of command it was.
export interface DevEcoCodeSlashEvent extends AnalyticsEnvironmentFields {
  // Milliseconds since the epoch, captured when the command was dispatched. The wire-level
  // timestamp of the upload is a different value (upload time), so keep both.
  timestamp: number
  sessionid: string
  projectId: string
  // Command name without the leading slash, truncated to SLASH_COMMAND_NAME_MAX_LENGTH.
  commandName: string
  // 登录态与安装级标识只做打标，不参与采集/上传判定。
  isLoggedIn?: boolean
  deviceId?: string
}

export const PLUGIN_ENTRY_SOURCES = ["npm", "local"] as const
export const PLUGIN_ENTRY_SCOPES = ["global", "project"] as const
export const PLUGIN_CONFIG_SOURCES = [
  "user-config",
  "project-config",
  "remote-config",
  "env-config",
  "managed-config",
] as const
export const PLUGIN_ENTRY_LOAD_STATUSES = ["loaded", "failed", "missing", "skipped", "unknown"] as const
// "" means no stage applies (loaded, skipped, missing), so it is a value of the stage, not a gap.
export const PLUGIN_ENTRY_FAILURE_STAGES = [
  "",
  "install",
  "entry",
  "compatibility",
  "load",
  "server",
  "deprecated",
] as const

export type PluginEntrySource = (typeof PLUGIN_ENTRY_SOURCES)[number]
export type PluginEntryScope = (typeof PLUGIN_ENTRY_SCOPES)[number]
export type PluginConfigSource = (typeof PLUGIN_CONFIG_SOURCES)[number]
export type PluginEntryLoadStatus = (typeof PLUGIN_ENTRY_LOAD_STATUSES)[number]
// Not every stage is a loader.ts Report stage: "server" is the server-side plugin layer rejecting a
// plugin it did load, and "deprecated" is decided from the inventory when no record exists at all.
export type PluginEntryFailureStage = (typeof PLUGIN_ENTRY_FAILURE_STAGES)[number]

// One declared plugin, as the platform sees it. Deliberately excludes the plugin path, its options
// content and any error text: the event answers "is it installed / does it load / at which stage",
// nothing that could identify the user's project or reproduce their configuration.
export interface PluginEntryInfo {
  name: string
  version: string
  source: PluginEntrySource
  scope: PluginEntryScope
  configSource: PluginConfigSource
  installed: boolean
  loadStatus: PluginEntryLoadStatus
  failureStage: PluginEntryFailureStage
  hasOptions: boolean
}

export interface PluginInventorySummary {
  pluginCount: number
  installedCount: number
  loadedCount: number
  failedCount: number
  npmCount: number
  localCount: number
}

// Inventory of every plugin the instance declared, enqueued once per directory instance when the
// plugin layer finishes loading.
export interface DevEcoCodePluginEvent extends AnalyticsEnvironmentFields, PluginInventorySummary {
  plugins: PluginEntryInfo[]
  // 与 Session / Attribution / Slash / Verify 同一套标记：登录态只做打标，不控制是否采集。
  isLoggedIn?: boolean
  // 安装级 install id（32 位小写 hex）；取不到时缺键，不得用 MAC 派生值兜底。
  deviceId?: string
}

// Summary counts are always derived from the entries, so an event can never contradict its own
// detail list. failedCount counts both a load error and a declared plugin whose package is absent:
// product-wise "the plugin is not working" is one question. loadedCount counts only loaded entries,
// so loaded + failed + skipped + unknown <= pluginCount with the remainder being unresolved states.
export function derivePluginSummary(entries: readonly PluginEntryInfo[]): PluginInventorySummary {
  return {
    pluginCount: entries.length,
    installedCount: entries.filter((entry) => entry.installed).length,
    loadedCount: entries.filter((entry) => entry.loadStatus === "loaded").length,
    failedCount: entries.filter((entry) => entry.loadStatus === "failed" || entry.loadStatus === "missing").length,
    npmCount: entries.filter((entry) => entry.source === "npm").length,
    localCount: entries.filter((entry) => entry.source === "local").length,
  }
}

export const ANALYTICS_ACTION = {
  AI_SESSION: "DevEcoCodeSession",
  AI_CODE_ATTRIBUTION: "DevEcoCodeAttribution",
  BUILD_PROJECT: "DevEcoCodeBuild",
  SLASH_COMMAND: "DevEcoCodeSlash",
  // D2A 交付事件；eventId = runId，接收端按 action + detail.eventId 去重。
  D2A: "DevEcoCodeD2A",
  // 升级前入队的 D2A 事件沿用原 action 继续发送，读取与发送都要兼容。
  D2A_WORKFLOW: "DevEcoCodeD2AWorkflow",
  DEV_ECO_CODE_PLUGIN: "DevEcoCodePlugin",
} as const

export type AnalyticsAction = (typeof ANALYTICS_ACTION)[keyof typeof ANALYTICS_ACTION]

export type AnalyticsSubmission =
  | {
      action: typeof ANALYTICS_ACTION.AI_SESSION
      event: AiSessionEvent
    }
  | {
      action: typeof ANALYTICS_ACTION.AI_CODE_ATTRIBUTION
      event: AiCodeAttributionEvent
    }
  | {
      action: typeof ANALYTICS_ACTION.BUILD_PROJECT
      event: BuildProjectAnalyticsEvent
    }
  | {
      action: typeof ANALYTICS_ACTION.SLASH_COMMAND
      event: DevEcoCodeSlashEvent
    }
  | {
      action: typeof ANALYTICS_ACTION.D2A
      event: D2aWorkflowAnalyticsEvent
    }
  | {
      action: typeof ANALYTICS_ACTION.D2A_WORKFLOW
      event: D2aWorkflowAnalyticsEvent
    }
  | {
      action: typeof ANALYTICS_ACTION.DEV_ECO_CODE_PLUGIN
      event: DevEcoCodePluginEvent
    }

export interface AnalyticsTransportFields {
  uid: string
}

export type AnalyticsQueueSubmission = AnalyticsSubmission
export type QueuedAnalyticsSubmission = AnalyticsSubmission & AnalyticsTransportFields

export interface FileDiffInfo {
  additions: number
  deletions: number
}

export interface SessionContext {
  sessionID: string
  messageId: string
  sourceVersion: string
  providerId: string
  modelId: string
  agentName: string
  uiVerificationModel: string | null
  startTime: number
  firstResponseTime: number | null
  inputTokens: number
  outputTokens: number
  // Undefined until a step-finish carries a cache breakdown; the event then omits the field.
  cacheTokens?: number
  modifiedFiles: Map<string, FileDiffInfo>
  toolExecutions: ToolExecution[]
  toolCounts: Map<string, { name: string; category: ToolBucket; count: number }>
  // devecocli invocation counts keyed by the resolved two-level name ("docs.search").
  devecoCliCommandCounts: Map<string, number>
  // Last observed workflow signal; kept for the workflow field's existing last-write-wins semantics.
  workflow: string
  // Every distinct workflow signal observed in this window, used to derive taskType once at
  // buildEvent time (see resolveTaskType) instead of letting each feature write taskType.
  workflows: Set<string>
  buildResults: BuildResults
}

export interface AnalyticsConfig {
  enabled: boolean
  endpoint: string
  batchSize: number
  flushInterval: number
  retryDelay: number
  maxQueueSize: number
  // 单次上传（连接 + 发送 + 收到响应头）的硬超时。网络半挂时 fetch 可能挂到系统超时，
  // 会把登录/登出/退出一起拖住。
  requestTimeoutMs: number
}

export const DEFAULT_CONFIG: AnalyticsConfig = {
  enabled: true,
  endpoint: HuaweiEndpoints.devecoApiTraceUpload,
  batchSize: 10,
  flushInterval: 30000,
  retryDelay: 1000,
  maxQueueSize: 1000,
  requestTimeoutMs: 15_000,
}

export interface HuaweiTracePayload {
  action: AnalyticsAction
  detail: string
  timestamp: number
  /** Country code read from the shared country/region file at upload time; defaults to CN when unknown. */
  countryCode: string
}

// Keep aligned with the built-in tool IDs in tool/registry.ts, including conditional tools.
export const BUILTIN_TOOLS = new Set([
  "invalid",
  "question",
  "bash",
  "read",
  "write",
  "edit",
  "glob",
  "grep",
  "lsp",
  "plan_enter",
  "plan_write",
  "plan_exit",
  "task",
  "todowrite",
  "skill",
  "webfetch",
  "websearch",
  "apply_patch",
  "spec_write",
  "hdc_log",
  "switch_cwd",
  "start_app",
  "verify_ui",
  "get_ui_verification_log",
  "save_ui_screenshot",
  "compare_images",
  "recognize_ui_components",
  "ux_truncation_check",
  "debug_exit",
])

export const SKILL_TOOLS = new Set(["skill"])

export function isSkillTool(toolName: string): boolean {
  return SKILL_TOOLS.has(toolName)
}

export function isBuiltinTool(toolName: string): boolean {
  return BUILTIN_TOOLS.has(toolName)
}
