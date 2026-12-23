export * as TuiConfig from "."

import { createBindingLookup } from "@opentui/keymap/extras"
import { Schema } from "effect"
import { createContext, type JSX, useContext } from "solid-js"
import { TuiKeybind } from "./keybind"

export const AttentionSoundName = Schema.Literals([
  "default",
  "question",
  "permission",
  "error",
  "done",
  "subagent_done",
])
export type AttentionSoundName = Schema.Schema.Type<typeof AttentionSoundName>

export const NotificationSystem = Schema.Literals(["osascript", "ghostty", "winrt"])
export type NotificationSystem = Schema.Schema.Type<typeof NotificationSystem>

export const PluginOptions = Schema.Record(Schema.String, Schema.Unknown)
export const PluginSpec = Schema.Union([Schema.String, Schema.mutable(Schema.Tuple([Schema.String, PluginOptions]))])

export const LeaderTimeoutDefault = 2000
export const LeaderTimeout = Schema.Int.check(Schema.isGreaterThan(0)).annotate({
  description: "Leader key timeout in milliseconds",
})

export const InterruptTimeoutDefault = 5000
export const InterruptTimeout = Schema.Int.check(Schema.isGreaterThan(0)).annotate({
  description: "Double-press interrupt timeout in milliseconds",
})

export const ScrollSpeed = Schema.Number.check(Schema.isGreaterThanOrEqualTo(0.001))
export const ScrollAcceleration = Schema.Struct({
  enabled: Schema.Boolean.annotate({ description: "Enable scroll acceleration" }),
}).annotate({ description: "Scroll acceleration settings" })
export const DiffStyle = Schema.Literals(["auto", "stacked"]).annotate({
  description: "Control diff rendering style: 'auto' adapts to terminal width, 'stacked' always shows single column",
})

export const AttentionSounds = Schema.Record(AttentionSoundName, Schema.optionalKey(Schema.String))
export type AttentionSoundPaths = Schema.Schema.Type<typeof AttentionSounds>
export const AttentionScenario = Schema.Literals(["default", "reminder", "urgent", "alarm", "incomingCall"])
export type AttentionScenario = Schema.Schema.Type<typeof AttentionScenario>
export const AttentionScenarios = Schema.Record(AttentionSoundName, Schema.optionalKey(AttentionScenario))
export type AttentionScenarioMap = Schema.Schema.Type<typeof AttentionScenarios>
export const Attention = Schema.Struct({
  enabled: Schema.optional(Schema.Boolean),
  notifications: Schema.optional(Schema.Boolean).annotate({
    description: "Deliver OS notifications for attention events; independent of sounds (default: false)",
  }),
  suppress_when_focused: Schema.optional(Schema.Boolean).annotate({
    description:
      "Suppress notifications/sounds only while the session currently on screen is the one being notified (default: true). Other sessions still alert while the terminal is focused",
  }),
  sound: Schema.optional(Schema.Boolean).annotate({
    description: "Play built-in attention sounds; independent of OS notifications (default: true)",
  }),
  volume: Schema.optional(Schema.Number.check(Schema.isGreaterThanOrEqualTo(0), Schema.isLessThanOrEqualTo(1))),
  sounds: Schema.optional(AttentionSounds),
  hero: Schema.optional(AttentionSounds).annotate({
    description: "Per-event Windows toast hero image paths (364x180 recommended). Relative paths resolve against tui.json",
  }),
  scenario: Schema.optional(AttentionScenarios).annotate({
    description: "Optional Windows toast scenario per event (default, reminder, urgent, alarm, incomingCall)",
  }),
  notification_system: Schema.optional(NotificationSystem).annotate({
    description:
      "OS notification backend: winrt (Windows toast), osascript (macOS), or ghostty (OSC 9, cross-platform). On Windows osascript is a legacy alias for winrt. Default: platform default",
  }),
  timeout: Schema.optional(Schema.Number.check(Schema.isGreaterThan(0))).annotate({
    description:
      "Notification lifetime in seconds: on Windows the in-process shim removes the toast from the notification center after this time; unset keeps it until the user clears it (default: unset)",
  }),
}).annotate({ description: "Attention notification and sound settings" })

const PromptSize = Schema.Int.check(Schema.isGreaterThan(0))
export const Prompt = Schema.Struct({
  max_height: Schema.optional(PromptSize).annotate({ description: "Prompt textarea max height" }),
  max_width: Schema.optional(Schema.Union([PromptSize, Schema.Literal("auto")])).annotate({
    description: "Home prompt max width: a positive integer for a fixed cap, or 'auto' to scale with terminal width",
  }),
}).annotate({ description: "Prompt size settings" })

export const Info = Schema.Struct({
  $schema: Schema.optional(Schema.String),
  theme: Schema.optional(Schema.String),
  keybinds: Schema.optional(TuiKeybind.KeybindOverrides),
  plugin: Schema.optional(Schema.Array(PluginSpec)),
  plugin_enabled: Schema.optional(Schema.Record(Schema.String, Schema.Boolean)),
  leader_timeout: Schema.optional(LeaderTimeout),
  interrupt_timeout: Schema.optional(InterruptTimeout),
  attention: Schema.optional(Attention),
  prompt: Schema.optional(Prompt),
  scroll_speed: Schema.optional(ScrollSpeed).annotate({ description: "TUI scroll speed" }),
  scroll_acceleration: Schema.optional(ScrollAcceleration),
  diff_style: Schema.optional(DiffStyle),
  mouse: Schema.optional(Schema.Boolean).annotate({ description: "Enable or disable mouse capture (default: true)" }),
})
export type Info = Schema.Schema.Type<typeof Info>

export type Resolved = Omit<Info, "attention" | "keybinds" | "leader_timeout" | "interrupt_timeout" | "mouse"> & {
  attention: {
    enabled: boolean
    notifications: boolean
    suppress_when_focused: boolean
    sound: boolean
    volume: number
    sounds: AttentionSoundPaths
    hero: AttentionSoundPaths
    scenario: AttentionScenarioMap
    notification_system: NotificationSystem | undefined
    timeout: number | undefined
  }
  keybinds: TuiKeybind.BindingLookupView
  leader_timeout: number
  interrupt_timeout: number
  mouse: boolean
}

export const ResolveOptions = Schema.Struct({
  terminalSuspend: Schema.Boolean,
})
export type ResolveOptions = Schema.Schema.Type<typeof ResolveOptions>

export function resolve(input: Info, options: ResolveOptions): Resolved {
  return {
    ...input,
    attention: resolveAttention(input.attention),
    keybinds: createBindingLookup(TuiKeybind.toBindingConfig(TuiKeybind.parse(resolveKeybinds(input.keybinds, options))), {
      commandMap: TuiKeybind.CommandMap,
      bindingDefaults: TuiKeybind.bindingDefaults(),
    }),
    leader_timeout: input.leader_timeout ?? LeaderTimeoutDefault,
    interrupt_timeout: input.interrupt_timeout ?? InterruptTimeoutDefault,
    mouse: input.mouse ?? true,
  }
}

function resolveAttention(input: Info["attention"]): Resolved["attention"] {
  const defined = input ?? {}
  return {
    enabled: defined.enabled ?? true,
    notifications: defined.notifications ?? false,
    suppress_when_focused: defined.suppress_when_focused ?? true,
    sound: defined.sound ?? true,
    volume: defined.volume ?? 0.4,
    sounds: defined.sounds ?? {},
    hero: defined.hero ?? {},
    scenario: defined.scenario ?? {},
    notification_system: defined.notification_system,
    timeout: defined.timeout,
  }
}

function resolveKeybinds(input: Info["keybinds"], options: ResolveOptions): TuiKeybind.KeybindOverrides {
  const keybinds: TuiKeybind.KeybindOverrides = { ...input }
  if (options.terminalSuspend) return keybinds
  keybinds.terminal_suspend = "none"
  if (keybinds.input_undo !== undefined) return keybinds
  keybinds.input_undo = defaultInputUndo()
  return keybinds
}

function defaultInputUndo(): string {
  const inputUndo = TuiKeybind.defaultValue("input_undo")
  const parts = typeof inputUndo === "string" ? inputUndo.split(",") : []
  return ["ctrl+z", ...parts].filter((value, index, values) => values.indexOf(value) === index).join(",")
}

const ConfigContext = createContext<Resolved>()

export function TuiConfigProvider(props: { config: Resolved; children: JSX.Element }) {
  return <ConfigContext.Provider value={props.config}>{props.children}</ConfigContext.Provider>
}

export function useTuiConfig() {
  const value = useContext(ConfigContext)
  if (!value) throw new Error("TuiConfigProvider is missing")
  return value
}
