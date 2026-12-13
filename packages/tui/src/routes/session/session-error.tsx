import type { BoxRenderable } from "@opentui/core"
import type { AssistantMessage } from "@opencode-ai/sdk/v2"
import { turnRecoveryFailure } from "@opencode-ai/ui/session-error-message"
import { createMemo, Show } from "solid-js"
import { useTheme } from "../../context/theme"
import { useI18n } from "../../i18n"
import { getDevEcoExtensions } from "../../deveco-extensions"
import { ASYNC_PROMPT_FAILURE_KEY, creditExhaustion, isAsyncPromptFailure } from "../../util/session-error"
import { SplitBorder } from "../../ui/border"

export function SessionError(props: {
  error: AssistantMessage["error"]
  providerID: string
  onCreate: (element: BoxRenderable) => void
}) {
  const theme = useTheme().theme
  const i18n = useI18n()
  const text = createMemo(() => {
    const message = props.error?.data.message
    // The admission failure's message is the backend English fallback; localize by ref.
    if (isAsyncPromptFailure(props.error)) return i18n.t(ASYNC_PROMPT_FAILURE_KEY)
    // Credit failures are detected in one place shared with the global toast and
    // the OS notification, so the three channels cannot disagree about them.
    const credit = creditExhaustion({
      error: props.error,
      providerID: props.providerID,
      extensions: getDevEcoExtensions(),
    })
    if (credit) return credit.cloudMessage ?? i18n.t("session.error_credit_exhausted")
    const failure = turnRecoveryFailure(props.error)
    if (!failure) return message
    const suffix = failure.retried ? "_after_recovery" : ""
    return i18n.t(`session.error_${failure.cause}${suffix}`)
  })
  return (
    <Show when={props.error && props.error.name !== "MessageAbortedError"}>
      <box
        ref={props.onCreate}
        border={["left"]}
        paddingTop={1}
        paddingBottom={1}
        paddingLeft={2}
        marginTop={1}
        backgroundColor={theme.backgroundPanel}
        customBorderChars={SplitBorder.customBorderChars}
        borderColor={theme.error}
      >
        <text fg={theme.textMuted}>{text()}</text>
      </box>
    </Show>
  )
}
