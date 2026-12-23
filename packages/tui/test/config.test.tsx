/** @jsxImportSource @opentui/solid */
import { testRender } from "@opentui/solid"
import { expect, test } from "bun:test"
import { Schema } from "effect"
import {
  AttentionSoundName,
  Info,
  LeaderTimeoutDefault,
  PluginSpec,
  resolve,
  TuiConfigProvider,
  type Info as TuiConfigInfo,
  useTuiConfig,
} from "../src/config"

const decodeInfo = Schema.decodeUnknownSync(Info)
const decodePlugin = Schema.decodeUnknownSync(PluginSpec)

test("defines package-owned plugin specs and attention sound names", () => {
  expect(decodePlugin("example-plugin")).toBe("example-plugin")
  expect(decodePlugin(["example-plugin", { enabled: true }])).toEqual(["example-plugin", { enabled: true }])
  expect(() => decodePlugin(["example-plugin"])).toThrow()
  expect(AttentionSoundName.literals).toEqual(["default", "question", "permission", "error", "done", "subagent_done"])
})

test("validates config constraints", () => {
  expect(
    decodeInfo({
      leader_timeout: 250,
      attention: { volume: 1, sounds: { done: "done.wav" } },
      prompt: { max_height: 10, max_width: "auto" },
      scroll_speed: 0.001,
      diff_style: "stacked",
      plugin: ["example-plugin"],
    }),
  ).toMatchObject({ leader_timeout: 250, attention: { volume: 1 }, diff_style: "stacked" })
  expect(() => decodeInfo({ leader_timeout: 0 })).toThrow()
  expect(() => decodeInfo({ attention: { volume: 1.1 } })).toThrow()
  expect(() => decodeInfo({ prompt: { max_width: 0 } })).toThrow()
  expect(() => decodeInfo({ scroll_speed: 0 })).toThrow()
  expect(decodeInfo({ attention: { sounds: { unknown: "sound.wav" } } })).toEqual({ attention: { sounds: {} } })
})

test("resolves host-neutral defaults", () => {
  const config = resolve({}, { terminalSuspend: true })

  expect(config.attention).toEqual({
    enabled: true,
    notifications: false,
    suppress_when_focused: true,
    sound: true,
    volume: 0.4,
    sounds: {},
    hero: {},
    scenario: {},
    notification_system: undefined,
    timeout: undefined,
  })
  expect(config.leader_timeout).toBe(LeaderTimeoutDefault)
  expect(config.mouse).toBe(true)
  expect(config.keybinds.has("terminal.suspend")).toBe(true)
  expect(config.keybinds.has("session.list")).toBe(true)
})

test("resolves overrides without mutating input", () => {
  const input: TuiConfigInfo = {
    theme: "custom",
    mouse: false,
    leader_timeout: 750,
    attention: {
      enabled: true,
      sound: false,
      volume: 0.8,
      sounds: { question: "/sounds/question.wav" },
    },
    keybinds: { session_list: "ctrl+l" },
  }
  const config = resolve(input, { terminalSuspend: true })

  expect(config).toMatchObject({ theme: "custom", mouse: false, leader_timeout: 750, attention: input.attention })
  expect(config.keybinds.get("session.list")).toHaveLength(1)
  expect(input.keybinds).toEqual({ session_list: "ctrl+l" })
})

test("disables suspend and assigns ctrl+z to undo when unsupported", () => {
  const config = resolve({}, { terminalSuspend: false })

  expect(config.keybinds.has("terminal.suspend")).toBe(false)
  expect(config.keybinds.get("input.undo")).toMatchObject([{ key: "ctrl+z,ctrl+-,super+z" }])
})

test("preserves an explicit undo binding when suspend is unsupported", () => {
  const config = resolve({ keybinds: { input_undo: "ctrl+u", terminal_suspend: "ctrl+s" } }, { terminalSuspend: false })

  expect(config.keybinds.has("terminal.suspend")).toBe(false)
  expect(config.keybinds.get("input.undo")).toHaveLength(1)
  expect(config.keybinds.get("input.undo")).toMatchObject([{ key: "ctrl+u" }])
})

test("provides resolved config through Solid context", async () => {
  const config = resolve({ theme: "custom" }, { terminalSuspend: true })

  function Consumer() {
    const value = useTuiConfig()
    return <text>{`${value.theme} ${value.mouse} ${value.leader_timeout}`}</text>
  }

  const app = await testRender(() => (
    <TuiConfigProvider config={config}>
      <Consumer />
    </TuiConfigProvider>
  ))
  try {
    await app.renderOnce()
    expect(app.captureCharFrame()).toContain(`custom true ${LeaderTimeoutDefault}`)
  } finally {
    app.renderer.destroy()
  }
})

test("requires the config provider", () => {
  expect(() => useTuiConfig()).toThrow("TuiConfigProvider is missing")
})

test("defines dialog.usage keybind defaults and gather wiring", () => {
  const config = resolve({}, { terminalSuspend: true })

  expect(config.keybinds.has("dialog.usage.tab.prev")).toBe(true)
  expect(config.keybinds.has("dialog.usage.tab.next")).toBe(true)
  expect(config.keybinds.has("dialog.usage.focus.sub")).toBe(true)
  expect(config.keybinds.has("dialog.usage.focus.top")).toBe(true)
  expect(config.keybinds.has("dialog.usage.dates.cycle")).toBe(true)
  expect(config.keybinds.has("dialog.usage.stats.copy")).toBe(true)
  expect(
    config.keybinds.gather("dialog.usage", [
      "dialog.usage.tab.prev",
      "dialog.usage.tab.next",
      "dialog.usage.focus.sub",
      "dialog.usage.focus.top",
      "dialog.usage.dates.cycle",
      "dialog.usage.stats.copy",
    ]),
  ).toHaveLength(6)
})

test("resolves attention delivery fields with defaults", () => {
  const resolved = resolve(decodeInfo({}), { terminalSuspend: true })
  expect(resolved.attention).toMatchObject({
    enabled: true,
    notifications: false,
    suppress_when_focused: true,
    sound: true,
    volume: 0.4,
    sounds: {},
    hero: {},
    scenario: {},
    notification_system: undefined,
    timeout: undefined,
  })
})

test("decodes attention delivery overrides", () => {
  const decoded = decodeInfo({
    attention: {
      notification_system: "ghostty",
      timeout: 8,
    },
  })
  expect(decoded.attention).toMatchObject({
    notification_system: "ghostty",
    timeout: 8,
  })
})
