/** @jsxImportSource @opentui/solid */
import { createDefaultOpenTuiKeymap } from "@opentui/keymap/opentui"
import { testRender, useRenderer } from "@opentui/solid"
import { expect, test } from "bun:test"
import path from "node:path"
import { onCleanup, onMount } from "solid-js"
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

async function loadDialogModules() {
  return Promise.all([
    import("../src/ui/dialog"),
    import("../src/ui/dialog-alert"),
    import("../src/i18n"),
    import("../src/context/kv"),
    import("../src/context/theme"),
    import("../src/config"),
    import("../src/ui/toast"),
    import("../src/keymap"),
  ])
}

type DialogModules = Awaited<ReturnType<typeof loadDialogModules>>

function AlertTrigger(props: {
  useDialog: DialogModules[0]["useDialog"]
  showAlert: DialogModules[1]["DialogAlert"]
}) {
  const dialog = props.useDialog()
  onMount(() => {
    setTimeout(() => {
      void props.showAlert.show(dialog, "Alert title", "Alert body")
    }, 30)
  })
  return null
}

function DialogHarness(props: { root: string; modules: DialogModules }) {
  const [
    { DialogProvider, useDialog },
    { DialogAlert },
    { I18nProvider },
    { KVProvider },
    { ThemeProvider },
    { TuiConfigProvider },
    { ToastProvider },
    { OpencodeKeymapProvider, registerOpencodeKeymap },
  ] = props.modules

  const renderer = useRenderer()
  const keymap = createDefaultOpenTuiKeymap(renderer)
  const config = createTuiResolvedConfig()
  onCleanup(registerOpencodeKeymap(keymap, renderer, config))
  return (
    <TestTuiContexts
      directory={props.root}
      paths={{ home: props.root, state: path.join(props.root, "state"), worktree: props.root }}
    >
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
                    <AlertTrigger useDialog={useDialog} showAlert={DialogAlert} />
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

async function mountDialogOverCjk(root: string) {
  await Bun.write(path.join(root, "state", "kv.json"), "{}")
  const modules = await loadDialogModules()
  return testRender(() => <DialogHarness root={root} modules={modules} />, { width: 100, height: 30, kittyKeyboard: true })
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
