import { createEffect, createMemo, createSignal, onCleanup } from "solid-js"
import { createAnnouncementService, type AnnouncementState } from "../announcements/service"
import { createSimpleContext } from "./helper"
import { useTuiPaths } from "./runtime"
import { currentLanguage, onLanguageChange } from "../i18n"

export const { use: useAnnouncements, provider: AnnouncementsProvider } = createSimpleContext({
  name: "Announcements",
  init: () => {
    const paths = useTuiPaths()
    const [language, setLanguage] = createSignal(currentLanguage())
    onCleanup(onLanguageChange(setLanguage))
    const emptyState: AnnouncementState = {
      items: [],
      promptVersion: 0,
    }
    const [state, setState] = createSignal(emptyState)
    const [agreementAccepted, setAgreementAccepted] = createSignal(false)
    let service: ReturnType<typeof createAnnouncementService> | undefined
    const items = createMemo(() => state().items)
    const unread = createMemo(() => items().filter((item) => !item.read).length)

    createEffect(() => {
      setState(emptyState)
      if (!agreementAccepted()) {
        return
      }
      const active = createAnnouncementService({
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
      markRead: async (announcementId: string) => service?.markRead(announcementId),
    }
  },
})
