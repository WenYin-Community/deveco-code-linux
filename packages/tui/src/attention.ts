/// <reference path="./audio.d.ts" />
import type {
  TuiAttention,
  TuiAttentionChoice,
  TuiAttentionNotifyInput,
  TuiAttentionNotifyResult,
  TuiAttentionNotifySkipReason,
  TuiAttentionWhen,
  TuiKV,
  TuiAttentionSoundName,
} from "@opencode-ai/plugin/tui"
import { AttentionSoundName, type TuiConfig } from "./config"
import { Schema } from "effect"
import stripAnsi from "strip-ansi"
import * as TuiAudio from "./audio"
import { SOUND_CATALOG, DEFAULT_SOUND_IDS, findCatalogEntry } from "./sound-registry"
import { createWindowsFocusProbe } from "./focus"
import { createDarwinFocusProbe } from "./focus-darwin"
import type { FocusLog, FocusState } from "./focus-log"
import { createTuiNotifier, type DeliveryFailure, type Notifier } from "./notify"
import type { ToastActivation } from "./notify-shim"

type FocusProbe = { probe(): Promise<{ focused: boolean | undefined; reason: string }> }

type AttentionRenderer = {
  readonly isDestroyed: boolean
  on(event: "focus" | "blur", listener: () => void): unknown
  off(event: "focus" | "blur", listener: () => void): unknown
}

type TuiAttentionHost = TuiAttention & {
  dispose(): void
}

const KV_SOUND_CUSTOM_PREFIX = "attention_sound_custom_"
const TITLE_LIMIT = 80
const MESSAGE_LIMIT = 240

export function attentionNotificationsEnabled(
  kv: TuiKV | undefined,
  config: Pick<TuiConfig.Resolved, "attention">,
): boolean {
  const attention = config.attention
  const enabled = kv?.get<boolean>("attention_enabled", attention.enabled) ?? attention.enabled
  const notifications =
    kv?.get<boolean>("attention_notifications_enabled", attention.notifications) ?? attention.notifications
  return enabled && notifications
}

export function createFailureHintGate() {
  const seen = new Set<DeliveryFailure>()
  return (failure: DeliveryFailure) => {
    if (seen.has(failure)) return false
    seen.add(failure)
    return true
  }
}
// Debounce notifications per key and sounds across the entire TUI.
const DEBOUNCE_MS = 1000
const NOTIFICATION_DEBOUNCE_LIMIT = 64

function defaultSoundPath(name: TuiAttentionSoundName) {
  const id = DEFAULT_SOUND_IDS[name]
  return id ? findCatalogEntry(id)?.path : undefined
}

function skipped(reason: TuiAttentionNotifySkipReason): TuiAttentionNotifyResult {
  return {
    ok: false,
    notification: false,
    sound: false,
    skipped: reason,
  }
}

function normalizeText(input: string | undefined, fallback: string, limit: number, separator = " ") {
  const text = stripAnsi(input ?? "")
    .replace(/[ \t]*[\r\n]+[ \t]*/g, separator)
    .replace(/[\u0000-\u0009\u000B\u000C\u000E-\u001F\u007F-\u009F]/g, "")
    .trim()
  const normalized = text.length ? text : fallback
  return Array.from(normalized).slice(0, limit).join("")
}

// Leave missing titles to the backend so Windows can use its AUMID header.
function normalizeTitle(title: string | undefined) {
  const normalized = normalizeText(title, "", TITLE_LIMIT)
  return normalized.length ? normalized : undefined
}

function clampVolume(volume: number) {
  if (!Number.isFinite(volume)) return 0
  return Math.min(1, Math.max(0, volume))
}

function soundVolume(
  input: TuiAttentionNotifyInput,
  config: Pick<TuiConfig.Resolved, "attention">,
  kv?: TuiKV,
) {
  const soundEnabled = kv?.get<boolean>("attention_sound_enabled", config.attention.sound) ?? config.attention.sound
  if (!soundEnabled) return
  if (input.sound === false) return
  const volume = kv?.get<number>("attention_volume", config.attention.volume) ?? config.attention.volume
  if (input.sound === undefined) return clampVolume(volume)
  if (input.sound === true) return clampVolume(volume)
  return clampVolume(input.sound.volume ?? volume)
}

function focusSkip(when: TuiAttentionWhen, focus: FocusState) {
  if (when === "always") return
  if (focus === "unknown") return "focus_unknown"
  if (when === "blurred" && focus === "focused") return "focused"
  if (when === "focused" && focus === "blurred") return "blurred"
}

type FocusSkipReason = NonNullable<ReturnType<typeof focusSkip>>

export interface AttentionInput {
  renderer: AttentionRenderer
  config: Pick<TuiConfig.Resolved, "attention">
  kv?: TuiKV
  audio?: Pick<typeof TuiAudio, "loadSoundFile" | "play">
  notifier?: Notifier
  platform?: string
  focusProbe?: FocusProbe
  /** The session currently on screen, used to scope focused-session suppression. */
  watchingSession?: () => string | undefined
  focusLog?: FocusLog
  onNotificationFailure?: (failure: DeliveryFailure) => void
  /** Session clicks and permission buttons from the Windows toast shim. */
  onToastActivated?: (activation: ToastActivation) => void
  now?: () => number
}

interface DeliveryPlan {
  message: string
  title: string | undefined
  at: number
  notificationRequested: boolean
  notificationWhen: TuiAttentionWhen | undefined
  soundWhen: TuiAttentionWhen | undefined
  volume: number | undefined
  soundName: TuiAttentionSoundName
  sessionId: string | undefined
  requestId: string | undefined
  choices: TuiAttentionChoice[] | undefined
}

type PendingRequest = { id: string; closed: boolean }

interface DeliverySkips {
  notification: FocusSkipReason | undefined
  sound: FocusSkipReason | undefined
}

interface FocusDecision {
  focus: FocusState
  source: string
  reason: string | undefined
}

interface AttentionContext {
  input: AttentionInput
  audio: Pick<typeof TuiAudio, "loadSoundFile" | "play">
  notifier: Notifier
  now: () => number
  focusProbe: FocusProbe | undefined
  focus: FocusState
  lastSoundAt: number
  recentNotifications: Map<string, number>
  pending: Set<PendingRequest>
  disposed: boolean
}

export function createTuiAttention(input: AttentionInput): TuiAttentionHost {
  const ctx = createAttentionContext(input)
  const onFocus = () => setFocus(ctx, "focused", "source=renderer")
  const onBlur = () => setFocus(ctx, "blurred", "source=renderer")
  input.renderer.on("focus", onFocus)
  input.renderer.on("blur", onBlur)
  return {
    notify: (request) => deliver(ctx, request),
    closeNotification: (requestId) => closeNotification(ctx, requestId),
    soundboard: createSoundboard(ctx),
    dispose: () => disposeAttention(ctx, onFocus, onBlur),
  }
}

function closeNotification(ctx: AttentionContext, requestId: string) {
  // A request can settle before the toast exists or its sound has loaded.
  for (const request of ctx.pending) {
    if (request.id === requestId) request.closed = true
  }
  ctx.notifier.close?.(requestId)
}

function createAttentionContext(input: AttentionInput): AttentionContext {
  const platform = input.platform ?? process.platform
  // Create the probe before the user can toggle focus suppression at runtime.
  const focusProbe = input.focusProbe ?? createFocusProbeForPlatform(platform)
  return {
    input,
    audio: input.audio ?? TuiAudio,
    notifier:
      input.notifier ??
      createTuiNotifier(input.config, {
        log: diagnosticSink(input.focusLog),
        onFailure: input.onNotificationFailure,
        onToastActivated: input.onToastActivated,
      }),
    now: input.now ?? Date.now,
    focusProbe,
    focus: "unknown",
    lastSoundAt: Number.NEGATIVE_INFINITY,
    recentNotifications: new Map(),
    pending: new Set(),
    disposed: false,
  }
}

function suppressWhenFocused(ctx: AttentionContext): boolean {
  const attention = ctx.input.config.attention
  return (
    ctx.input.kv?.get<boolean>("attention_suppress_when_focused", attention.suppress_when_focused) ??
    attention.suppress_when_focused
  )
}

function createFocusProbeForPlatform(platform: string): FocusProbe | undefined {
  if (platform === "win32") return createWindowsFocusProbe()
  if (platform === "darwin") return createDarwinFocusProbe()
  return undefined
}

// Route notifier diagnostics to deveco.log because the TUI has no console bridge.
function diagnosticSink(log: FocusLog | undefined) {
  if (!log?.diagnostic) return undefined
  return (detail: string) => log.diagnostic?.(detail)
}

function setFocus(ctx: AttentionContext, focus: FocusState, source: string) {
  const previous = ctx.focus
  ctx.focus = focus
  // The first renderer event disables the OS fallback, even if it was a stray blur.
  ctx.input.focusLog?.diagnostic?.(`setFocus ${previous}->${focus} source=${source}`)
  ctx.input.focusLog?.record(focus, source)
}

function disposeAttention(ctx: AttentionContext, onFocus: () => void, onBlur: () => void) {
  if (ctx.disposed) return
  ctx.disposed = true
  ctx.input.renderer.off("focus", onFocus)
  ctx.input.renderer.off("blur", onBlur)
  ctx.notifier.dispose?.()
}

async function deliver(ctx: AttentionContext, request: TuiAttentionNotifyInput): Promise<TuiAttentionNotifyResult> {
  const pending = request.requestId ? { id: request.requestId, closed: false } : undefined
  try {
    const plan = planDelivery(ctx, request)
    if (!isDeliveryPlan(plan)) return plan
    if (pending) ctx.pending.add(pending)
    const decision = await resolveFocus(ctx, plan)
    if (pending?.closed) return { ok: false, notification: false, sound: false }
    const viewing = isViewing(ctx, plan, decision.focus)
    const skips = resolveSkips(ctx, plan, decision.focus, viewing)
    ctx.input.focusLog?.record(decision.focus, describeDecision(ctx, plan, skips, decision, viewing))
    // Start both channels together so a slow OS backend cannot delay the sound.
    const [notification, sound] = await Promise.all([
      plan.notificationRequested && !skips.notification && claimNotification(ctx, notificationKey(plan), plan.at)
        ? sendNotification(ctx, plan)
        : false,
      plan.volume === undefined || skips.sound ? false : playSound(ctx, plan.soundName, plan.volume, plan.at, pending),
    ])
    return summarize(plan, skips, notification, sound)
  } catch (error) {
    console.debug("failed to handle attention notification", { error })
    return { ok: false, notification: false, sound: false }
  } finally {
    if (pending) ctx.pending.delete(pending)
  }
}

function planDelivery(
  ctx: AttentionContext,
  request: TuiAttentionNotifyInput,
): DeliveryPlan | TuiAttentionNotifyResult {
  const attention = ctx.input.config.attention
  const attentionEnabled = ctx.input.kv?.get<boolean>("attention_enabled", attention.enabled) ?? attention.enabled
  if (!attentionEnabled) return skipped("attention_disabled")
  if (ctx.disposed || ctx.input.renderer.isDestroyed) return skipped("renderer_destroyed")
  // Keep the permission scope on its own line. OSC 9 only supports a single line.
  const hasScope = request.hostControlled && request.choices?.some((choice) => choice.id === "always")
  const separator = attention.notification_system === "ghostty" ? " · " : "\n"
  const message = normalizeText(request.message, "", MESSAGE_LIMIT, hasScope ? separator : " ")
  if (!message) return skipped("empty_message")
  const notificationsEnabled =
    ctx.input.kv?.get<boolean>("attention_notifications_enabled", attention.notifications) ?? attention.notifications
  const requestedNotification = typeof request.notification === "object" ? request.notification : undefined
  const requestedSound = typeof request.sound === "object" ? request.sound : undefined
  const hostControlled = request.hostControlled === true
  return {
    message,
    title: normalizeTitle(request.title),
    at: ctx.now(),
    notificationRequested: notificationsEnabled && request.notification !== false,
    // Built-ins follow the host setting. Plugins keep their own focus conditions.
    notificationWhen: hostControlled ? undefined : (requestedNotification?.when ?? "blurred"),
    soundWhen: hostControlled ? undefined : (requestedSound?.when ?? "always"),
    volume: soundVolume(request, ctx.input.config, ctx.input.kv),
    soundName: resolveSoundName(requestedSound),
    sessionId: request.sessionId,
    requestId: request.requestId,
    choices: request.choices,
  }
}

function isDeliveryPlan(value: DeliveryPlan | TuiAttentionNotifyResult): value is DeliveryPlan {
  return !("ok" in value)
}

function resolveSoundName(requested: { name?: string } | undefined): TuiAttentionSoundName {
  return requested?.name && Schema.is(AttentionSoundName)(requested.name) ? requested.name : "default"
}

// Prefer per-tab renderer events over OS-level detection.
// Treat an inconclusive OS probe as blurred to avoid missing alerts.
async function resolveFocus(ctx: AttentionContext, plan: DeliveryPlan): Promise<FocusDecision> {
  const needsFocus = suppressWhenFocused(ctx) || plan.notificationWhen !== undefined || plan.soundWhen !== undefined
  if (!needsFocus || !ctx.focusProbe || ctx.focus !== "unknown") {
    return { focus: ctx.focus, source: "renderer", reason: undefined }
  }
  const probed = await ctx.focusProbe.probe()
  return { focus: probed.focused ? "focused" : "blurred", source: "probe", reason: probed.reason }
}

// Only the session on screen qualifies for host suppression.
function isViewing(ctx: AttentionContext, plan: DeliveryPlan, focus: FocusState): boolean {
  return focus === "focused" && plan.sessionId !== undefined && ctx.input.watchingSession?.() === plan.sessionId
}

function resolveSkips(
  ctx: AttentionContext,
  plan: DeliveryPlan,
  focus: FocusState,
  viewing: boolean,
): DeliverySkips {
  const suppress = suppressWhenFocused(ctx)
  const host: FocusSkipReason | undefined = suppress && viewing ? "focused" : undefined
  return {
    notification: plan.notificationWhen ? focusSkip(plan.notificationWhen, focus) : host,
    sound: plan.volume === undefined ? undefined : plan.soundWhen ? focusSkip(plan.soundWhen, focus) : host,
  }
}

function describeDecision(
  ctx: AttentionContext,
  plan: DeliveryPlan,
  skips: DeliverySkips,
  decision: FocusDecision,
  viewing: boolean,
): string {
  const notify =
    plan.notificationRequested && !skips.notification ? "deliver" : skips.notification ? `skip:${skips.notification}` : "off"
  const sound = plan.volume === undefined ? "off" : skips.sound ? `skip:${skips.sound}` : "play"
  const reason = decision.reason ? ` reason=${decision.reason}` : ""
  return (
    `source=${decision.source}${reason}` +
    ` notify=${notify}` +
    ` sound=${sound}` +
    ` suppress_when_focused=${suppressWhenFocused(ctx)}` +
    ` viewing=${viewing}`
  )
}

function summarize(
  plan: DeliveryPlan,
  skips: DeliverySkips,
  notification: boolean,
  sound: boolean,
): TuiAttentionNotifyResult {
  if (notification || sound) return { ok: true, notification, sound }
  if (plan.notificationRequested && skips.notification) return skipped(skips.notification)
  if (skips.sound) return skipped(skips.sound)
  return { ok: false, notification: false, sound: false }
}

function sendNotification(ctx: AttentionContext, plan: DeliveryPlan): Promise<boolean> {
  const attention = ctx.input.config.attention
  const event = plan.soundName
  return ctx.notifier
    .notify(plan.message, {
      title: plan.title,
      heroPath: attention.hero[event],
      event,
      scenario: attention.scenario[event],
      sessionId: plan.sessionId,
      requestId: plan.requestId,
      choices: plan.choices,
    })
    .catch((error) => {
      console.debug("failed to send attention notification", { error })
      return false
    })
}

// Distinct requests can have identical text, and untitled sessions share a fallback title.
// Use their IDs to avoid suppressing unrelated prompts or completions.
function notificationKey(plan: DeliveryPlan) {
  if (plan.requestId) return `request\u0000${plan.requestId}`
  return `${plan.sessionId ?? plan.title ?? ""}\u0000${plan.message}`
}

function claimNotification(ctx: AttentionContext, key: string, at: number): boolean {
  const last = ctx.recentNotifications.get(key)
  if (last !== undefined && at - last < DEBOUNCE_MS) return false
  ctx.recentNotifications.set(key, at)
  pruneNotifications(ctx.recentNotifications, at)
  return true
}

function pruneNotifications(recent: Map<string, number>, at: number): void {
  if (recent.size <= NOTIFICATION_DEBOUNCE_LIMIT) return
  const expired = Array.from(recent).filter(([, value]) => at - value >= DEBOUNCE_MS)
  for (const [key] of expired) recent.delete(key)
}

function claimSoundSlot(ctx: AttentionContext, at: number): boolean {
  if (at - ctx.lastSoundAt < DEBOUNCE_MS) return false
  ctx.lastSoundAt = at
  return true
}

function customSoundPath(ctx: AttentionContext, name: TuiAttentionSoundName): string | undefined {
  const customId = ctx.input.kv?.get<string | undefined>(`${KV_SOUND_CUSTOM_PREFIX}${name}`, undefined)
  if (!customId) return undefined
  return findCatalogEntry(customId)?.path
}

function soundCandidates(ctx: AttentionContext, name: TuiAttentionSoundName): string[] {
  return [customSoundPath(ctx, name), ctx.input.config.attention.sounds[name], defaultSoundPath(name)].filter(
    (item, index, list): item is string => typeof item === "string" && list.indexOf(item) === index,
  )
}

async function loadSound(ctx: AttentionContext, name: TuiAttentionSoundName) {
  for (const file of soundCandidates(ctx, name)) {
    const current = await ctx.audio.loadSoundFile(file).catch((error) => {
      console.debug("failed to load attention sound", { file, error })
      return null
    })
    if (current != null) return current
  }
  return null
}

// A missing or undecodable sound must leave the debounce slot free for the next alert.
async function playSound(
  ctx: AttentionContext,
  name: TuiAttentionSoundName,
  volume: number,
  at: number,
  pending: PendingRequest | undefined,
): Promise<boolean> {
  try {
    const current = await loadSound(ctx, name)
    if (ctx.disposed || pending?.closed || current == null) return false
    if (!claimSoundSlot(ctx, at)) return false
    return ctx.audio.play(current, { volume }) != null
  } catch (error) {
    console.debug("failed to play attention sound", { error })
    return false
  }
}

function resolvedVolume(ctx: AttentionContext): number {
  const attention = ctx.input.config.attention
  return clampVolume(ctx.input.kv?.get<number>("attention_volume", attention.volume) ?? attention.volume)
}

function createSoundboard(ctx: AttentionContext): TuiAttention["soundboard"] {
  return {
    available: () => SOUND_CATALOG,
    preview: (soundId) => previewSound(ctx, soundId),
    getCustomSound: (event) =>
      ctx.input.kv?.get<string | undefined>(`${KV_SOUND_CUSTOM_PREFIX}${event}`, undefined),
    setCustomSound: (event, soundId) => ctx.input.kv?.set(`${KV_SOUND_CUSTOM_PREFIX}${event}`, soundId ?? ""),
  }
}

async function previewSound(ctx: AttentionContext, soundId: string): Promise<boolean> {
  const entry = findCatalogEntry(soundId)
  if (!entry) return false
  try {
    const loaded = await ctx.audio.loadSoundFile(entry.path).catch(() => null)
    if (loaded == null) return false
    return ctx.audio.play(loaded, { volume: resolvedVolume(ctx) }) != null
  } catch {
    return false
  }
}
