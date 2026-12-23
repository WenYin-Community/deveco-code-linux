import { createTuiNotifier } from "../src/notify"

// Adapter probe: goes through createTuiNotifier instead of calling the DLL
// directly, so it exercises the real XML builder, shim lifecycle and dispatch.
const notifier = createTuiNotifier(
  {
    attention: {
      enabled: true,
      notifications: true,
      suppress_when_focused: false,
      sound: false,
      volume: 0,
      sounds: {},
      hero: {},
      scenario: {},
      notification_system: undefined,
      timeout: undefined,
    },
  } as never,
  {
    platform: () => "win32",
    onToastActivated: (activation) => {
      console.log("[activated]", JSON.stringify(activation))
      notifier.dispose?.()
      process.exit(0)
    },
  },
)

void notifier.notify("请选择允许或拒绝，或点击通知打开会话", {
  title: "TUI Adapter Probe",
  event: "permission",
  sessionId: "ses_tui_probe",
  requestId: "probe-" + Date.now(),
  choices: [
    { id: "once", label: "允许" },
    { id: "reject", label: "拒绝", reject: true },
  ],
})

setTimeout(() => {
  console.log("[probe] timeout")
  notifier.dispose?.()
  process.exit(1)
}, 300_000)
