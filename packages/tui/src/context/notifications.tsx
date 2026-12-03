import { createEffect, createMemo, createSignal, onCleanup } from "solid-js"
import { createNotificationService, type NotificationState } from "../notifications/service"
import { createSimpleContext } from "./helper"
import { useTuiPaths } from "./runtime"
import { currentLanguage, onLanguageChange } from "../i18n"

export const { use: useNotifications, provider: NotificationsProvider } = createSimpleContext({
  name: "Notifications",
  init: () => {
    const paths = useTuiPaths()
    const [language, setLanguage] = createSignal(currentLanguage())
    onCleanup(onLanguageChange(setLanguage))
    const emptyState: NotificationState = {
      items: [],
      promptVersion: 0,
    }
    const [state, setState] = createSignal(emptyState)
    const [agreementAccepted, setAgreementAccepted] = createSignal(false)
    let service: ReturnType<typeof createNotificationService> | undefined
    const items = createMemo(() => state().items)
    const unread = createMemo(() => items().filter((item) => !item.read).length)

    createEffect(() => {
      setState(emptyState)
      if (!agreementAccepted()) {
        return
      }
      const active = createNotificationService({
        stateDir: paths.state,
        language: currentLanguage(),
        onChange: setState,
      })
      service = active
      onCleanup(() => {
        active.stop()
        service = undefined
      })
      void active
        .start()
        .catch(() => undefined)
        .then(() => active.refresh())
    })

    createEffect(() => {
      const lang = language()
      service?.setLanguage(lang)
    })

    return {
      agreementAccepted,
      setAgreement(agreement?: { accepted: boolean; upload?: { state: string } }) {
        const status = agreement?.upload?.state
        setAgreementAccepted(
          agreement?.accepted === true && (status === "local" || status === "pending" || status === "uploaded"),
        )
      },
      items,
      unread,
      get promptVersion() {
        return state().promptVersion
      },
      ackPrompt: (version: number) => service?.ackPrompt(version),
      markRead: async (notificationId: string) => service?.markRead(notificationId),
    }
  },
})
