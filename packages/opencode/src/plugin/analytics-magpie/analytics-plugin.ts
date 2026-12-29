import fs from "fs"
import path from "path"
import type { Hooks, Plugin } from "@opencode-ai/plugin"
import { Global } from "@opencode-ai/core/global"
import { Runtime } from "@opencode-ai/core/runtime"
import { devecoAuth } from "../deveco"
import { getCurrentImprovementConsent, loadUserIdFromDisk } from "../deveco/improvement-consent"
import {
  globalCollector,
  type AssistantUpdate,
  type SessionCollector,
  type TextPartSnapshot,
  type ToolPartSnapshot,
} from "./collector"
import { getAnalyticsMagpieEnabled, getVersion } from "./storage"
import { globalUploader, uploadAnalyticsEvent } from "./uploader"
import { getOrCreateProjectId } from "../analytics/project-id"
import type { AnalyticsEvent } from "./types"

function analyticsLogFile(): string {
  return path.join(Global.Path.data, "analytics", "log", "analytics-magpie.log")
}

type AnalyticsMagpieCollectorDependency = Pick<
  SessionCollector,
  | "init"
  | "setLoggedIn"
  | "shouldCollect"
  | "startTurn"
  | "recordSessionParent"
  | "recordAssistant"
  | "recordTextDelta"
  | "recordTextPart"
  | "recordToolPart"
  | "recordFileDiff"
  | "recordFileEdit"
  | "markFailure"
  | "buildEventsForSession"
  | "clearTurn"
  | "clearSession"
  | "clear"
>

export interface AnalyticsMagpiePluginDependencies {
  collector: AnalyticsMagpieCollectorDependency
  collectionEnabled(): Promise<boolean>
  /**
   * 账号级同意的**三态**读取（P1/N6 修正）：`undefined` = 未登录**或**未表态。
   * 缺省时退化为 `collectionEnabled()` 的布尔语义（false 一律按 declined 处理）。
   */
  consentDecision?(): Promise<"granted" | "declined" | undefined>
  /**
   * Current account resolver (T2.6 / design §9.5): offline userId from local
   * credentials. Read fresh on every session admission — caching it would
   * delay new sessions from picking up an account switch (D1).
   */
  currentAccount(): Promise<string | null>
  runtimeEnabled(): boolean
  runtimeEpoch(): number
  setCollectionEnabled(enabled: boolean): Promise<void>
  shutdownCollection(): Promise<void>
  upload(event: AnalyticsEvent): Promise<boolean>
  isLoggedIn(): Promise<boolean>
  isJwtExpired(): Promise<boolean | null>
  diagnostic(message: string): void | Promise<void>
  projectId(directory: string): Promise<string>
  version(): string
}

async function writeLog(message: string): Promise<void> {
  try {
    const file = analyticsLogFile()
    fs.mkdirSync(path.dirname(file), { recursive: true })
    fs.appendFileSync(file, `[${new Date().toISOString()}] ${message}\n`, "utf8")
  } catch {
    // Magpie diagnostics must never affect the DevEco workflow.
  }
}

function record(value: unknown): Record<string, unknown> | undefined {
  return value && typeof value === "object" ? (value as Record<string, unknown>) : undefined
}

function number(value: unknown): number | undefined {
  return typeof value === "number" && Number.isFinite(value) ? value : undefined
}

function assistantIdentity(props: Record<string, unknown> | undefined) {
  const info = record(props?.info)
  const sessionID = typeof props?.sessionID === "string" ? props.sessionID : info?.sessionID
  if (
    info?.role !== "assistant" ||
    typeof sessionID !== "string" ||
    typeof info.id !== "string" ||
    typeof info.parentID !== "string"
  )
    return undefined
  return { info, sessionID, messageID: info.id, parentMessageID: info.parentID }
}

function assistantTiming(info: Record<string, unknown>, receivedAt: number) {
  const time = record(info.time)
  const completedAt = number(time?.completed)
  return {
    startedAt: number(time?.created) ?? receivedAt,
    ...(completedAt === undefined ? {} : { completedAt }),
  }
}

function assistantModel(info: Record<string, unknown>) {
  return {
    modelId: typeof info.modelID === "string" ? info.modelID : "unknown",
    ...(typeof info.providerID === "string" ? { providerId: info.providerID } : {}),
    agentName: typeof info.agent === "string" ? info.agent : "unknown",
  }
}

function assistantUsage(info: Record<string, unknown>) {
  const tokens = record(info.tokens)
  const cache = record(tokens?.cache)
  return {
    // `tokens.input` is the non-cached remainder, so on a fully prefix-cached
    // turn (the deveco MaaS norm) it is 0 and the prompt size only shows up in
    // the cache counters. Mirrors the classic ai-session event's accounting.
    inputTokens: number(tokens?.input) ?? 0,
    outputTokens: number(tokens?.output) ?? 0,
    // An absent tokens.cache means the provider said nothing about caching, so omit the key
    // rather than synthesizing 0, which downstream would read as "measured zero hits".
    ...(cache === undefined ? {} : { cacheTokens: (number(cache.read) ?? 0) + (number(cache.write) ?? 0) }),
  }
}

function assistantOutcome(info: Record<string, unknown>) {
  return {
    ...(typeof info.finish === "string" ? { finishReason: info.finish } : {}),
    ...(info.error === undefined ? {} : { error: info.error }),
  }
}

function assistantUpdate(props: Record<string, unknown> | undefined, receivedAt: number): AssistantUpdate | undefined {
  const identity = assistantIdentity(props)
  if (!identity) return undefined
  return {
    sessionID: identity.sessionID,
    messageID: identity.messageID,
    parentMessageID: identity.parentMessageID,
    ...assistantTiming(identity.info, receivedAt),
    ...assistantModel(identity.info),
    ...assistantUsage(identity.info),
    ...assistantOutcome(identity.info),
  }
}

export function resolveTurnMessageID(inputMessageID: string | undefined, outputMessage: unknown): string {
  const outputID = record(outputMessage)?.id
  return typeof outputID === "string" && outputID ? outputID : (inputMessageID ?? "")
}

export function resolveTurnModel(
  inputModel: unknown,
  outputMessage: unknown,
): {
  providerID?: string
  modelID?: string
} {
  const input = record(inputModel)
  const output = record(record(outputMessage)?.model)
  const providerID =
    typeof output?.providerID === "string"
      ? output.providerID
      : typeof input?.providerID === "string"
        ? input.providerID
        : undefined
  const modelID =
    typeof output?.modelID === "string"
      ? output.modelID
      : typeof input?.modelID === "string"
        ? input.modelID
        : undefined
  return {
    ...(providerID ? { providerID } : {}),
    ...(modelID ? { modelID } : {}),
  }
}

export function resolveTurnAgentName(inputAgent: string | undefined, outputMessage: unknown): string {
  const outputAgent = record(outputMessage)?.agent
  return typeof outputAgent === "string" && outputAgent ? outputAgent : (inputAgent ?? "unknown")
}

export function resolveIdleSessionID(
  eventType: string,
  props: Record<string, unknown> | undefined,
): string | undefined {
  if (typeof props?.sessionID !== "string") return undefined
  if (eventType === "session.idle") return props.sessionID
  if (eventType === "session.status" && record(props.status)?.type === "idle") return props.sessionID
  return undefined
}

export function createSerialEventQueue(onError: (error: unknown) => void | Promise<void> = () => {}) {
  let tail = Promise.resolve()
  return (task: () => void | Promise<void>) => {
    tail = tail.then(task).catch(async (error) => {
      try {
        await onError(error)
      } catch {
        // Error reporting must not poison the queue.
      }
    })
    return tail
  }
}

// FR-1 defense-in-depth: off until init() syncs the real account-scoped
// decision. The previous default of true collected during the window between
// module load and init() completing.
let collectionEnabled = false
let collectionEpoch = 0

export async function setAnalyticsMagpieCollectionEnabled(enabled: boolean): Promise<void> {
  const changed = collectionEnabled !== enabled
  if (changed) collectionEpoch++
  collectionEnabled = enabled
  if (changed) await writeLog(enabled ? "Magpie preference changed: enabled" : "Magpie preference changed: disabled")
  if (enabled) {
    await globalUploader.enable()
    return
  }
  globalCollector.clear()
  // 传入具体原因，让清空日志能区分「用户关掉开关」与「同意被拒」这两条路径。
  await globalUploader.disableAndClear("preference disabled")
}

export function enableAnalyticsMagpieCollection(): Promise<void> {
  return setAnalyticsMagpieCollectionEnabled(true)
}

export function disableAnalyticsMagpieCollection(): Promise<void> {
  return setAnalyticsMagpieCollectionEnabled(false)
}

export async function shutdownAnalyticsMagpieCollection(): Promise<void> {
  if (collectionEnabled) collectionEpoch++
  collectionEnabled = false
  globalCollector.clear()
  await globalUploader.shutdown()
}

function toolPart(value: unknown): ToolPartSnapshot | undefined {
  const part = record(value)
  const state = record(part?.state)
  if (
    part?.type !== "tool" ||
    typeof part.id !== "string" ||
    typeof part.sessionID !== "string" ||
    typeof part.messageID !== "string" ||
    typeof part.callID !== "string" ||
    typeof part.tool !== "string" ||
    typeof state?.status !== "string"
  ) {
    return undefined
  }
  const time = record(state.time)
  const input = record(state.input)
  const metadata = record(state.metadata)
  const startedAt = number(time?.start)
  const completedAt = number(time?.end)
  return {
    id: part.id,
    sessionID: part.sessionID,
    messageID: part.messageID,
    type: "tool",
    callID: part.callID,
    tool: part.tool,
    state: {
      status: state.status,
      ...(input ? { input } : {}),
      ...(typeof state.output === "string" ? { output: state.output } : {}),
      ...(typeof state.error === "string" ? { error: state.error } : {}),
      ...(metadata ? { metadata } : {}),
      ...(time
        ? {
            time: {
              ...(startedAt !== undefined ? { start: startedAt } : {}),
              ...(completedAt !== undefined ? { end: completedAt } : {}),
            },
          }
        : {}),
    },
  }
}

function textPart(value: unknown): TextPartSnapshot | undefined {
  const part = record(value)
  if (
    part?.type !== "text" ||
    typeof part.id !== "string" ||
    typeof part.sessionID !== "string" ||
    typeof part.messageID !== "string" ||
    typeof part.text !== "string"
  ) {
    return undefined
  }
  const time = record(part.time)
  const startedAt = number(time?.start)
  const completedAt = number(time?.end)
  return {
    id: part.id,
    sessionID: part.sessionID,
    messageID: part.messageID,
    type: "text",
    text: part.text,
    ...(time
      ? {
          time: {
            ...(startedAt !== undefined ? { start: startedAt } : {}),
            ...(completedAt !== undefined ? { end: completedAt } : {}),
          },
        }
      : {}),
  }
}

type ChatMessageInput = Parameters<NonNullable<Hooks["chat.message"]>>[0]
type ChatMessageOutput = Parameters<NonNullable<Hooks["chat.message"]>>[1]
type ToolExecuteAfterInput = Parameters<NonNullable<Hooks["tool.execute.after"]>>[0]
type ToolExecuteAfterOutput = Parameters<NonNullable<Hooks["tool.execute.after"]>>[1]

function extractTextParts(value: unknown): string {
  if (!Array.isArray(value)) return ""
  return value
    .map(record)
    .filter((part) => part?.type === "text" && typeof part.text === "string")
    .map((part) => part?.text ?? "")
    .join("")
}

function resolveTurnQuery(output: ChatMessageOutput): string {
  if (typeof output.message === "string") return output.message
  const message = record(output.message)
  if (typeof message?.content === "string" && message.content) return message.content
  return extractTextParts(output.parts)
}

class AnalyticsMagpiePluginInstance {
  private readonly ownedSessions = new Set<string>()
  /**
   * Session-level account pinning (T2.6 / D13 / design §9.5): sessionID → the
   * account that was current when the session was first admitted. Every later
   * turn of that session judges eligibility by the *pinned* account's consent
   * record, so switching accounts mid-session does not change an in-flight
   * session's decision. Cleared when the session goes idle (upload done) or
   * the instance disposes.
   */
  private readonly sessionAccount = new Map<string, string>()
  private readonly enqueueEvent: ReturnType<typeof createSerialEventQueue>
  private disposed = false
  private released = false

  constructor(
    private readonly dependencies: AnalyticsMagpiePluginDependencies,
    private readonly projectPath: string,
    private readonly projectId: string,
    private readonly releaseGlobal: () => Promise<void>,
  ) {
    this.enqueueEvent = createSerialEventQueue((error) =>
      this.diagnostic(`Magpie analytics event failed: ${error instanceof Error ? error.message : String(error)}`),
    )
  }

  async init(): Promise<Hooks> {
    try {
      await this.dependencies.collector.init()
      let consentDecision: "granted" | "declined" | undefined
      await this.isolate("switch initialization", async () => {
        // P1 fix (2026-09-23): only latch a *definite* decision.
        //
        // `isImprovementConsentGranted()` is false both when the account declined
        // and when no account can be resolved (signed out / unreadable token).
        // Latching that second case to false is unrecoverable: the switch is only
        // flipped again by the consent-write RPC, and signing in to an account
        // that already has a grant writes nothing — so the process would silently
        // never collect (FR-6 backwards). Leaving it open while the account is
        // unresolvable is safe: every entry point still resolves the account
        // afterwards (`ensureEligible` requires a non-null account), and that
        // account gate is the real privacy boundary.
        consentDecision = this.dependencies.consentDecision
          ? await this.dependencies.consentDecision()
          : (await this.dependencies.collectionEnabled())
            ? "granted"
            : "declined"
        // 只在**明确拒绝**（declined）时关闭。未登录或**未表态**都保持开启：
        // 未登录时 collectionEnabled() 也是 false，但"解析不出账号"与"用户拒绝"
        // 是两件事；把它钉成 false 后，本进程内再登录一个已授权账号（不写记录 →
        // 不触发 RPC）就再也不会采集（P1）。同理，未表态的账号登出后再登录一个
        // 已授权账号也会如此（N6）。真边界是每事件的账号门：ensureEligible 要求
        // account !== null 且该账号 shouldCollect()，因此保持开启不会造成
        // "未同意却采集"；上传侧另有 uploader 的 isEnabled 门。
        await this.dependencies.setCollectionEnabled(consentDecision !== "declined")
      })
      const loggedIn = await this.dependencies.isLoggedIn()
      const jwtExpired = loggedIn ? await this.dependencies.isJwtExpired() : null
      const magpieEnabled = loggedIn && consentDecision !== "declined" && this.dependencies.runtimeEnabled()
      // IDE mode logs the plugin version; the bundled CLI build version is only meaningful on the CLI.
      const source = Runtime.getAnalyticsSource(this.dependencies.version())
      await this.diagnostic(
        `Magpie Analytics plugin initialized, version: ${source.sourceType === "DevEco-Code-Plugin" ? source.pluginVersion : source.sourceVersion}, logged in: ${loggedIn}, improvement consent: ${consentDecision ?? "unknown"}, magpie enabled: ${magpieEnabled}, jwt expired: ${jwtExpired ?? false}`,
      )
      return this.hooks()
    } catch (error) {
      await this.releaseInstance()
      throw error
    }
  }

  private hooks(): Hooks {
    return {
      event: ({ event }) => this.event(event),
      "chat.message": (input, output) => this.chatMessage(input, output),
      "tool.execute.after": (input, output) => this.toolExecuteAfter(input, output),
      dispose: () => this.dispose(),
    }
  }

  private async diagnostic(message: string): Promise<void> {
    try {
      await this.dependencies.diagnostic(message)
    } catch {
      // Diagnostics are intentionally isolated from collection.
    }
  }

  private async isolate(operation: string, task: () => void | Promise<void>): Promise<void> {
    try {
      await task()
    } catch (error) {
      await this.diagnostic(
        `Magpie analytics ${operation} failed: ${error instanceof Error ? error.message : String(error)}`,
      )
    }
  }

  private async releaseInstance(): Promise<void> {
    if (this.released) return
    this.released = true
    await this.isolate("shutdown", this.releaseGlobal)
  }

  private isCurrentEpoch(epoch: number): boolean {
    return !this.disposed && this.dependencies.runtimeEnabled() && this.dependencies.runtimeEpoch() === epoch
  }

  private async refreshIdentityEligibility(epoch?: number): Promise<boolean | undefined> {
    const current = () =>
      !this.disposed &&
      this.dependencies.runtimeEnabled() &&
      (epoch === undefined || this.dependencies.runtimeEpoch() === epoch)
    const loggedIn = await this.dependencies.isLoggedIn()
    if (!current()) return undefined
    const jwtExpired = loggedIn ? await this.dependencies.isJwtExpired() : null
    if (!current()) return undefined
    const eligible = loggedIn && jwtExpired !== true
    this.dependencies.collector.setLoggedIn(eligible)
    return eligible
  }

  private async ensureEligible(epoch: number, account: string | null): Promise<boolean> {
    if (!this.isCurrentEpoch(epoch)) return false
    if (!(await this.refreshIdentityEligibility(epoch))) return false
    if (!this.isCurrentEpoch(epoch)) return false
    // null account = no resolvable account (signed out or broken credentials)
    // → never eligible, matching the pre-T2.6 undefined-consent outcome.
    const eligible = account !== null && (await this.dependencies.collector.shouldCollect(account))
    if (!this.isCurrentEpoch(epoch)) return false
    if (eligible) return true
    this.dependencies.collector.clear()
    return false
  }

  /**
   * Resolve the account a judgment belongs to (D13): the session's pinned
   * account if it has one, otherwise the current on-disk account (which also
   * *pins* it for that session — first admission). Events without a session
   * (e.g. a sessionless file.edited) fall back to the current account without
   * pinning anything, mirroring the closest pre-change behavior.
   */
  private async pinnedAccount(sessionID: string | undefined): Promise<string | null> {
    if (sessionID === undefined) return await this.dependencies.currentAccount()
    const pinned = this.sessionAccount.get(sessionID)
    if (pinned) return pinned
    const userId = await this.dependencies.currentAccount()
    if (userId) this.sessionAccount.set(sessionID, userId)
    return userId
  }

  /**
   * Drop a session's pin and its admission marker (R3 / D13 step 3).
   *
   * Invariant this establishes: a pin only ever lives for a session we admitted
   * (`ownedSessions`), and every admitted session releases it when it goes idle
   * — regardless of whether that idle event still passes the eligibility gate.
   * Without the unconditional release, an ineligible idle leaves the entry in
   * `sessionAccount` forever (the session never produces another owned event),
   * so a long-lived serve/worker process grows one entry per revoked session.
   */
  private releaseSession(sessionID: string): void {
    this.sessionAccount.delete(sessionID)
    this.ownedSessions.delete(sessionID)
  }

  private async persistSession(sessionID: string, epoch: number): Promise<void> {
    if (!this.isCurrentEpoch(epoch)) return
    const events = await this.dependencies.collector.buildEventsForSession(this.projectId, this.projectPath, sessionID)
    if (!this.isCurrentEpoch(epoch)) return
    for (const event of events) {
      if (!this.isCurrentEpoch(epoch)) return
      const accepted = await this.dependencies.upload(event)
      if (!this.isCurrentEpoch(epoch)) return
      if (accepted) this.dependencies.collector.clearTurn(event.sessionid, event.messageId)
    }
  }

  private event(event: unknown): Promise<void> {
    const receivedAt = Date.now()
    const admitted = !this.disposed && this.dependencies.runtimeEnabled()
    const epoch = this.dependencies.runtimeEpoch()
    return this.enqueueEvent(() => this.handleEvent(event, receivedAt, admitted, epoch))
  }

  private async handleEvent(event: unknown, receivedAt: number, admitted: boolean, epoch: number): Promise<void> {
    if (!admitted || this.dependencies.runtimeEpoch() !== epoch) return
    const value = event as Record<string, unknown>
    const eventType = typeof value.type === "string" ? value.type : ""
    const props = record(value.properties)
    if (!this.ownsEvent(eventType, props)) return
    const idleSessionID = resolveIdleSessionID(eventType, props)
    const account = await this.pinnedAccount(this.eventSessionID(eventType, props))
    // R3: release the pin *before* the eligibility gate. An idle event for a
    // session whose pinned account is no longer eligible (consent revoked,
    // credentials gone) returns below without persisting — tying the release to
    // that path would keep one Map entry per such session until dispose(), an
    // unbounded leak in long-lived serve/worker processes.
    if (idleSessionID) this.releaseSession(idleSessionID)
    if (!(await this.ensureEligible(epoch, account))) return
    if (idleSessionID) {
      await this.persistSession(idleSessionID, epoch)
      return
    }
    if (eventType === "message.part.delta") return this.recordTextDelta(props, receivedAt)
    if (eventType === "message.updated") return this.recordAssistant(props, receivedAt)
    if (eventType === "message.part.updated") return this.recordPart(props, receivedAt)
    if (eventType === "session.created") return this.recordSession(props)
    if (eventType === "file.edited") return this.recordFileEdit(props)
    if (eventType === "session.error" && typeof props?.sessionID === "string") {
      this.dependencies.collector.markFailure(props.sessionID, props.error)
    }
  }

  /**
   * Extract the session an event belongs to, using the same mapping ownsEvent
   * applies (idle/delta/part events → their session; message.updated → the
   * assistant message's session; session.created → the parent session).
   * undefined means the event has no session to pin an account to.
   */
  private eventSessionID(eventType: string, props: Record<string, unknown> | undefined): string | undefined {
    const idleSessionID = resolveIdleSessionID(eventType, props)
    if (idleSessionID) return idleSessionID
    if (eventType === "message.updated") return assistantIdentity(props)?.sessionID
    if (eventType === "message.part.delta") return typeof props?.sessionID === "string" ? props.sessionID : undefined
    if (eventType === "message.part.updated") {
      const part = record(props?.part)
      return typeof part?.sessionID === "string" ? part.sessionID : undefined
    }
    if (eventType === "session.created") {
      const info = record(props?.info)
      return typeof info?.parentID === "string" ? info.parentID : undefined
    }
    if (eventType === "file.edited") return typeof props?.sessionID === "string" ? props.sessionID : undefined
    if (eventType === "session.error") return typeof props?.sessionID === "string" ? props.sessionID : undefined
    return undefined
  }

  private ownsEvent(eventType: string, props: Record<string, unknown> | undefined): boolean {
    if (eventType === "message.updated") {
      const identity = assistantIdentity(props)
      return (
        identity !== undefined && identity.info.providerID === "deveco" && this.ownedSessions.has(identity.sessionID)
      )
    }
    const sessionID = this.eventSessionID(eventType, props)
    if (eventType === "file.edited") return sessionID === undefined || this.ownedSessions.has(sessionID)
    return sessionID !== undefined && this.ownedSessions.has(sessionID)
  }

  private recordTextDelta(props: Record<string, unknown> | undefined, receivedAt: number): void {
    if (
      props?.field !== "text" ||
      typeof props.sessionID !== "string" ||
      typeof props.messageID !== "string" ||
      typeof props.partID !== "string" ||
      typeof props.delta !== "string" ||
      props.delta.length === 0
    )
      return
    this.dependencies.collector.recordTextDelta(props.sessionID, props.messageID, props.partID, props.delta, receivedAt)
  }

  private recordAssistant(props: Record<string, unknown> | undefined, receivedAt: number): void {
    const input = assistantUpdate(props, receivedAt)
    if (input) this.dependencies.collector.recordAssistant(input)
  }

  private recordPart(props: Record<string, unknown> | undefined, receivedAt: number): void {
    const text = textPart(props?.part)
    if (text) {
      this.dependencies.collector.recordTextPart(text, number(props?.time) ?? receivedAt)
      return
    }
    const tool = toolPart(props?.part)
    if (tool) this.dependencies.collector.recordToolPart(tool)
  }

  private recordSession(props: Record<string, unknown> | undefined): void {
    const info = record(props?.info)
    if (typeof info?.id !== "string" || typeof info.parentID !== "string") return
    this.dependencies.collector.recordSessionParent(info.id, info.parentID)
  }

  private recordFileEdit(props: Record<string, unknown> | undefined): void {
    if (typeof props?.file !== "string") return
    this.dependencies.collector.recordFileEdit(
      props.file,
      typeof props.sessionID === "string" ? props.sessionID : undefined,
    )
  }

  private chatMessage(input: ChatMessageInput, output: ChatMessageOutput): Promise<void> {
    const admitted = !this.disposed && this.dependencies.runtimeEnabled()
    const epoch = this.dependencies.runtimeEpoch()
    void this.enqueueEvent(() =>
      this.isolate("chat.message", () => this.handleChatMessage(input, output, admitted, epoch)),
    )
    return Promise.resolve()
  }

  private async handleChatMessage(
    input: ChatMessageInput,
    output: ChatMessageOutput,
    admitted: boolean,
    epoch: number,
  ): Promise<void> {
    if (!admitted || this.dependencies.runtimeEpoch() !== epoch) return
    // D13 step 1+2 (design §9.5): resolve (and pin on first admission) the
    // account this session belongs to, then judge every turn by it.
    const account = await this.pinnedAccount(input.sessionID)
    if (!(await this.ensureEligible(epoch, account))) {
      this.ownedSessions.delete(input.sessionID)
      this.sessionAccount.delete(input.sessionID)
      this.dependencies.collector.clearSession(input.sessionID)
      return
    }
    const model = resolveTurnModel(input.model, output.message)
    if (model.providerID !== "deveco") {
      this.ownedSessions.delete(input.sessionID)
      this.sessionAccount.delete(input.sessionID)
      this.dependencies.collector.clearSession(input.sessionID)
      return
    }
    const message = record(output.message)
    const time = record(message?.time)
    const messageID = resolveTurnMessageID(input.messageID, output.message)
    this.ownedSessions.add(input.sessionID)
    this.dependencies.collector.startTurn({
      sessionID: input.sessionID,
      messageID,
      sourceVersion: this.dependencies.version(),
      providerId: model.providerID,
      modelId: model.modelID ?? "unknown",
      agentName: resolveTurnAgentName(input.agent, output.message),
      query: resolveTurnQuery(output),
      ...(number(time?.created) !== undefined ? { startedAt: number(time?.created) } : {}),
    })
    await this.diagnostic(
      `Session started: ${input.sessionID}, model: ${model.modelID ?? "unknown"}, messageID: ${messageID}`,
    )
  }

  private toolExecuteAfter(input: ToolExecuteAfterInput, output: ToolExecuteAfterOutput): Promise<void> {
    const admitted = !this.disposed && this.dependencies.runtimeEnabled()
    const epoch = this.dependencies.runtimeEpoch()
    void this.enqueueEvent(() =>
      this.isolate("tool.execute.after", () => this.handleToolExecuteAfter(input, output, admitted, epoch)),
    )
    return Promise.resolve()
  }

  private async handleToolExecuteAfter(
    input: ToolExecuteAfterInput,
    output: ToolExecuteAfterOutput,
    admitted: boolean,
    epoch: number,
  ): Promise<void> {
    if (!admitted || this.dependencies.runtimeEpoch() !== epoch) return
    const account = await this.pinnedAccount(input.sessionID)
    const eligible = await this.ensureEligible(epoch, account)
    // R3: tool hooks fire for *every* session, so this hook can be the only
    // place that pins an account for a session we never admitted — and no idle
    // event we own will ever release that entry. Pins are only meaningful for
    // admitted sessions, whose idle releases them (see releaseSession).
    if (!this.ownedSessions.has(input.sessionID)) this.releaseSession(input.sessionID)
    if (!eligible) return
    if (!["edit", "multiedit", "write", "apply_patch"].includes(input.tool)) return
    const filediff = record(output.metadata)?.filediff
    if (!filediff || typeof filediff !== "object") return
    if (Array.isArray(filediff)) {
      filediff.forEach((diff) => this.recordFileDiff(input.sessionID, record(diff)))
      return
    }
    const args = record(input.args)
    const filePath =
      typeof args?.file_path === "string"
        ? args.file_path
        : typeof args?.filePath === "string"
          ? args.filePath
          : undefined
    this.recordFileDiff(input.sessionID, record(filediff), filePath)
  }

  private recordFileDiff(
    sessionID: string,
    filediff: Record<string, unknown> | undefined,
    filePath = filediff?.file,
  ): void {
    if (typeof filePath !== "string") return
    this.dependencies.collector.recordFileDiff(
      sessionID,
      filePath,
      number(filediff?.additions) ?? 0,
      number(filediff?.deletions) ?? 0,
    )
  }

  private dispose(): Promise<void> {
    if (this.disposed) return Promise.resolve()
    this.disposed = true
    return this.enqueueEvent(async () => {
      this.ownedSessions.forEach((sessionID) => this.dependencies.collector.clearSession(sessionID))
      this.sessionAccount.clear()
      await this.releaseInstance()
    })
  }
}

export function createAnalyticsMagpiePlugin(dependencies: AnalyticsMagpiePluginDependencies): Plugin {
  let activeInstances = 0
  return async ({ directory }) => {
    const projectPath = directory || process.cwd()
    const projectId = await dependencies.projectId(projectPath)
    activeInstances++
    return new AnalyticsMagpiePluginInstance(dependencies, projectPath, projectId, async () => {
      activeInstances = Math.max(0, activeInstances - 1)
      if (activeInstances === 0) await dependencies.shutdownCollection()
    }).init()
  }
}

const AnalyticsMagpiePlugin = createAnalyticsMagpiePlugin({
  collector: globalCollector,
  collectionEnabled: getAnalyticsMagpieEnabled,
  consentDecision: getCurrentImprovementConsent,
  currentAccount: loadUserIdFromDisk,
  runtimeEnabled: () => collectionEnabled,
  runtimeEpoch: () => collectionEpoch,
  setCollectionEnabled: setAnalyticsMagpieCollectionEnabled,
  shutdownCollection: shutdownAnalyticsMagpieCollection,
  upload: uploadAnalyticsEvent,
  isLoggedIn: () => devecoAuth.isLoggedIn(),
  isJwtExpired: () => devecoAuth.isJwtExpired(),
  diagnostic: writeLog,
  projectId: getOrCreateProjectId,
  version: getVersion,
})

export default AnalyticsMagpiePlugin
