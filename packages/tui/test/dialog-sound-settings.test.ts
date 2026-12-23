import { expect, test } from "bun:test"
import { soundSettingsOptions } from "../src/component/dialog-sound-settings"

test("groups desktop notification and sound controls", () => {
  const t = ((key: string) => key) as unknown as Parameters<typeof soundSettingsOptions>[0]
  const options = soundSettingsOptions(t, {
    attention: true,
    notifications: true,
    suppressWhenFocused: false,
    sound: true,
  })

  expect(options.map((option) => [option.value, option.category])).toEqual([
    // The global switch governs both channels, so it gets its own group above
    // the two categories instead of an unlabeled header.
    ["toggle_attention", "category.general"],
    ["toggle_notifications", "category.notifications"],
    ["toggle_suppress_when_focused", "category.notifications"],
    ["toggle_sound", "category.sound"],
    ["volume", "category.sound"],
    ["customize", "category.sound"],
  ])
})
