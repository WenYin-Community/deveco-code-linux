import { describe, expect, test } from "bun:test"
import type { AudioPlayOptions, AudioSound } from "@opentui/core"
import { createTuiAttention } from "@opencode-ai/tui/attention"
import type { Notifier, NotifierNotifyOptions } from "@opencode-ai/tui/notify"
import type { TuiConfig } from "@opencode-ai/tui/config"

type FocusEvent = "focus" | "blur"

type AttentionConfig = Pick<TuiConfig.Resolved, "attention">

class FakeRenderer {
  isDestroyed = false
  listeners: Record<FocusEvent, Set<() => void>> = {
    focus: new Set(),
    blur: new Set(),
  }

  on(event: FocusEvent, listener: () => void) {
    this.listeners[event].add(listener)
    return this
  }

  off(event: FocusEvent, listener: () => void) {
    this.listeners[event].delete(listener)
    return this
  }

  emit(event: FocusEvent) {
    for (const listener of this.listeners[event]) listener()
  }

  listenerCount(event: FocusEvent) {
    return this.listeners[event].size
  }
}

class FakeAudioEngine {
  loadResult: AudioSound | null = 1
  playResult: number | null = 1
  loadCalls = 0
  playCalls = 0
  volumes: (number | undefined)[] = []
  loadPaths: string[] = []
  rejectLoad = false
  rejectPaths = new Set<string>()

  async loadSoundFile(path: string) {
    this.loadCalls += 1
    this.loadPaths.push(path)
    if (this.rejectLoad || this.rejectPaths.has(path)) throw new Error("decode failed")
    return this.loadResult
  }

  play(_sound: AudioSound, options?: AudioPlayOptions) {
    this.playCalls += 1
    this.volumes.push(options?.volume)
    return this.playResult
  }
}

class FakeNotifier implements Notifier {
  calls: { message: string; title: string | undefined }[] = []
  options: NotifierNotifyOptions[] = []
  closed: string[] = []
  styles: {
    message: string
    heroPath: string | undefined
    event: string | undefined
    scenario: string | undefined
  }[] = []
  result = true
  throws = false
  disposed = false
  async notify(message: string, opts?: { title?: string; heroPath?: string; event?: string; scenario?: string }) {
    this.calls.push({ message, title: opts?.title })
    this.options.push(opts ?? {})
    this.styles.push({ message, heroPath: opts?.heroPath, event: opts?.event, scenario: opts?.scenario })
    if (this.throws) throw new Error("notify failed")
    return this.result
  }
  close(key: string) {
    this.closed.push(key)
  }
  dispose() {
    this.disposed = true
  }
}

class FakeKV {
  store: Record<string, unknown> = {}

  get ready() {
    return true
  }

  get<Value = unknown>(key: string, fallback?: Value) {
    return (this.store[key] ?? fallback) as Value
  }

  set(key: string, value: unknown) {
    this.store[key] = value
  }
}

const attentionDefaults: AttentionConfig["attention"] = {
  enabled: true,
  notifications: true,
  suppress_when_focused: false,
  sound: true,
  volume: 0.4,
  sounds: {},
  hero: {},
  scenario: {},
  notification_system: undefined,
  timeout: undefined,
}

function config(attention: Partial<AttentionConfig["attention"]> = {}): AttentionConfig {
  return { attention: { ...attentionDefaults, ...attention } }
}

// Each notify() lands 5s after the previous one, so unrelated assertions are
// not affected by the one-second debounce. Tests that exercise debouncing pass
// their own controllable clock.
function spacedClock() {
  let at = 0
  return () => (at += 5_000)
}

function makeAttention(opts: {
  renderer: FakeRenderer
  audio: FakeAudioEngine
  notifier?: FakeNotifier
  config?: AttentionConfig
  platform?: string
  focusProbe?: { probe(): Promise<{ focused: boolean | undefined; reason: string }> }
  watchingSession?: () => string | undefined
  kv?: Parameters<typeof createTuiAttention>[0]["kv"]
  focusLog?: { record(focus: "unknown" | "focused" | "blurred", detail: string): void }
  now?: () => number
}) {
  return createTuiAttention({
    renderer: opts.renderer,
    config: opts.config ?? config(),
    kv: opts.kv,
    audio: opts.audio,
    notifier: opts.notifier ?? new FakeNotifier(),
    platform: opts.platform ?? "linux",
    focusProbe: opts.focusProbe,
    watchingSession: opts.watchingSession,
    focusLog: opts.focusLog,
    now: opts.now ?? spacedClock(),
  })
}

describe("createTuiAttention", () => {
  test("defaults to delivering both channels (suppress off)", async () => {
    const renderer = new FakeRenderer()
    const audio = new FakeAudioEngine()
    const notifier = new FakeNotifier()
    const attention = makeAttention({ renderer, audio, notifier })

    expect(await attention.notify({ message: "hello", hostControlled: true })).toEqual({
      ok: true,
      notification: true,
      sound: true,
    })
    expect(notifier.calls).toHaveLength(1)
    expect(audio.playCalls).toBe(1)
  })

  test("supports blurred-only requests", async () => {
    const renderer = new FakeRenderer()
    const audio = new FakeAudioEngine()
    const notifier = new FakeNotifier()
    const attention = makeAttention({ renderer, audio, notifier })

    expect(
      await attention.notify({ message: "unknown", notification: { when: "blurred" }, sound: { when: "blurred" } }),
    ).toEqual({
      ok: false,
      notification: false,
      sound: false,
      skipped: "focus_unknown",
    })
    renderer.emit("focus")
    expect(
      await attention.notify({ message: "focused", notification: { when: "blurred" }, sound: { when: "blurred" } }),
    ).toEqual({
      ok: false,
      notification: false,
      sound: false,
      skipped: "focused",
    })
    renderer.emit("blur")
    expect(
      await attention.notify({ message: "blurred", notification: { when: "blurred" }, sound: { when: "blurred" } }),
    ).toEqual({
      ok: true,
      notification: true,
      sound: true,
    })
    expect(audio.playCalls).toBe(1)
  })

  test("supports focused-only requests", async () => {
    const renderer = new FakeRenderer()
    const notifier = new FakeNotifier()
    const attention = makeAttention({ renderer, audio: new FakeAudioEngine(), notifier })

    expect(await attention.notify({ message: "unknown", notification: { when: "focused" }, sound: false })).toEqual({
      ok: false,
      notification: false,
      sound: false,
      skipped: "focus_unknown",
    })
    renderer.emit("blur")
    expect(await attention.notify({ message: "blurred", notification: { when: "focused" }, sound: false })).toEqual({
      ok: false,
      notification: false,
      sound: false,
      skipped: "blurred",
    })
    renderer.emit("focus")
    expect(await attention.notify({ message: "focused", notification: { when: "focused" }, sound: false })).toEqual({
      ok: true,
      notification: true,
      sound: false,
    })
    expect(notifier.calls).toEqual([{ title: undefined, message: "focused" }])
  })

  test("on windows uses the focus probe (GetForegroundWindow) instead of renderer events", async () => {
    const renderer = new FakeRenderer()
    const audio = new FakeAudioEngine()
    const notifier = new FakeNotifier()
    let probeValue: boolean | undefined = undefined
    const probe = { probe: async () => ({ focused: probeValue, reason: "test" }) }
    const attention = makeAttention({
      renderer,
      audio,
      notifier,
      platform: "win32",
      focusProbe: probe,
    })

    // focused (terminal is foreground) → when:"blurred" is skipped
    probeValue = true
    expect(
      await attention.notify({ message: "focused", notification: { when: "blurred" }, sound: { when: "blurred" } }),
    ).toEqual({
      ok: false,
      notification: false,
      sound: false,
      skipped: "focused",
    })
    expect(notifier.calls).toHaveLength(0)
    expect(audio.playCalls).toBe(0)

    // blurred (user switched away) → notify + sound
    probeValue = false
    expect(
      await attention.notify({ message: "away", notification: { when: "blurred" }, sound: { when: "blurred" } }),
    ).toEqual({
      ok: true,
      notification: true,
      sound: true,
    })
    expect(notifier.calls).toEqual([{ title: undefined, message: "away" }])
    expect(audio.playCalls).toBe(1)

    // probe failed (unavailable/hung) → fail OPEN: deliver. A spurious
    // toast beats a permanently silent notification channel on systems where
    // the probe can never work.
    probeValue = undefined
    expect(
      await attention.notify({ message: "unknown", notification: { when: "blurred" }, sound: { when: "blurred" } }),
    ).toEqual({
      ok: true,
      notification: true,
      sound: true,
    })
    expect(notifier.calls).toHaveLength(2)
    expect(audio.playCalls).toBe(2)

    // On real win32 the renderer never fires focus events (libuv drops them),
    // so focus stays "unknown" and the probe runs. Emitting here exercises the
    // happy path; under the unified rule the emit would be respected, but it
    // agrees with the probe (focused → skip).
    renderer.emit("focus")
    probeValue = true
    expect(
      await attention.notify({
        message: "still focused",
        notification: { when: "blurred" },
        sound: { when: "blurred" },
      }),
    ).toEqual({
      ok: false,
      notification: false,
      sound: false,
      skipped: "focused",
    })
  })

  test("suppress_when_focused false skips the focus probe and notifies regardless of focus", async () => {
    const renderer = new FakeRenderer()
    const audio = new FakeAudioEngine()
    const notifier = new FakeNotifier()
    let probeCalls = 0
    const probe = { probe: async () => (probeCalls++, { focused: true, reason: "test" }) }
    const attention = makeAttention({
      renderer,
      audio,
      notifier,
      platform: "win32",
      focusProbe: probe,
      config: config({ suppress_when_focused: false }),
    })

    // Probe would report focused, but suppression is off → never probed, and the
    // host-controlled request still fires.
    expect(await attention.notify({ message: "hi", hostControlled: true })).toEqual({
      ok: true,
      notification: true,
      sound: true,
    })
    expect(probeCalls).toBe(0)
    expect(notifier.calls).toEqual([{ title: undefined, message: "hi" }])
  })

  test("suppress_when_focused true suppresses only the session on screen", async () => {
    const renderer = new FakeRenderer()
    const attention = makeAttention({
      renderer,
      audio: new FakeAudioEngine(),
      notifier: new FakeNotifier(),
      config: config({ suppress_when_focused: true }),
      watchingSession: () => "ses_watched",
    })
    renderer.emit("focus")

    expect(await attention.notify({ hostControlled: true, sessionId: "ses_watched", message: "same" })).toEqual({
      ok: false,
      notification: false,
      sound: false,
      skipped: "focused",
    })
    expect(await attention.notify({ hostControlled: true, sessionId: "ses_other", message: "other" })).toEqual({
      ok: true,
      notification: true,
      sound: true,
    })
    // No session id: the host cannot know which session is on screen, so it
    // fails open rather than swallowing a blocking prompt.
    expect(await attention.notify({ hostControlled: true, message: "anonymous" })).toEqual({
      ok: true,
      notification: true,
      sound: true,
    })
  })

  test("settings KV toggles suppress_when_focused at runtime", async () => {
    const renderer = new FakeRenderer()
    const kv = new FakeKV()
    const attention = makeAttention({
      renderer,
      audio: new FakeAudioEngine(),
      notifier: new FakeNotifier(),
      config: config({ suppress_when_focused: false }),
      watchingSession: () => "ses_1",
      kv,
    })
    renderer.emit("focus")

    expect(await attention.notify({ hostControlled: true, sessionId: "ses_1", message: "one" })).toEqual({
      ok: true,
      notification: true,
      sound: true,
    })
    kv.set("attention_suppress_when_focused", true)
    expect(await attention.notify({ hostControlled: true, sessionId: "ses_1", message: "two" })).toEqual({
      ok: false,
      notification: false,
      sound: false,
      skipped: "focused",
    })
  })

  test("suppress_when_focused true fails open while focus is unknown", async () => {
    const attention = makeAttention({
      renderer: new FakeRenderer(),
      audio: new FakeAudioEngine(),
      notifier: new FakeNotifier(),
      config: config({ suppress_when_focused: true }),
      watchingSession: () => "ses_watched",
    })

    expect(
      await attention.notify({ hostControlled: true, sessionId: "ses_watched", message: "unknown focus" }),
    ).toEqual({
      ok: true,
      notification: true,
      sound: true,
    })
  })

  test("an explicit when keeps its focus semantics while suppress_when_focused is on", async () => {
    const renderer = new FakeRenderer()
    const attention = makeAttention({
      renderer,
      audio: new FakeAudioEngine(),
      notifier: new FakeNotifier(),
      config: config({ suppress_when_focused: true }),
      watchingSession: () => "ses_watched",
    })
    renderer.emit("focus")

    // An explicit `when` wins over the host's focused-session rule.
    expect(
      await attention.notify({
        sessionId: "ses_watched",
        message: "always",
        notification: { when: "always" },
        sound: { when: "always" },
      }),
    ).toEqual({ ok: true, notification: true, sound: true })

    // An explicit focus condition is still evaluated as before, not replaced by
    // the host rule: focused + when:"blurred" skips.
    expect(
      await attention.notify({
        sessionId: "ses_watched",
        message: "blurred",
        notification: { when: "blurred" },
        sound: { when: "blurred" },
      }),
    ).toEqual({ ok: false, notification: false, sound: false, skipped: "focused" })
  })

  test("non-focus-gated requests (subagent: notification off, sound always) deliver regardless of the probe", async () => {
    const renderer = new FakeRenderer()
    const audio = new FakeAudioEngine()
    const notifier = new FakeNotifier()
    let probeCalls = 0
    const probe = { probe: async () => (probeCalls++, { focused: true, reason: "test" }) } // focused
    const attention = makeAttention({
      renderer,
      audio,
      notifier,
      platform: "win32",
      focusProbe: probe,
    })

    // notification:false + sound.when:"always" → probe result irrelevant → deliver.
    const result = await attention.notify({
      message: "sub done",
      notification: false,
      sound: { name: "done", when: "always" },
    })
    expect(result).toEqual({ ok: true, notification: false, sound: true })
    // The FFI probe is a few syscalls, so it runs on every request — no gating.
    expect(probeCalls).toBe(1)
    expect(notifier.calls).toHaveLength(0)
    expect(audio.playCalls).toBe(1)
  })

  test("windows probe runs per request so focus changes take effect immediately", async () => {
    const renderer = new FakeRenderer()
    const audio = new FakeAudioEngine()
    const notifier = new FakeNotifier()
    let probeCalls = 0
    let probeValue = false
    const probe = { probe: async () => (probeCalls++, { focused: probeValue, reason: "test" }) }
    const attention = makeAttention({
      renderer,
      audio,
      notifier,
      platform: "win32",
      focusProbe: probe,
    })

    await attention.notify({ message: "one", notification: { when: "blurred" }, sound: { when: "blurred" } })
    expect(notifier.calls).toHaveLength(1)

    // User alt-tabs back to the terminal between bursts → next request sees it
    // live (no TTL cache to go stale).
    probeValue = true
    expect(
      await attention.notify({ message: "two", notification: { when: "blurred" }, sound: { when: "blurred" } }),
    ).toEqual({
      ok: false,
      notification: false,
      sound: false,
      skipped: "focused",
    })
    expect(probeCalls).toBe(2)
    expect(notifier.calls).toHaveLength(1)
  })

  test("on darwin uses the focus probe (Terminal.app lacks DEC 1004) instead of renderer events", async () => {
    const renderer = new FakeRenderer()
    const audio = new FakeAudioEngine()
    const notifier = new FakeNotifier()
    let probeValue: boolean | undefined = false
    const probe = { probe: async () => ({ focused: probeValue, reason: "test" }) }
    const attention = makeAttention({
      renderer,
      audio,
      notifier,
      platform: "darwin",
      focusProbe: probe,
    })

    // blurred (another app frontmost) → notify + sound
    probeValue = false
    expect(
      await attention.notify({ message: "away", notification: { when: "blurred" }, sound: { when: "blurred" } }),
    ).toEqual({
      ok: true,
      notification: true,
      sound: true,
    })

    // focused (Terminal.app is frontmost) → suppress
    probeValue = true
    expect(
      await attention.notify({ message: "back", notification: { when: "blurred" }, sound: { when: "blurred" } }),
    ).toEqual({
      ok: false,
      notification: false,
      sound: false,
      skipped: "focused",
    })

    // probe unavailable (AppKit/ObjC failed to load) → fail open and deliver
    probeValue = undefined
    expect(
      await attention.notify({ message: "unknown", notification: { when: "blurred" }, sound: { when: "blurred" } }),
    ).toEqual({
      ok: true,
      notification: true,
      sound: true,
    })
  })

  test("on darwin prefers renderer focus events (iTerm2/Ghostty DEC 1004) over the probe", async () => {
    const renderer = new FakeRenderer()
    const audio = new FakeAudioEngine()
    const notifier = new FakeNotifier()
    let probeCalls = 0
    // Probe would say focused (Terminal.app frontmost), but the renderer has
    // reported focus via DEC 1004, so its per-tab signal wins and the probe
    // is never consulted.
    const probe = { probe: async () => (probeCalls++, { focused: true, reason: "test" }) }
    const attention = makeAttention({
      renderer,
      audio,
      notifier,
      platform: "darwin",
      focusProbe: probe,
    })

    renderer.emit("blur")
    expect(
      await attention.notify({ message: "other tab", notification: { when: "blurred" }, sound: { when: "blurred" } }),
    ).toEqual({
      ok: true,
      notification: true,
      sound: true,
    })
    expect(probeCalls).toBe(0)

    renderer.emit("focus")
    expect(
      await attention.notify({ message: "back", notification: { when: "blurred" }, sound: { when: "blurred" } }),
    ).toEqual({
      ok: false,
      notification: false,
      sound: false,
      skipped: "focused",
    })
    expect(probeCalls).toBe(0)
  })

  test("reports focus decisions to the focus log with the probe reason", async () => {
    const renderer = new FakeRenderer()
    const audio = new FakeAudioEngine()
    const notifier = new FakeNotifier()
    const entries: string[] = []
    let probeValue = true
    const attention = makeAttention({
      renderer,
      audio,
      notifier,
      platform: "win32",
      config: config({ suppress_when_focused: true }),
      watchingSession: () => "ses_1",
      focusProbe: { probe: async () => ({ focused: probeValue, reason: "console-owner" }) },
      focusLog: { record: (focus, detail) => entries.push(`${focus} ${detail}`) },
    })

    await attention.notify({ hostControlled: true, sessionId: "ses_1", message: "one" })
    probeValue = false
    await attention.notify({ hostControlled: true, sessionId: "ses_1", message: "two" })

    // Repeated identical states are collapsed by createFocusLog, not here.
    expect(entries).toEqual([
      "focused source=probe reason=console-owner notify=skip:focused sound=skip:focused suppress_when_focused=true viewing=true",
      "blurred source=probe reason=console-owner notify=deliver sound=play suppress_when_focused=true viewing=false",
    ])
  })

  test("logs renderer focus events on platforms that report them", () => {
    const entries: string[] = []
    const renderer = new FakeRenderer()
    makeAttention({
      renderer,
      audio: new FakeAudioEngine(),
      focusLog: { record: (focus, detail) => entries.push(`${focus} ${detail}`) },
    })

    renderer.emit("focus")
    renderer.emit("blur")
    expect(entries).toEqual(["focused source=renderer", "blurred source=renderer"])
  })

  test("notification can deliver while focused when requested", async () => {
    const renderer = new FakeRenderer()
    const audio = new FakeAudioEngine()
    const notifier = new FakeNotifier()
    const attention = makeAttention({ renderer, audio, notifier })
    renderer.emit("focus")

    expect(await attention.notify({ message: "hello", notification: { when: "always" } })).toEqual({
      ok: true,
      notification: true,
      sound: true,
    })
    expect(audio.playCalls).toBe(1)
    expect(notifier.calls).toEqual([{ title: undefined, message: "hello" }])
  })

  test("notifies while blurred", async () => {
    const renderer = new FakeRenderer()
    const notifier = new FakeNotifier()
    const attention = makeAttention({ renderer, audio: new FakeAudioEngine(), notifier })
    renderer.emit("blur")

    expect(await attention.notify({ title: "opencode", message: "hello", sound: false })).toEqual({
      ok: true,
      notification: true,
      sound: false,
    })
    expect(notifier.calls).toEqual([{ title: "opencode", message: "hello" }])
  })

  test("sends no notification title unless the caller supplies one", async () => {
    const renderer = new FakeRenderer()
    const notifier = new FakeNotifier()
    const attention = makeAttention({ renderer, audio: new FakeAudioEngine(), notifier })
    renderer.emit("blur")

    await attention.notify({ message: "untitled", sound: false })
    await attention.notify({ title: "   \u001b[31m ", message: "blank title", sound: false })
    await attention.notify({ title: " mine ", message: "titled", sound: false })

    // An absent or blank title must reach the notifier as undefined so each
    // backend applies its own default: the Windows toast drops the line, while
    // osascript/Ghostty fall back to their brand title.
    expect(notifier.calls).toEqual([
      { title: undefined, message: "untitled" },
      { title: undefined, message: "blank title" },
      { title: "mine", message: "titled" },
    ])
  })

  test("resolves per-event hero and scenario", async () => {
    const renderer = new FakeRenderer()
    const notifier = new FakeNotifier()
    const attention = makeAttention({
      renderer,
      audio: new FakeAudioEngine(),
      notifier,
      config: config({
        hero: { permission: "/tmp/permission-hero.png" },
        scenario: { permission: "reminder", question: "urgent" },
      }),
    })
    renderer.emit("blur")

    await attention.notify({ message: "Permission needs input", sound: { name: "permission" } })
    await attention.notify({ message: "Question needs input", sound: { name: "question" } })

    expect(notifier.calls).toEqual([
      { title: undefined, message: "Permission needs input" },
      { title: undefined, message: "Question needs input" },
    ])
    expect(notifier.styles).toEqual([
      {
        message: "Permission needs input",
        heroPath: "/tmp/permission-hero.png",
        event: "permission",
        scenario: "reminder",
      },
      { message: "Question needs input", heroPath: undefined, event: "question", scenario: "urgent" },
    ])
  })

  test("when requested, blurred-only calls do not notify or play sound while focused", async () => {
    const renderer = new FakeRenderer()
    const audio = new FakeAudioEngine()
    const notifier = new FakeNotifier()
    const attention = makeAttention({ renderer, audio, notifier })
    renderer.emit("focus")

    expect(
      await attention.notify({ message: "hello", notification: { when: "blurred" }, sound: { when: "blurred" } }),
    ).toEqual({
      ok: false,
      notification: false,
      sound: false,
      skipped: "focused",
    })
    expect(notifier.calls).toHaveLength(0)
    expect(audio.loadCalls).toBe(0)
  })

  test("can play sound always while notification is blurred-only", async () => {
    const renderer = new FakeRenderer()
    const audio = new FakeAudioEngine()
    const notifier = new FakeNotifier()
    const attention = makeAttention({ renderer, audio, notifier })
    renderer.emit("focus")

    expect(
      await attention.notify({
        message: "hello",
        notification: { when: "blurred" },
        sound: { name: "question" },
      }),
    ).toEqual({
      ok: true,
      notification: false,
      sound: true,
    })
    expect(notifier.calls).toHaveLength(0)
    expect(audio.playCalls).toBe(1)

    renderer.emit("blur")
    expect(
      await attention.notify({
        message: "hello again",
        sound: { name: "question" },
      }),
    ).toEqual({
      ok: true,
      notification: true,
      sound: true,
    })
    expect(notifier.calls).toEqual([{ title: undefined, message: "hello again" }])
  })

  test("can disable notification per call while still playing sound", async () => {
    const renderer = new FakeRenderer()
    const audio = new FakeAudioEngine()
    const notifier = new FakeNotifier()
    const attention = makeAttention({ renderer, audio, notifier })

    expect(await attention.notify({ message: "hello", notification: false })).toEqual({
      ok: true,
      notification: false,
      sound: true,
    })
    expect(notifier.calls).toHaveLength(0)
    expect(audio.playCalls).toBe(1)
  })

  test("skips empty messages and disabled attention", async () => {
    const empty = new FakeRenderer()
    empty.emit("blur")
    const disabled = new FakeRenderer()
    disabled.emit("blur")

    expect(await makeAttention({ renderer: empty, audio: new FakeAudioEngine() }).notify({ message: " \n " })).toEqual({
      ok: false,
      notification: false,
      sound: false,
      skipped: "empty_message",
    })
    expect(
      await makeAttention({
        renderer: disabled,
        audio: new FakeAudioEngine(),
        config: config({ enabled: false }),
      }).notify({ message: "hello" }),
    ).toEqual({
      ok: false,
      notification: false,
      sound: false,
      skipped: "attention_disabled",
    })
  })

  test("respects notification and sound config independently", async () => {
    const renderer = new FakeRenderer()
    const audio = new FakeAudioEngine()
    const notifier = new FakeNotifier()
    const attention = makeAttention({ renderer, audio, notifier, config: config({ notifications: false }) })
    renderer.emit("blur")

    expect(await attention.notify({ message: "hello", sound: true })).toEqual({
      ok: true,
      notification: false,
      sound: true,
    })
    expect(notifier.calls).toHaveLength(0)
    expect(audio.playCalls).toBe(1)

    const soundDisabledRenderer = new FakeRenderer()
    const soundDisabledAudio = new FakeAudioEngine()
    const soundDisabledNotifier = new FakeNotifier()
    const soundDisabled = makeAttention({
      renderer: soundDisabledRenderer,
      audio: soundDisabledAudio,
      notifier: soundDisabledNotifier,
      config: config({ sound: false }),
    })
    soundDisabledRenderer.emit("blur")

    expect(await soundDisabled.notify({ message: "hello", sound: true })).toEqual({
      ok: true,
      notification: true,
      sound: false,
    })
    expect(soundDisabledAudio.loadCalls).toBe(0)
  })

  test("KV toggles mute desktop notifications and sounds independently", async () => {
    const renderer = new FakeRenderer()
    const audio = new FakeAudioEngine()
    const notifier = new FakeNotifier()
    const kv = new FakeKV()
    const attention = createTuiAttention({
      renderer,
      config: config(),
      kv,
      audio,
      notifier,
      platform: "linux",
      now: spacedClock(),
    })
    renderer.emit("blur")

    kv.set("attention_notifications_enabled", false)
    expect(await attention.notify({ message: "no popup" })).toEqual({ ok: true, notification: false, sound: true })
    expect(notifier.calls).toHaveLength(0)

    kv.set("attention_notifications_enabled", true)
    kv.set("attention_sound_enabled", false)
    expect(await attention.notify({ message: "no sound" })).toEqual({ ok: true, notification: true, sound: false })
    expect(notifier.calls).toHaveLength(1)
    expect(audio.loadCalls).toBe(1)
  })

  test("KV can re-enable notifications that config disabled", async () => {
    const renderer = new FakeRenderer()
    const notifier = new FakeNotifier()
    const kv = new FakeKV()
    kv.set("attention_notifications_enabled", true)
    const attention = createTuiAttention({
      renderer,
      config: config({ notifications: false }),
      kv,
      audio: new FakeAudioEngine(),
      notifier,
      platform: "linux",
      now: spacedClock(),
    })
    renderer.emit("blur")

    expect(await attention.notify({ message: "hello" })).toEqual({ ok: true, notification: true, sound: true })
    expect(notifier.calls).toHaveLength(1)
  })

  test("loads audio lazily only for eligible sound requests", async () => {
    const renderer = new FakeRenderer()
    const audio = new FakeAudioEngine()
    const notifier = new FakeNotifier()
    const attention = makeAttention({ renderer, audio, notifier })

    await attention.notify({ message: "unknown", notification: { when: "blurred" }, sound: { when: "blurred" } })
    expect(audio.loadCalls).toBe(0)

    renderer.emit("blur")
    expect(await attention.notify({ message: "blurred", sound: { volume: 2 } })).toEqual({
      ok: true,
      notification: true,
      sound: true,
    })
    expect(audio.loadCalls).toBe(1)
    expect(audio.volumes).toEqual([1])
  })

  test("handles unavailable playback and delegates sound loading", async () => {
    const unavailableRenderer = new FakeRenderer()
    const unavailableAudio = new FakeAudioEngine()
    unavailableAudio.playResult = null
    const unavailable = makeAttention({ renderer: unavailableRenderer, audio: unavailableAudio })
    unavailableRenderer.emit("blur")

    expect(await unavailable.notify({ message: "hello", sound: true })).toEqual({
      ok: true,
      notification: true,
      sound: false,
    })
    expect(unavailableAudio.loadCalls).toBe(1)
    expect(unavailableAudio.playCalls).toBe(1)

    const repeatedRenderer = new FakeRenderer()
    const repeatedAudio = new FakeAudioEngine()
    const repeated = makeAttention({ renderer: repeatedRenderer, audio: repeatedAudio })
    repeatedRenderer.emit("blur")

    await repeated.notify({ message: "one", sound: true })
    await repeated.notify({ message: "two", sound: true })
    expect(repeatedAudio.loadCalls).toBe(2)
    expect(repeatedAudio.playCalls).toBe(2)
  })

  test("uses config sound overrides and falls back on load failure", async () => {
    const renderer = new FakeRenderer()
    const audio = new FakeAudioEngine()
    audio.rejectLoad = true
    const attention = makeAttention({
      renderer,
      audio,
      config: config({ sounds: { question: "/tmp/bad-question.mp3" } }),
    })
    renderer.emit("blur")

    expect(await attention.notify({ message: "question", sound: { name: "question" } })).toEqual({
      ok: true,
      notification: true,
      sound: false,
    })
    expect(audio.loadPaths).toContain("/tmp/bad-question.mp3")
  })

  test("falls back to the catalog default when the config sound cannot be decoded", async () => {
    const renderer = new FakeRenderer()
    const audio = new FakeAudioEngine()
    audio.rejectPaths.add("/tmp/bad-question.mp3")
    const attention = makeAttention({
      renderer,
      audio,
      config: config({ sounds: { question: "/tmp/bad-question.mp3" } }),
    })
    renderer.emit("blur")

    expect(await attention.notify({ message: "question", sound: { name: "question" } })).toEqual({
      ok: true,
      notification: true,
      sound: true,
    })
    expect(audio.loadPaths[0]).toBe("/tmp/bad-question.mp3")
    expect(audio.loadPaths).toHaveLength(2)
  })

  test("debounces repeat notifications for the same message within a second", async () => {
    let at = 0
    const renderer = new FakeRenderer()
    const audio = new FakeAudioEngine()
    const notifier = new FakeNotifier()
    const attention = makeAttention({ renderer, audio, notifier, now: () => at })
    renderer.emit("blur")

    expect(await attention.notify({ message: "same" })).toEqual({ ok: true, notification: true, sound: true })
    at += 400
    expect(await attention.notify({ message: "same" })).toEqual({ ok: false, notification: false, sound: false })
    expect(notifier.calls).toHaveLength(1)
    expect(audio.playCalls).toBe(1)

    // Past the window both channels may fire again.
    at += 700
    expect(await attention.notify({ message: "same" })).toEqual({ ok: true, notification: true, sound: true })
    expect(notifier.calls).toHaveLength(2)
    expect(audio.playCalls).toBe(2)
  })

  test("does not collapse the same message from different sessions", async () => {
    let at = 0
    const renderer = new FakeRenderer()
    const notifier = new FakeNotifier()
    const attention = makeAttention({
      renderer,
      audio: new FakeAudioEngine(),
      notifier,
      now: () => at,
    })
    renderer.emit("blur")

    const request = { message: "Permission needs input", sound: false as const }
    expect(await attention.notify({ ...request, title: "Session A" })).toEqual({
      ok: true,
      notification: true,
      sound: false,
    })
    at += 100
    expect(await attention.notify({ ...request, title: "Session B" })).toEqual({
      ok: true,
      notification: true,
      sound: false,
    })
    expect(notifier.calls.map((call) => call.title)).toEqual(["Session A", "Session B"])

    // The same session + message pair is still deduped inside the window.
    at += 100
    expect(await attention.notify({ ...request, title: "Session A" })).toEqual({
      ok: false,
      notification: false,
      sound: false,
    })
    expect(notifier.calls).toHaveLength(2)
  })

  test("does not collapse the same untitled message from different sessions", async () => {
    let at = 0
    const renderer = new FakeRenderer()
    const notifier = new FakeNotifier()
    const attention = makeAttention({
      renderer,
      audio: new FakeAudioEngine(),
      notifier,
      now: () => at,
    })
    renderer.emit("blur")

    // Untitled sessions share the product-name title: only the session id can
    // tell their notifications apart.
    const request = { message: "Permission needs input", sound: false as const, title: "DevEco Code" }
    expect(await attention.notify({ ...request, sessionId: "ses_a" })).toEqual({
      ok: true,
      notification: true,
      sound: false,
    })
    at += 100
    expect(await attention.notify({ ...request, sessionId: "ses_b" })).toEqual({
      ok: true,
      notification: true,
      sound: false,
    })
    expect(notifier.calls).toHaveLength(2)
  })

  test("a focus-skipped notification does not consume the per-message debounce window", async () => {
    let at = 0
    const renderer = new FakeRenderer()
    const notifier = new FakeNotifier()
    const attention = makeAttention({ renderer, audio: new FakeAudioEngine(), notifier, now: () => at })
    renderer.emit("focus")

    // Skipped while focused: nothing was sent, so this message must not be
    // marked as "recently notified".
    expect(await attention.notify({ message: "same", notification: { when: "blurred" }, sound: false })).toEqual({
      ok: false,
      notification: false,
      sound: false,
      skipped: "focused",
    })

    // Still well inside the one-second window and now blurred: the real alert
    // must go out instead of being swallowed by the skipped request.
    at += 10
    renderer.emit("blur")
    expect(await attention.notify({ message: "same", notification: { when: "blurred" }, sound: false })).toEqual({
      ok: true,
      notification: true,
      sound: false,
    })
    expect(notifier.calls).toHaveLength(1)
  })

  test("a notification:false request does not consume the per-message debounce window", async () => {
    let at = 0
    const renderer = new FakeRenderer()
    const notifier = new FakeNotifier()
    const attention = makeAttention({ renderer, audio: new FakeAudioEngine(), notifier, now: () => at })
    renderer.emit("blur")

    expect(await attention.notify({ message: "same", notification: false, sound: false })).toEqual({
      ok: false,
      notification: false,
      sound: false,
    })

    at += 10
    expect(await attention.notify({ message: "same", sound: false })).toEqual({
      ok: true,
      notification: true,
      sound: false,
    })
    expect(notifier.calls).toHaveLength(1)
  })

  test("distinct messages still notify within a second but share one sound slot", async () => {
    let at = 0
    const renderer = new FakeRenderer()
    const audio = new FakeAudioEngine()
    const notifier = new FakeNotifier()
    const attention = makeAttention({ renderer, audio, notifier, now: () => at })
    renderer.emit("blur")

    expect(await attention.notify({ message: "Permission needs input" })).toEqual({
      ok: true,
      notification: true,
      sound: true,
    })
    at += 100
    // Stacked events (permission + done) for one moment: two popups would be
    // noise, and two pings overlap — keep the notification, drop the second sound.
    expect(await attention.notify({ message: "Session done" })).toEqual({
      ok: true,
      notification: true,
      sound: false,
    })
    expect(notifier.calls).toHaveLength(2)
    expect(audio.playCalls).toBe(1)
  })

  test("does not delay the sound behind a slow notification backend", async () => {
    const renderer = new FakeRenderer()
    const audio = new FakeAudioEngine()
    let release!: (value: boolean) => void
    const toast = new Promise<boolean>((resolve) => {
      release = resolve
    })
    const notifier = {
      calls: 0,
      notify() {
        this.calls += 1
        return toast
      },
    }
    const attention = createTuiAttention({
      renderer,
      config: config(),
      audio,
      notifier,
      platform: "linux",
      now: spacedClock(),
    })
    renderer.emit("blur")

    const pending = attention.notify({ message: "hello" })
    // A toast backend that has not answered yet must not hold the ping back.
    await Bun.sleep(0)
    expect(audio.playCalls).toBe(1)

    release(true)
    expect(await pending).toEqual({ ok: true, notification: true, sound: true })
  })

  test("an undecodable sound does not consume the debounce slot", async () => {
    let at = 0
    const renderer = new FakeRenderer()
    const audio = new FakeAudioEngine()
    const attention = makeAttention({ renderer, audio, now: () => at })

    audio.rejectLoad = true
    expect(await attention.notify({ message: "broken", notification: false })).toEqual({
      ok: false,
      notification: false,
      sound: false,
    })

    // Well inside the one-second window: the failed request must not have
    // taken the slot from a real alert.
    audio.rejectLoad = false
    at += 100
    expect(await attention.notify({ message: "real", notification: false })).toEqual({
      ok: true,
      notification: false,
      sound: true,
    })
  })

  test("a suppressed request does not consume the sound debounce slot", async () => {
    let at = 0
    const renderer = new FakeRenderer()
    const audio = new FakeAudioEngine()
    const attention = makeAttention({ renderer, audio, now: () => at })
    renderer.emit("focus")

    // Focus-gated request skipped → nothing played → slot must stay free.
    expect(
      await attention.notify({ message: "skipped", notification: { when: "blurred" }, sound: { when: "blurred" } }),
    ).toEqual({
      ok: false,
      notification: false,
      sound: false,
      skipped: "focused",
    })
    at += 10
    renderer.emit("blur")
    expect(
      await attention.notify({ message: "played", notification: { when: "blurred" }, sound: { when: "blurred" } }),
    ).toEqual({
      ok: true,
      notification: true,
      sound: true,
    })
    expect(audio.playCalls).toBe(1)
  })

  test("persists custom sounds in KV", () => {
    const kv = new FakeKV()
    const attention = createTuiAttention({
      renderer: new FakeRenderer(),
      config: config(),
      kv,
      notifier: new FakeNotifier(),
      platform: "linux",
    })

    expect(attention.soundboard.getCustomSound("question")).toBeUndefined()
    attention.soundboard.setCustomSound("question", "bip-bop-01")
    expect(attention.soundboard.getCustomSound("question")).toBe("bip-bop-01")
    expect(kv.store.attention_sound_custom_question).toBe("bip-bop-01")
    attention.soundboard.setCustomSound("question", undefined)
    expect(attention.soundboard.getCustomSound("question")).toBe("")
  })

  test("does not throw for notification or sound failures", async () => {
    const renderer = new FakeRenderer()
    const audio = new FakeAudioEngine()
    const notifier = new FakeNotifier()
    notifier.throws = true
    audio.rejectLoad = true
    const attention = makeAttention({ renderer, audio, notifier })
    renderer.emit("blur")

    expect(await attention.notify({ message: "hello", sound: true })).toEqual({
      ok: false,
      notification: false,
      sound: false,
    })
  })

  // The two channels are gated independently: a backend that reports failure
  // must not swallow the ping (and vice versa).
  test("plays the sound when the notification backend fails", async () => {
    const renderer = new FakeRenderer()
    const audio = new FakeAudioEngine()
    const notifier = new FakeNotifier()
    notifier.result = false
    const attention = makeAttention({ renderer, audio, notifier })
    renderer.emit("blur")

    expect(await attention.notify({ message: "hello" })).toEqual({
      ok: true,
      notification: false,
      sound: true,
    })
    expect(notifier.calls).toHaveLength(1)
    expect(audio.playCalls).toBe(1)
  })

  test("strips unsafe notification text", async () => {
    const renderer = new FakeRenderer()
    const notifier = new FakeNotifier()
    const attention = makeAttention({ renderer, audio: new FakeAudioEngine(), notifier })
    renderer.emit("blur")

    await attention.notify({
      title: "\u001b[31m danger\n title\u0007",
      message: "\u001b[32m hello\n world\u0000",
    })

    expect(notifier.calls).toEqual([{ title: "danger title", message: "hello world" }])
  })

  test("disposes renderer listeners", async () => {
    const renderer = new FakeRenderer()
    const audio = new FakeAudioEngine()
    const notifier = new FakeNotifier()
    const attention = makeAttention({ renderer, audio, notifier })
    renderer.emit("blur")
    await attention.notify({ message: "hello", sound: true })

    expect(renderer.listenerCount("focus")).toBe(1)
    expect(renderer.listenerCount("blur")).toBe(1)

    attention.dispose()
    renderer.isDestroyed = true

    expect(renderer.listenerCount("focus")).toBe(0)
    expect(renderer.listenerCount("blur")).toBe(0)
    expect(notifier.disposed).toBe(true)
    expect(audio.loadCalls).toBe(1)
    expect(await attention.notify({ message: "hello" })).toEqual({
      ok: false,
      notification: false,
      sound: false,
      skipped: "renderer_destroyed",
    })
  })
})

describe("toast interaction plumbing", () => {
  test("forwards session, request and permission choices to the notifier", async () => {
    const notifier = new FakeNotifier()
    const attention = makeAttention({ renderer: new FakeRenderer(), audio: new FakeAudioEngine(), notifier })

    await attention.notify({
      title: "Demo session",
      message: "Permission required: $ git status\nAlways allow: git status *",
      hostControlled: true,
      sessionId: "ses_1",
      requestId: "perm-1",
      choices: [{ id: "always", label: "Always allow" }],
      notification: { when: "always" },
    })

    expect(notifier.calls[0]?.message).toBe("Permission required: $ git status\nAlways allow: git status *")
    expect(notifier.options).toHaveLength(1)
    expect(notifier.options[0]).toMatchObject({
      sessionId: "ses_1",
      requestId: "perm-1",
      choices: [{ id: "always", label: "Always allow" }],
    })
  })

  test("closing a permission during the focus probe cancels both channels", async () => {
    const audio = new FakeAudioEngine()
    const notifier = new FakeNotifier()
    const focus = Promise.withResolvers<{ focused: boolean; reason: string }>()
    const attention = makeAttention({
      renderer: new FakeRenderer(),
      audio,
      notifier,
      focusProbe: { probe: () => focus.promise },
    })
    const delivery = attention.notify({ requestId: "perm-1", message: "Permission required" })
    attention.closeNotification?.("perm-1")
    focus.resolve({ focused: false, reason: "blurred" })

    expect(await delivery).toEqual({ ok: false, notification: false, sound: false })
    expect(notifier.calls).toHaveLength(0)
    expect(audio.loadCalls).toBe(0)
    attention.dispose()
  })

  test("closing a permission while loading audio cancels only that request's sound", async () => {
    const audio = new FakeAudioEngine()
    const loading = Promise.withResolvers<void>()
    const loaded = Promise.withResolvers<AudioSound | null>()
    audio.loadSoundFile = () => {
      loading.resolve()
      return loaded.promise
    }
    const attention = makeAttention({ renderer: new FakeRenderer(), audio, now: () => 1000 })
    const delivery = attention.notify({ requestId: "perm-1", message: "First", hostControlled: true })
    await loading.promise
    attention.closeNotification?.("perm-1")
    loaded.resolve(1)

    expect(await delivery).toMatchObject({ notification: true, sound: false })
    expect(audio.playCalls).toBe(0)
    const next = await attention.notify({ requestId: "perm-2", message: "Second", hostControlled: true })
    expect(next.sound).toBe(true)
    expect(audio.playCalls).toBe(1)
    attention.dispose()
  })

  test("closeNotification closes the toast by request id", () => {
    const notifier = new FakeNotifier()
    const attention = makeAttention({ renderer: new FakeRenderer(), audio: new FakeAudioEngine(), notifier })

    attention.closeNotification?.("perm-1")

    expect(notifier.closed).toEqual(["perm-1"])
  })

  test("two distinct request ids in one second both reach the notifier", async () => {
    const notifier = new FakeNotifier()
    let at = 0
    const attention = makeAttention({
      renderer: new FakeRenderer(),
      audio: new FakeAudioEngine(),
      notifier,
      now: () => (at += 100),
    })
    const request = {
      title: "Demo session",
      message: "Permission required: rm -rf /tmp/x",
      sessionId: "ses_1",
      notification: { when: "always" as const },
    }

    await attention.notify({ ...request, requestId: "perm-1" })
    await attention.notify({ ...request, requestId: "perm-2" })

    expect(notifier.options.map((opts) => opts.requestId)).toEqual(["perm-1", "perm-2"])
  })
})
