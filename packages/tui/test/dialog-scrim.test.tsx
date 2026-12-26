/** @jsxImportSource @opentui/solid */
import { createDefaultOpenTuiKeymap } from "@opentui/keymap/opentui"
import { testRender, useRenderer } from "@opentui/solid"
import { expect, test } from "bun:test"
import path from "node:path"
import { createSignal, onCleanup, onMount } from "solid-js"
import { tmpdir } from "./fixture/fixture"
import { TestTuiContexts } from "./fixture/tui-environment"
import { createTuiResolvedConfig } from "./fixture/tui-runtime"

async function wait(fn: () => boolean) {
  const start = Date.now()
  while (!fn()) {
    if (Date.now() - start > 2000) throw new Error("timed out waiting for dialog content")
    await Bun.sleep(10)
  }
}

async function mountDialogOverCjk(root: string) {
  await Bun.write(path.join(root, "state", "kv.json"), "{}")
  const [
    { DialogProvider, useDialog },
    { DialogAlert },
    { I18nProvider },
    { KVProvider },
    { ThemeProvider },
    { TuiConfigProvider },
    { ToastProvider },
    { OpencodeKeymapProvider, registerOpencodeKeymap },
  ] = await Promise.all([
    import("../src/ui/dialog"),
    import("../src/ui/dialog-alert"),
    import("../src/i18n"),
    import("../src/context/kv"),
    import("../src/context/theme"),
    import("../src/config"),
    import("../src/ui/toast"),
    import("../src/keymap"),
  ])

  function OpenAlert() {
    const dialog = useDialog()
    const [open, setOpen] = createSignal(false)
    onMount(() => {
      setTimeout(() => {
        setOpen(true)
        void DialogAlert.show(dialog, "Alert title", "Alert body")
      }, 30)
    })
    return null
  }

  function Harness() {
    const renderer = useRenderer()
    const keymap = createDefaultOpenTuiKeymap(renderer)
    const config = createTuiResolvedConfig()
    onCleanup(registerOpencodeKeymap(keymap, renderer, config))
    return (
      <TestTuiContexts directory={root} paths={{ home: root, state: path.join(root, "state"), worktree: root }}>
        <OpencodeKeymapProvider keymap={keymap}>
          <TuiConfigProvider config={config}>
            <KVProvider>
              <I18nProvider>
                <ThemeProvider mode="dark">
                  <ToastProvider>
                    <DialogProvider>
                      <box flexDirection="column" width="100%" height="100%">
                        <text fg="#ffffff">你好世界 hello</text>
                        <text fg="#ffffff">second 中文 line</text>
                      </box>
                      <OpenAlert />
                    </DialogProvider>
                  </ToastProvider>
                </ThemeProvider>
              </I18nProvider>
            </KVProvider>
          </TuiConfigProvider>
        </OpencodeKeymapProvider>
      </TestTuiContexts>
    )
  }

  return testRender(() => <Harness />, { width: 100, height: 30, kittyKeyboard: true })
}

test("dialog backdrop keeps CJK text behind the overlay", async () => {
  await using tmp = await tmpdir()
  const app = await mountDialogOverCjk(tmp.path)
  try {
    await wait(() => app.captureCharFrame().includes("Alert title"))
    const frame = app.captureCharFrame()
    expect(frame).toContain("Alert body")
    expect(frame).toContain("你好世界")
    expect(frame).toContain("中文")
  } finally {
    app.renderer.destroy()
  }
})
