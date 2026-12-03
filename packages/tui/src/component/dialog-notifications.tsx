import { MouseButton, RGBA, TextAttributes, TextRenderable, type MouseEvent } from "@opentui/core"
import { useTerminalDimensions } from "@opentui/solid"
import { createMemo, For, onMount, type JSX } from "solid-js"
import { NotificationBrowser } from "../notifications/browser"
import { notificationBody } from "../notifications/html"
import type { Notification } from "../notifications/model"
import { useNotifications } from "../context/notifications"
import { useTheme } from "../context/theme"
import { useI18n } from "../i18n"
import { useBindings } from "../keymap"
import { useDialog } from "../ui/dialog"
import { DialogSelect } from "../ui/dialog-select"
import { useToast } from "../ui/toast"

const notificationLinkBlue = { dark: RGBA.fromHex("#60a5fa"), light: RGBA.fromHex("#1d4ed8") }

export function DialogNotifications(props: {
  current?: string
  openSingleUnread?: boolean
  replace: (render: () => JSX.Element) => void
}) {
  const { t } = useI18n()
  const { theme } = useTheme()
  const dialog = useDialog()
  const notifications = useNotifications()
  if (props.openSingleUnread && notifications.unread() === 1) {
    const item = notifications.items().find((item) => !item.read)
    if (item) return <NotificationDetail item={item} replace={props.replace} />
  }

  onMount(() => dialog.setSize("medium"))

  const options = createMemo(() =>
    notifications.items().map((item) => ({
      title: `${item.read ? "○" : "●"} ${item.title}`,
      description: new Date(item.publishTime).toLocaleString(),
      value: item.notificationId,
    })),
  )
  const current = createMemo(() => {
    if (props.current !== undefined) return props.current
    const unread = notifications.items().find((item) => !item.read)
    return unread && unread.notificationId
  })

  return (
    <DialogSelect
      title={`${t("dialog.notifications_title")} (${t("dialog.notifications_unread", { count: notifications.unread() })})`}
      options={options()}
      current={current()}
      preserveSelection
      showCurrentMarker={false}
      renderFilter={false}
      emptyView={
        <box paddingLeft={4} paddingRight={4}>
          <text fg={theme.textMuted}>{t("dialog.notifications_empty")}</text>
        </box>
      }
      onSelect={(option) => {
        const item = notifications.items().find((item) => item.notificationId === option.value)
        if (!item) return
        props.replace(() => <NotificationDetail item={item} replace={props.replace} />)
      }}
      footerHints={[{ title: "Enter", label: t("dialog.action_select") }]}
    />
  )
}

function NotificationDetail(props: { item: Notification; replace: (render: () => JSX.Element) => void }) {
  const { t } = useI18n()
  const { theme, mode } = useTheme()
  const dialog = useDialog()
  const toast = useToast()
  const notifications = useNotifications()
  const dimensions = useTerminalDimensions()
  const body = createMemo(() => notificationBody(props.item.content, theme.markdownCode))
  const notificationId = props.item.notificationId
  const back = () => props.replace(() => <DialogNotifications current={notificationId} replace={props.replace} />)
  let pressedLink: string | undefined

  function linkAt(event: MouseEvent) {
    if (!(event.target instanceof TextRenderable) || !body().some((chunk) => chunk.href)) return
    const column = event.x - event.target.x
    const row = event.y - event.target.y
    const line = event.target.lineInfo
    if (line.lineStartCols[row] === undefined || column < 0 || column >= line.lineWidthCols[row]) return

    // Convert the visual row to a display-column offset in the original chunks.
    const offset = line.lineStartCols[row] + column
    let end = 0
    for (const chunk of body()) {
      // OpenTUI counts newlines as one column and tabs as two columns in these offsets.
      end += Bun.stringWidth(chunk.text.replaceAll("\n", " ").replaceAll("\t", "  "))
      if (offset < end) return chunk.href
    }
  }

  function openLink(event: MouseEvent) {
    const href = pressedLink
    pressedLink = undefined
    if (event.button !== MouseButton.LEFT || !href || href !== linkAt(event)) return
    void NotificationBrowser.open(href)
      .catch(() => false)
      .then((opened) => {
        if (!opened) toast.show({ message: t("dialog.notifications_link_failed"), variant: "error" })
      })
  }

  onMount(() => {
    dialog.setSize("xlarge")
    void notifications
      .markRead(notificationId)
      .catch(() => toast.show({ message: t("dialog.notifications_read_failed"), variant: "error" }))
  })

  useBindings(() => ({
    bindings: [{ key: "left", desc: t("dialog.action_back"), group: t("category.dialog"), cmd: back }],
  }))

  return (
    <box
      gap={1}
      paddingTop={1}
      paddingBottom={1}
      maxHeight={Math.max(1, Math.floor((3 * dimensions().height) / 4) - 2)}
    >
      <box paddingLeft={3} paddingRight={3} flexShrink={0}>
        <box flexDirection="row" justifyContent="space-between">
          <text fg={theme.text} attributes={TextAttributes.BOLD} flexShrink={1}>
            {props.item.title}
          </text>
          <text fg={theme.textMuted} onMouseUp={() => dialog.clear()}>
            {t("dialog.esc")}
          </text>
        </box>
        <text fg={theme.textMuted}>{new Date(props.item.publishTime).toLocaleString()}</text>
      </box>
      <scrollbox
        flexShrink={1}
        minHeight={0}
        paddingLeft={3}
        paddingRight={3}
        scrollbarOptions={{ visible: false }}
      >
        <text
          fg={theme.text}
          onMouseDown={(event) => {
            pressedLink = event.button === MouseButton.LEFT ? linkAt(event) : undefined
          }}
          onMouseDrag={() => {
            pressedLink = undefined
          }}
          onMouseUp={openLink}
        >
          <For each={body()}>
            {(chunk) => {
              const attributes = chunk.attributes ?? TextAttributes.NONE
              const style = () => ({
                fg: chunk.href ? notificationLinkBlue[mode()] : chunk.fg,
                bold: (attributes & TextAttributes.BOLD) !== 0,
                italic: (attributes & TextAttributes.ITALIC) !== 0,
                underline: (attributes & TextAttributes.UNDERLINE) !== 0,
              })
              return chunk.href ? (
                <a href={chunk.href} style={style()}>
                  {chunk.text}
                </a>
              ) : (
                <span style={style()}>{chunk.text}</span>
              )
            }}
          </For>
        </text>
      </scrollbox>
      <box paddingLeft={3} paddingRight={3} flexShrink={0} flexDirection="row" gap={3}>
        <text fg={theme.textMuted} onMouseUp={back}>
          ← {t("dialog.action_back")}
        </text>
      </box>
    </box>
  )
}
