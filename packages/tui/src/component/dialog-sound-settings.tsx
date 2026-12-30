import { DialogSelect } from "../ui/dialog-select"
import { useDialog } from "../ui/dialog"
import { useI18n } from "../i18n"
import { useKV } from "../context/kv"
import { useTuiConfig } from "../config"
import type { TuiAttention } from "@opencode-ai/plugin/tui"
import { DialogVolumeSelect } from "./dialog-volume"
import { DialogSoundCustomize } from "./dialog-sound-customize"

type SoundSettingValue =
  | "toggle_attention"
  | "toggle_notifications"
  | "toggle_suppress_when_focused"
  | "toggle_sound"
  | "volume"
  | "customize"

type SoundSettingsState = {
  attention: boolean
  notifications: boolean
  suppressWhenFocused: boolean
  sound: boolean
}

type SoundSettingsActions = {
  toggle(key: string, next: boolean): void
  openVolume(): void
  openCustomize(): void
}

type Translate = ReturnType<typeof useI18n>["t"]

export function DialogSoundSettings(props: { soundboard: TuiAttention["soundboard"] }) {
  const { t } = useI18n()
  const dialog = useDialog()
  const kv = useKV()
  const config = useTuiConfig()

  const state: SoundSettingsState = {
    notifications: kv.get("attention_notifications_enabled", config.attention.notifications),
    suppressWhenFocused: kv.get("attention_suppress_when_focused", config.attention.suppress_when_focused),
    sound: kv.get("attention_sound_enabled", config.attention.sound),
    attention: kv.get("attention_enabled", config.attention.enabled),
  }
  const backToSelf = () => dialog.replace(() => <DialogSoundSettings soundboard={props.soundboard} />)
  const actions: SoundSettingsActions = {
    toggle(key, next) {
      kv.set(key, next)
      backToSelf()
    },
    openVolume: () => dialog.replace(() => <DialogVolumeSelect onBack={backToSelf} />),
    openCustomize: () =>
      dialog.replace(() => <DialogSoundCustomize soundboard={props.soundboard} onBack={backToSelf} />),
  }

  return (
    <DialogSelect
      title={t("dialog.dialog_title_sound_settings")}
      options={soundSettingsOptions(t, state)}
      onSelect={(opt) => selectSoundSetting(opt.value, state, actions)}
      skipFilter
    />
  )
}

export function soundSettingsOptions(t: Translate, state: SoundSettingsState) {
  return [
    {
      title: state.attention ? t("command.disable_attention_all") : t("command.enable_attention_all"),
      value: "toggle_attention" as const,
      category: t("category.general"),
    },
    {
      title: state.notifications ? t("command.disable_notifications") : t("command.enable_notifications"),
      value: "toggle_notifications" as const,
      category: t("category.notifications"),
    },
    {
      title: state.suppressWhenFocused
        ? t("command.notify_when_focused")
        : t("command.suppress_when_focused"),
      value: "toggle_suppress_when_focused" as const,
      category: t("category.notifications"),
    },
    {
      title: state.sound ? t("command.disable_notification_sounds") : t("command.enable_notification_sounds"),
      value: "toggle_sound" as const,
      category: t("category.sound"),
    },
    {
      title: t("command.set_notification_volume"),
      value: "volume" as const,
      category: t("category.sound"),
    },
    {
      title: t("command.customize_sounds"),
      value: "customize" as const,
      category: t("category.sound"),
    },
  ]
}

function selectSoundSetting(value: SoundSettingValue, state: SoundSettingsState, actions: SoundSettingsActions) {
  if (value === "volume") return actions.openVolume()
  if (value === "customize") return actions.openCustomize()
  if (value === "toggle_attention") return actions.toggle("attention_enabled", !state.attention)
  if (value === "toggle_notifications") return actions.toggle("attention_notifications_enabled", !state.notifications)
  if (value === "toggle_suppress_when_focused") {
    return actions.toggle("attention_suppress_when_focused", !state.suppressWhenFocused)
  }
  return actions.toggle("attention_sound_enabled", !state.sound)
}
