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

// Platform-neutral shape shared by the Windows and macOS focus probes. Both
// resolve to {focused, reason} and fail open when focused is undefined.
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

// Shared with the startup hook that registers the Windows AUMID: registering is
// only worth doing when attention is on and a toast can actually be delivered.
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

// One user-visible hint per failure kind per TUI process. The gate is created
// once by App; a new TUI process (or a remounted App) starts with a fresh set.
export function createFailureHintGate() {
  const seen = new Set<DeliveryFailure>()
  return (failure: DeliveryFailure) => {
    if (seen.has(failure)) return false
    seen.add(failure)
    return true
  }
}
// One notification per message and one sound per host per second. Stacked
// events (permission + done for the same moment) would otherwise produce
// back-to-back popups and overlapping pings for a single thing to notice.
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

// The title is optional all the way to the notifier: an absent title means the
// backend decides. Windows drops the line entirely (the shell's AUMID header
// carries the brand) while every other backend falls back to its own
// default, so no title is injected here.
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
  // Best-effort user-visible hint when the OS notification backend cannot
  // deliver at all. The TUI raises a throttled toast; the log keeps details.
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

// Everything the delivery path needs, in one object, so the helpers below can
// stay at module scope instead of nesting inside the factory.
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
  // The probe is only consulted when suppression is enabled, but it is created
  // unconditionally so toggling the setting at runtime (via KV) works without
  // rebuilding the context. Windows needs it because libuv drops
  // FOCUS_EVENT_RECORD; macOS needs it because Terminal.app never emits DEC
  // 1004. Other platforms rely on the renderer's focus/blur events.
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

// The switch is read per delivery so the settings dialog (KV) takes effect
// immediately, like the notifications/sound toggles.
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

// The TUI has no console bridge, so notifier diagnostics would otherwise never
// reach deveco.log. The focus log is the shared attention channel: same file,
// same line format, same budget. Fakes that only implement `record` keep
// working, so the sink is optional.
function diagnosticSink(log: FocusLog | undefined) {
  if (!log?.diagnostic) return undefined
  return (detail: string) => log.diagnostic?.(detail)
}

function setFocus(ctx: AttentionContext, focus: FocusState, source: string) {
  const previous = ctx.focus
  ctx.focus = focus
  // Non-edge-triggered: every renderer event is logged so a stray blur that
  // flips ctx.focus away from "unknown" (and so permanently bypasses the probe
  // on hosts like Terminal.app that rely on it) is visible in deveco.log.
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
    // Resolve "viewing" once and reuse it for the skip decision and the log.
    const viewing = isViewing(ctx, plan, decision.focus)
    const skips = resolveSkips(ctx, plan, decision.focus, viewing)
    // One line per focus transition, throttled and rotated by createFocusLog.
    ctx.input.focusLog?.record(decision.focus, describeDecision(ctx, plan, skips, decision, viewing))
    // Deliver both channels at once. Awaiting the toast first delays the sound by
    // the backend's enqueue time (the Windows shim runs WinRT off-thread), and the
    // ping is the part the user reacts to.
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
    // Built-in requests leave `when` unset and use the host switch. Explicit
    // plugin values keep their documented defaults and focus semantics.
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

// The probe runs only when the renderer has not reported focus (focus stays
// "unknown"): Windows never reports it (libuv drops FOCUS_EVENT_RECORD), and
// macOS Terminal.app never emits DEC 1004. Hosts that do report focus
// (iTerm2/Ghostty/kitty/VS Code via DEC 1004) keep their per-tab precision and
// skip the probe entirely — on macOS that preserves the renderer's tighter
// signal over the probe's app-level one. A few in-process FFI syscalls, cheap
// enough to run on every request, no caching needed. Probe failure → fail OPEN
// and deliver: a missed permission/question notification blocks the user's
// workflow while a spurious toast is a mild annoyance, and a probe that can
// never succeed would otherwise suppress notifications for the whole session.
async function resolveFocus(ctx: AttentionContext, plan: DeliveryPlan): Promise<FocusDecision> {
  // The probe is only needed when the host rule can suppress (switch on) or a
  // caller passed an explicit focus condition. The default switch-off host path
  // never probes.
  const needsFocus = suppressWhenFocused(ctx) || plan.notificationWhen !== undefined || plan.soundWhen !== undefined
  if (!needsFocus || !ctx.focusProbe || ctx.focus !== "unknown") {
    return { focus: ctx.focus, source: "renderer", reason: undefined }
  }
  const probed = await ctx.focusProbe.probe()
  return { focus: probed.focused ? "focused" : "blurred", source: "probe", reason: probed.reason }
}

// Suppression is scoped to the session on screen: a focused terminal showing a
// different session still alerts. Explicit plugin `when` values keep their
// original focus-wide semantics; requests without `when` (the built-ins) use
// this host rule, and only while suppress_when_focused is on.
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

// The dedupe key prefers requestId: two different blocking prompts in one
// session can share the same title and message (the same command retried), and
// both must reach the user. Without a request id fall back to the session (or
// the title when a third-party caller passes no session), not the message
// alone: two untitled sessions both fall back to the product name, so a
// title+message key would collapse their completions. Duplicate deliveries of
// one event still collapse. The NUL separator cannot occur in either field
// because normalizeText strips control characters.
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

// Bounded memory for the debounce map: the key is the message text, so an
// unbounded map would grow with every distinct notification text in a session.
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

// Resolve a playable handle before claiming the debounce slot. A request whose
// candidates are all missing or undecodable must not consume the shared
// one-per-second slot, or it would swallow the next real alert.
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
