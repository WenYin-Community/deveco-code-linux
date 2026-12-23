import { render, TimeToFirstDraw, useRenderer, useTerminalDimensions } from "@opentui/solid"
import { createDefaultOpenTuiKeymap } from "@opentui/keymap/opentui"
import { Deferred, Effect } from "effect"
import { Global } from "@opencode-ai/core/global"
import { Flag } from "@opencode-ai/core/flag/flag"
import { InstallationVersion } from "@opencode-ai/core/installation/version"
import { ClipboardProvider, useClipboard } from "./context/clipboard"
import { ExitProvider, useExit } from "./context/exit"
import { EpilogueProvider } from "./context/epilogue"
import * as Selection from "./util/selection"
import { createCliRenderer, MouseButton, type CliRenderer } from "@opentui/core"
import "./util/fix-mouse-events"
import { RouteProvider, useRoute } from "./context/route"
import {
  type JSX,
  type ParentProps,
  Switch,
  Match,
  createEffect,
  createMemo,
  ErrorBoundary,
  createSignal,
  onMount,
  onCleanup,
  batch,
  Show,
  on,
} from "solid-js"
import { TuiPathsProvider, TuiStartupProvider, TuiTerminalEnvironmentProvider, useTuiStartup } from "./context/runtime"
import { DialogProvider, useDialog } from "./ui/dialog"
import { DialogProvider as DialogProviderList } from "./component/dialog-provider"
import { DialogAuth } from "./component/dialog-auth"
import { ErrorComponent } from "./component/error-component"
import { PluginRouteMissing } from "./component/plugin-route-missing"
import { ProjectProvider, useProject } from "./context/project"
import { EditorContextProvider } from "./context/editor"
import { BtwProvider } from "./context/btw"
import { useEvent } from "./context/event"
import { createClientCommandReporter, SDKProvider, useSDK } from "./context/sdk"
import { StartupLoading } from "./component/startup-loading"
import { SyncProvider, useSync } from "./context/sync"
import { DataProvider } from "./context/data"
import { LocalProvider, useLocal } from "./context/local"
import { DialogModel } from "./component/dialog-model"
import { useConnected } from "./component/use-connected"
import { DialogMcp } from "./component/dialog-mcp"
import { showMemory } from "./component/dialog-memory"
import { DialogStatus } from "./component/dialog-status"
import { DialogUsage } from "./component/dialog-usage"
import { DialogThemeList } from "./component/dialog-theme-list"
import { DialogLanguage } from "./component/dialog-language"
import { DialogSandbox } from "./component/dialog-sandbox"
import { DEVECO_FEEDBACK_URL, DEVECO_README_URL } from "./deveco-links"
import { DialogHelp } from "./ui/dialog-help"
import { planToastActivation, type ToastIntent } from "./toast-activation"
import { DialogAgent } from "./component/dialog-agent"
import { DialogSessionList } from "./component/dialog-session-list"
import { DialogWorkspaceList } from "./component/dialog-workspace-list"
import { DialogConsoleOrg } from "./component/dialog-console-org"
import { ThemeProvider, useTheme } from "./context/theme"
import { Home } from "./routes/home"
import { Session } from "./routes/session"
import { PromptHistoryProvider } from "./component/prompt/history"
import { FrecencyProvider } from "./component/prompt/frecency"
import { PromptStashProvider } from "./component/prompt/stash"
import { DialogAlert } from "./ui/dialog-alert"
import { ToastProvider, useToast } from "./ui/toast"
import { isDefaultTitle } from "./util/session"
import { KVProvider, useKV } from "./context/kv"
import { NotificationsProvider, useNotifications } from "./context/notifications"
import { I18nProvider, useI18n } from "./i18n"
import * as Model from "./util/model"
import { ArgsProvider, useArgs, type Args } from "./context/args"
import { PermissionProvider } from "./context/permission"
import open from "open"
import { PromptRefProvider, usePromptRef } from "./context/prompt"
import { TuiConfigProvider, useTuiConfig, type TuiConfig } from "./config"
import { createTuiApiAdapters } from "./plugin/adapters"
import { createTuiApi } from "./plugin/api"
import { createPluginRuntime, PluginRuntimeProvider, usePluginRuntime, type TuiPluginHost } from "./plugin/runtime"
import { CommandPaletteDialog } from "./component/command-palette"
import {
  COMMAND_PALETTE_COMMAND,
  DEVECO_BASE_MODE,
  dispatchExternalCommand,
  LOCAL_COMMAND_SESSION_ID_DATA_KEY,
  OpencodeKeymapProvider,
  registerLocalCommandReporting,
  registerOpencodeKeymap,
  stringifyKeyStroke,
  useBindings,
  useOpencodeKeymap,
} from "./keymap"
import { getDevEcoExtensions } from "./deveco-extensions"

import type { EventSource } from "./context/sdk"
import { DialogVariant } from "./component/dialog-variant"
import { DialogTokenUsage } from "./component/dialog-token-usage"
import { createTuiAttention, attentionNotificationsEnabled, createFailureHintGate } from "./attention"
import { createFocusLog } from "./focus-log"
import { raiseTerminalWindow } from "./focus"
import { ensureAumidRegistration } from "./aumid"
import * as TuiAudio from "./audio"
import { DialogSoundSettings } from "./component/dialog-sound-settings"
import { win32DisableProcessedInput, win32FlushInputBuffer } from "./terminal-win32"
import { destroyRenderer } from "./util/renderer"
import { cliErrorMessage, errorFormat, staleToastError } from "./util/error"
import {
  ASYNC_PROMPT_FAILURE_KEY,
  decideSessionError,
  isInternalSessionError,
  sessionErrorMessage,
} from "./util/session-error"
import { createDoubleClickDetector } from "./util/double-click"
import { selectWordAt } from "./util/word-select"

const appGlobalBindingCommands = [
  "session.list",
  "session.new",
  "session.quick_switch.1",
  "session.quick_switch.2",
  "session.quick_switch.3",
  "session.quick_switch.4",
  "session.quick_switch.5",
  "session.quick_switch.6",
  "session.quick_switch.7",
  "session.quick_switch.8",
  "session.quick_switch.9",
] as const

const appBindingCommands = [
  "command.palette.show",
  "model.list",
  "model.cycle_recent",
  "model.cycle_recent_reverse",
  "model.cycle_favorite",
  "model.cycle_favorite_reverse",
  "agent.list",
  "mcp.list",
  "agent.cycle",
  "agent.cycle.reverse",
  "variant.cycle",
  "variant.list",
  "provider.connect",
  "provider.auth",
  "console.org.switch",
  "opencode.status",
  "theme.switch",
  "theme.switch_mode",
  "theme.mode.lock",
  "language.switch",
  "help.open",
  "docs.open",
  "workspace.list",
  "app.debug",
  "app.console",
  "app.heap_snapshot",
  "terminal.suspend",
  "terminal.title.toggle",
  "app.toggle.animations",
  "app.toggle.file_context",
  "app.toggle.paste_summary",
  "app.toggle.session_directory_filter",
] as const

export type TuiInput = {
  url: string
  args: Args
  config: TuiConfig.Resolved
  onSnapshot?: () => Promise<string[]>
  directory?: string
  fetch?: typeof fetch
  headers?: RequestInit["headers"]
  events?: EventSource
  pluginHost: TuiPluginHost
}

export const run = Effect.fn("Tui.run")(function* (input: TuiInput) {
  const global = yield* Global.Service
  const exit = { epilogue: undefined as string | undefined, reason: undefined as unknown }
  const result = yield* Effect.scoped(
    Effect.gen(function* () {
      const renderer = yield* Effect.acquireRelease(
        Effect.tryPromise(() =>
          createCliRenderer({
            externalOutputMode: "passthrough",
            targetFps: 60,
            gatherStats: false,
            exitOnCtrlC: false,
            useKittyKeyboard: {},
            autoFocus: false,
            openConsoleOnError: false,
            useMouse: !Flag.DEVECO_DISABLE_MOUSE && input.config.mouse,
            consoleOptions: {
              keyBindings: [{ name: "y", ctrl: true, action: "copy-selection" }],
            },
          }),
        ),
        (renderer) =>
          Effect.sync(() => {
            destroyRenderer(renderer)
          }),
      )
      win32DisableProcessedInput()
      const keymap = createDefaultOpenTuiKeymap(renderer)
      // Local slash commands execute inside the TUI, so the client reports them; this must be
      // registered before any command layer so every palette command is wrapped.
      registerLocalCommandReporting(keymap, createClientCommandReporter(input))
      yield* Effect.acquireRelease(
        Effect.sync(() => registerOpencodeKeymap(keymap, renderer, input.config)),
        (unregister) => Effect.sync(unregister),
      )
      yield* Effect.addFinalizer(() =>
        Effect.promise(async () => {
          try {
            await input.pluginHost.dispose()
          } catch (error) {
            console.error("Failed to dispose TUI plugins", error)
          }
        }),
      )
      yield* Effect.addFinalizer(() => Effect.sync(TuiAudio.dispose))
      const shutdown = yield* Deferred.make<unknown>()
      const onSighup = () => destroyRenderer(renderer)
      yield* Effect.acquireRelease(
        Effect.sync(() => process.on("SIGHUP", onSighup)),
        () => Effect.sync(() => process.off("SIGHUP", onSighup)),
      )
      renderer.once("destroy", () => Deferred.doneUnsafe(shutdown, Effect.void))
      const pluginRuntime = createPluginRuntime()

      yield* Effect.tryPromise(async () => {
        // Prewarm palette before ThemeProvider mounts so `system` theme avoids a first-paint fallback flash.
        void renderer.getPalette({ size: 16 }).catch(() => undefined)
        const mode = (await renderer.waitForThemeMode(1000)) ?? "dark"
        if (renderer.isDestroyed) return

        await render(() => {
          return (
            <ExitProvider
              exit={(reason) => {
                if (renderer.isDestroyed) return
                exit.reason = reason
                destroyRenderer(renderer)
              }}
            >
              <EpilogueProvider set={(value) => (exit.epilogue = value)}>
                <ErrorBoundary fallback={(error, reset) => <ErrorComponent error={error} reset={reset} mode={mode} />}>
                  <TuiPathsProvider
                    value={{
                      cwd: process.cwd(),
                      home: global.home,
                      state: global.state,
                      config: global.config,
                      data: global.data,
                      worktree: global.data + "/worktree",
                    }}
                  >
                    <TuiTerminalEnvironmentProvider
                      value={{
                        platform: process.platform,
                        multiplexer: process.env.TMUX ? "tmux" : process.env.STY ? "screen" : undefined,
                        displayServer: process.env.WAYLAND_DISPLAY
                          ? "wayland"
                          : process.env.DISPLAY
                            ? "x11"
                            : undefined,
                      }}
                    >
                      <TuiStartupProvider
                        value={{
                          initialRoute: process.env.DEVECO_ROUTE ? JSON.parse(process.env.DEVECO_ROUTE) : undefined,
                          skipInitialLoading: Boolean(process.env.DEVECO_FAST_BOOT),
                        }}
                      >
                        <ClipboardProvider>
                          <OpencodeKeymapProvider keymap={keymap}>
                            <ArgsProvider {...input.args}>
                              <KVProvider>
                                <I18nProvider>
                                  <ToastProvider>
                                    <RouteProvider
                                      initialRoute={
                                        // Don't use a "dummy" sessionID for --continue: it causes the
                                        // <Show keyed> to mount a Session with key="dummy", then immediately
                                        // destroy and re-mount it when the real sessionID arrives. This rapid
                                        // Yoga node remove→insert can race and trigger
                                        // "Child already has a owner, it must be removed first" in Yoga WASM.
                                        // Instead, start at home and let the sync/bootstrap navigate to the
                                        // correct session once data is loaded.
                                        undefined
                                      }
                                    >
                                      <TuiConfigProvider config={input.config}>
                                        <PluginRuntimeProvider value={pluginRuntime}>
                                          <SDKProvider
                                            url={input.url}
                                            directory={input.directory}
                                            fetch={input.fetch}
                                            headers={input.headers}
                                            events={input.events}
                                          >
                                            <PermissionProvider>
                                              <ProjectProvider>
                                                <SyncProvider>
                                                  <DataProvider>
                                                    <ThemeProvider mode={mode}>
                                                      <LocalProvider>
                                                        <PromptStashProvider>
                                                          <NotificationsProvider>
                                                            <DialogProvider>
                                                              <FrecencyProvider>
                                                                <PromptHistoryProvider>
                                                                  <PromptRefProvider>
                                                                    <EditorContextProvider>
                                                                      <BtwProvider>
                                                                        <App
                                                                          onSnapshot={input.onSnapshot}
                                                                          pluginHost={input.pluginHost}
                                                                        />
                                                                      </BtwProvider>
                                                                    </EditorContextProvider>
                                                                  </PromptRefProvider>
                                                                </PromptHistoryProvider>
                                                              </FrecencyProvider>
                                                            </DialogProvider>
                                                          </NotificationsProvider>
                                                        </PromptStashProvider>
                                                      </LocalProvider>
                                                    </ThemeProvider>
                                                  </DataProvider>
                                                </SyncProvider>
                                              </ProjectProvider>
                                            </PermissionProvider>
                                          </SDKProvider>
                                        </PluginRuntimeProvider>
                                      </TuiConfigProvider>
                                    </RouteProvider>
                                  </ToastProvider>
                                </I18nProvider>
                              </KVProvider>
                            </ArgsProvider>
                          </OpencodeKeymapProvider>
                        </ClipboardProvider>
                      </TuiStartupProvider>
                    </TuiTerminalEnvironmentProvider>
                  </TuiPathsProvider>
                </ErrorBoundary>
              </EpilogueProvider>
            </ExitProvider>
          )
        }, renderer)
      })
      yield* Deferred.await(shutdown)
      return { epilogue: exit.epilogue, reason: exit.reason }
    }),
  )
  yield* Effect.sync(() => {
    win32FlushInputBuffer()
    if (result.reason !== undefined)
      process.stderr.write((cliErrorMessage(result.reason) ?? errorFormat(result.reason)) + "\n")
    if (result.epilogue) process.stdout.write(result.epilogue + "\n")
  })
})

function App(props: { onSnapshot?: () => Promise<string[]>; pluginHost: TuiPluginHost }) {
  const startup = useTuiStartup()
  const tuiConfig = useTuiConfig()
  const route = useRoute()
  const dimensions = useTerminalDimensions()
  const renderer = useRenderer()
  const dialog = useDialog()
  const local = useLocal()
  const { t, lng } = useI18n()
  const kv = useKV()
  const notifications = useNotifications()
  const keymap = useOpencodeKeymap()
  const event = useEvent()
  const sdk = useSDK()
  const toast = useToast()
  const themeState = useTheme()
  const { theme, mode, setMode, locked, lock, unlock } = themeState
  const sync = useSync()
  const project = useProject()
  const exit = useExit()
  const promptRef = usePromptRef()
  const pluginRuntime = usePluginRuntime()
  // No explicit notifier: createTuiAttention builds one with the focus log as
  // its delivery sink, so `attention delivery` lines reach deveco.log.
  const focusLog = createFocusLog()
  // OS delivery failures are otherwise only visible in deveco.log. Surface an
  // actionable hint once per failure kind; a TUI toast is the only user-facing
  // channel available when the OS notifier is the thing that is broken.
  const shouldShowFailureHint = createFailureHintGate()
  const attention = createTuiAttention({
    renderer,
    config: tuiConfig,
    kv,
    focusLog,
    watchingSession: () => (route.data.type === "session" ? route.data.sessionID : undefined),
    onNotificationFailure: (failure) => {
      if (!shouldShowFailureHint(failure)) return
      const message =
        failure === "notifications-disabled" ? t("notify.notifications_disabled") : t("notify.toast_failed")
      toast.show({
        title: t("notify.toast_title"),
        message,
        variant: "warning",
        duration: 15_000,
      })
    },
    onToastActivated: (activation) => {
      const focus = raiseTerminalWindow()
      focusLog.diagnostic?.(
        `activate kind=${activation.kind} session=${activation.sessionId ?? "none"} raised=${
          focus ? focus.raised : "skipped"
        } reason=${focus?.reason ?? "not-implemented"}`,
      )
      const sessionID = activation.sessionId
      const plan = planToastActivation(activation, {
        session: sessionID ? sync.session.get(sessionID) : undefined,
        directory: sdk.directory,
        workspace: project.workspace.current(),
      })
      if (plan.kind === "ignore") return
      if (plan.kind === "navigate") {
        route.navigate({ type: "session", sessionID: plan.sessionID })
        return
      }
      answerFromToast(plan)
    },
  })
  const showActivationFailure = (label: string, error: unknown) => {
    // A stale toast (the request was already answered, or the session was
    // removed) is expected; only a real failure should claim the action could
    // not be completed. Never reuse the delivery-failure copy here: the toast
    // itself was delivered successfully.
    if (staleToastError(error)) {
      console.debug(`${label} (stale)`, { error })
      toast.show({
        title: t("notify.toast_stale_title"),
        message: t("notify.toast_stale"),
        variant: "info",
        duration: 5_000,
      })
      return
    }
    console.debug(label, { error })
    toast.show({
      title: t("notify.toast_title"),
      message: t("notify.toast_action_failed"),
      variant: "warning",
      duration: 10_000,
    })
  }
  const answerFromToast = (plan: Extract<ToastIntent, { kind: "answer" }>) => {
    void sdk.client.permission
      .reply(
        {
          reply: plan.optionId,
          requestID: plan.requestId,
          directory: plan.directory,
          workspace: plan.workspace,
        },
        { throwOnError: true },
      )
      .then(() => route.navigate({ type: "session", sessionID: plan.sessionID }))
      .catch((error) => {
        showActivationFailure("toast permission reply failed", error)
        // The permission was already resolved elsewhere; show the session it
        // belonged to instead of leaving the click with no effect.
        if (staleToastError(error) && sync.session.get(plan.sessionID)) {
          route.navigate({ type: "session", sessionID: plan.sessionID })
        }
      })
  }
  // Fire-and-forget: publish the AUMID whenever notifications are on, and never
  // let registry I/O delay the first frame. The effect also covers toggling
  // notifications on mid-session, so registration no longer waits for the next
  // launch. Rapid toggles share one in-flight registration.
  let registeringAumid = false
  createEffect(() => {
    if (!kv.ready) return
    if (!attentionNotificationsEnabled(kv, tuiConfig)) return
    if (registeringAumid) return
    registeringAumid = true
    void ensureAumidRegistration({ log: (detail) => focusLog.note?.(detail) })
      // Registration is best-effort and already swallows its own failures; this
      // guard keeps a future throw from becoming an unhandled rejection at
      // startup (or an unhandled one after a notification toggle).
      .catch(() => {})
      .finally(() => {
        registeringAumid = false
      })
  })
  const clipboard = useClipboard()

  const api = createTuiApi(
    createTuiApiAdapters({
      version: InstallationVersion,
      tuiConfig,
      dialog,
      keymap,
      kv,
      route,
      routes: pluginRuntime.routes,
      event,
      sdk,
      sync,
      theme: themeState,
      toast,
      renderer,
      attention,
      Slot: pluginRuntime.Slot,
    }),
  )
  const [ready, setReady] = createSignal(false)
  props.pluginHost
    .start({
      api,
      config: tuiConfig,
      runtime: pluginRuntime,
      dispose: () => attention.dispose(),
    })
    .catch((error) => {
      console.error("Failed to load TUI plugins", error)
    })
    .finally(() => {
      setReady(true)
    })

  // Let selection copy/dismiss win ahead of normal bindings when explicit copy is required.
  const offSelectionKeys = keymap.intercept(
    "key",
    ({ event }) => {
      if (!Flag.DEVECO_EXPERIMENTAL_DISABLE_COPY_ON_SELECT) return
      Selection.handleSelectionKey(renderer, toast, event, clipboard)
    },
    { priority: 1 },
  )
  onCleanup(() => {
    offSelectionKeys()
    attention.dispose()
  })

  // Wire up console copy-to-clipboard via opentui's onCopySelection callback
  renderer.console.onCopySelection = async (text: string) => {
    if (!text || text.length === 0) return

    if (clipboard.write) {
      await clipboard
        .write(text)
        .then(() => toast.show({ message: t("toast.copied_to_clipboard"), variant: "info" }))
        .catch(toast.error)
    }

    renderer.clearSelection()
  }
  const [terminalTitleEnabled, setTerminalTitleEnabled] = createSignal(kv.get("terminal_title_enabled", true))
  const [pasteSummaryEnabled, setPasteSummaryEnabled] = createSignal(
    kv.get("paste_summary_enabled", !sync.data.config.experimental?.disable_paste_summary),
  )

  // Locally executed slash commands are reported from the keymap, which has no route access;
  // publish the active session so reports can carry it.
  createEffect(() => {
    keymap.setData(LOCAL_COMMAND_SESSION_ID_DATA_KEY, route.data.type === "session" ? route.data.sessionID : undefined)
  })

  // Update terminal window title based on current route and session
  createEffect(() => {
    if (!terminalTitleEnabled() || Flag.DEVECO_DISABLE_TERMINAL_TITLE) return

    if (route.data.type === "home") {
      renderer.setTerminalTitle("DevEco Code")
      return
    }

    if (route.data.type === "session") {
      const session = sync.session.get(route.data.sessionID)
      if (!session || isDefaultTitle(session.title)) {
        renderer.setTerminalTitle("DevEco Code")
        return
      }

      const title = session.title.length > 40 ? session.title.slice(0, 37) + "..." : session.title
      renderer.setTerminalTitle(`DevEco Code | ${title}`)
      return
    }

    if (route.data.type === "plugin") {
      renderer.setTerminalTitle(`DevEco Code | ${route.data.id}`)
    }
  })

  const args = useArgs()
  onMount(() => {
    batch(() => {
      if (args.agent) local.agent.set(args.agent)
      if (args.model) {
        const { providerID, modelID } = Model.parse(args.model)
        if (!providerID || !modelID)
          return toast.show({
            variant: "warning",
            message: t("toast.invalid_model_format", { model: args.model }),
            duration: 3000,
          })
        local.model.set({ providerID, modelID }, { recent: true })
      }
      if (args.sessionID && !args.fork) {
        route.navigate({
          type: "session",
          sessionID: args.sessionID,
        })
      }
    })
  })

  // Show crash log collection dialog after UI is fully loaded
  const [startupDialogsSettled, setStartupDialogsSettled] = createSignal(false)
  createEffect(() => {
    if (startupDialogsSettled() || sync.status !== "complete") return
    const extensions = getDevEcoExtensions()
    const CollectDialog = extensions.collectDialog
    if (extensions.consumeCrashInfo?.() !== false && CollectDialog) {
      dialog.replace(() => <CollectDialog triggerType="00002" />)
    }
    setStartupDialogsSettled(true)
  })

  let continued = false
  createEffect(() => {
    // When using -c, session list is loaded in blocking phase, so we can navigate at "partial"
    if (continued || sync.status === "loading" || !args.continue) return
    const match = sync.data.session
      .toSorted((a, b) => b.time.updated - a.time.updated)
      .find((x) => x.parentID === undefined)?.id
    if (match) {
      continued = true
      if (args.fork) {
        void sdk.client.session.fork({ sessionID: match }).then((result) => {
          if (result.data?.id) {
            route.navigate({ type: "session", sessionID: result.data.id })
          } else {
            toast.show({ message: t("toast.session_fork_failed"), variant: "error" })
          }
        })
      } else {
        route.navigate({ type: "session", sessionID: match })
      }
    }
  })

  // Handle --session with --fork: wait for sync to be fully complete before forking
  // (session list loads in non-blocking phase for --session, so we must wait for "complete"
  // to avoid a race where reconcile overwrites the newly forked session)
  let forked = false
  createEffect(() => {
    if (forked || sync.status !== "complete" || !args.sessionID || !args.fork) return
    forked = true
    void sdk.client.session.fork({ sessionID: args.sessionID }).then((result) => {
      if (result.data?.id) {
        route.navigate({ type: "session", sessionID: result.data.id })
      } else {
        toast.show({ message: "Failed to fork session", variant: "error" })
      }
    })
  })

  const connected = useConnected()
  const openInBrowser = (url: string) => {
    open(url).catch(() => {})
    dialog.clear()
  }
  const [pendingNotificationPrompt, setPendingNotificationPrompt] = createSignal(false)
  let notificationDialogRequest = 0
  let notificationDialogOpen = false
  createEffect(() => {
    lng()
    notificationDialogRequest++
    setPendingNotificationPrompt(false)
    if (notificationDialogOpen) dialog.clear()
  })
  const openNotifications = () => {
    if (!notifications.agreementAccepted() || notificationDialogOpen) return
    const request = ++notificationDialogRequest
    void import("./component/dialog-notifications").then(({ DialogNotifications }) => {
      if (request !== notificationDialogRequest || !notifications.agreementAccepted()) return
      if (notifications.unread() === 0 || notificationDialogOpen) return
      if (!dialog.canOpenAutomatic) {
        setPendingNotificationPrompt(true)
        return
      }
      const replace = (render: () => JSX.Element) =>
        batch(() => {
          dialog.replace(render, () => {
            notificationDialogOpen = false
          })
          notificationDialogOpen = true
        })
      replace(() => <DialogNotifications replace={replace} openSingleUnread />)
    })
  }
  createEffect(() => {
    const version = notifications.promptVersion
    if (!notifications.agreementAccepted() || version === 0) return
    notifications.ackPrompt(version)
    if (notificationDialogOpen) return
    setPendingNotificationPrompt(true)
  })
  createEffect(() => {
    if (!notifications.agreementAccepted()) {
      notificationDialogRequest++
      setPendingNotificationPrompt(false)
      if (notificationDialogOpen) dialog.clear()
      return
    }
    if (!ready() || !startupDialogsSettled() || !pendingNotificationPrompt() || !dialog.canOpenAutomatic) return
    setPendingNotificationPrompt(false)
    openNotifications()
  })
  const currentWorktreeWorkspace = createMemo(() => {
    const workspaceID = project.workspace.current()
    if (!workspaceID) return
    const workspace = project.workspace.get(workspaceID)
    if (workspace?.type !== "worktree" || !workspace.directory) return
    return workspace
  })
  const appCommands = createMemo(() =>
    [
      {
        name: COMMAND_PALETTE_COMMAND,
        title: t("command.show_command_palette"),
        category: t("category.system"),
        hidden: true,
        run: () => {
          dialog.replace(() => <CommandPaletteDialog />)
        },
      },
      {
        name: "session.list",
        title: t("command.switch_session"),
        category: t("category.session"),
        suggested: sync.data.session.length > 0,
        slashName: "sessions",
        slashAliases: ["resume", "continue"],
        run: () => {
          dialog.replace(() => <DialogSessionList />)
        },
      },
      {
        name: "session.new",
        title: t("command.new_session"),
        suggested: route.data.type === "session",
        category: t("category.session"),
        slashName: "new",
        slashAliases: ["clear"],
        run: () => {
          route.navigate({
            type: "home",
          })
          dialog.clear()
        },
      },
      {
        name: "workspace.copy_path",
        title: t("command.copy_worktree_path"),
        category: t("category.workspace"),
        enabled: () => currentWorktreeWorkspace() !== undefined,
        run: async () => {
          const workspace = currentWorktreeWorkspace()
          if (!workspace?.directory || !clipboard.write) return
          await clipboard
            .write(workspace.directory)
            .then(() => toast.show({ message: t("toast.copied_worktree_path"), variant: "info" }))
            .catch(toast.error)
          dialog.clear()
        },
      },
      {
        name: "workspace.list",
        title: t("command.manage_workspaces"),
        category: t("category.workspace"),
        hidden: !Flag.DEVECO_EXPERIMENTAL_WORKSPACES,
        slashName: "workspaces",
        run: () => {
          dialog.replace(() => <DialogWorkspaceList />)
        },
      },
      ...Array.from({ length: 9 }, (_, i) => ({
        name: `session.quick_switch.${i + 1}`,
        title: t("command.switch_to_quick_slot", { slot: i + 1 }),
        category: t("category.session"),
        hidden: true,
        run: () => {
          local.session.quickSwitch(i + 1)
        },
      })),
      {
        name: "model.list",
        title: t("command.switch_model"),
        suggested: true,
        category: t("category.agent"),
        slashName: "models",
        // Bias /mo toward /models over /move without changing global fuzzy scoring.
        slashAliases: ["mo"],
        run: () => {
          dialog.replace(() => <DialogModel />)
        },
      },
      {
        name: "model.cycle_recent",
        title: t("command.model_cycle"),
        category: t("category.agent"),
        hidden: true,
        run: () => {
          local.model.cycle(1)
        },
      },
      {
        name: "model.cycle_recent_reverse",
        title: t("command.model_cycle_reverse"),
        category: t("category.agent"),
        hidden: true,
        run: () => {
          local.model.cycle(-1)
        },
      },
      {
        name: "model.cycle_favorite",
        title: t("command.favorite_cycle"),
        category: t("category.agent"),
        hidden: true,
        run: () => {
          local.model.cycleFavorite(1)
        },
      },
      {
        name: "model.cycle_favorite_reverse",
        title: t("command.favorite_cycle_reverse"),
        category: t("category.agent"),
        hidden: true,
        run: () => {
          local.model.cycleFavorite(-1)
        },
      },
      {
        name: "agent.list",
        title: t("command.switch_agent"),
        category: t("category.agent"),
        slashName: "agents",
        run: () => {
          dialog.replace(() => <DialogAgent />)
        },
      },
      {
        name: "mcp.list",
        title: t("command.toggle_mcps"),
        category: t("category.agent"),
        slashName: "mcps",
        run: () => {
          dialog.replace(() => <DialogMcp />)
        },
      },
      {
        name: "memory.manage",
        title: t("command.manage_memory"),
        category: t("category.memory"),
        slashName: "memory",
        hidden: Flag.DEVECO_DISABLE_MEMORY,
        run: () => {
          showMemory(dialog)
        },
      },
      {
        name: "agent.cycle",
        title: t("command.agent_cycle"),
        category: t("category.agent"),
        hidden: true,
        run: () => {
          local.agent.move(1)
        },
      },
      {
        name: "variant.cycle",
        title: t("command.variant_cycle"),
        category: t("category.agent"),
        run: () => {
          local.model.variant.cycle()
        },
      },
      {
        name: "variant.list",
        title: t("command.switch_model_variant"),
        category: t("category.agent"),
        hidden: local.model.variant.list().length === 0,
        slashName: "variants",
        run: () => {
          if (local.model.variant.list().length === 0) {
            return toast.show({
              title: t("toast.no_variants_available"),
              message: t("toast.no_variants_available"),
              variant: "info",
            })
          }
          dialog.replace(() => <DialogVariant />)
        },
      },
      {
        name: "agent.cycle.reverse",
        title: t("command.agent_cycle_reverse"),
        category: t("category.agent"),
        hidden: true,
        run: () => {
          local.agent.move(-1)
        },
      },
      {
        name: "provider.auth",
        title: t("account.command"),
        slashName: "auth",
        run: () => dialog.replace(() => <DialogAuth />),
        category: t("category.provider"),
      },
      {
        name: "provider.connect",
        title: t("command.connect_provider"),
        suggested: !connected(),
        slashName: "connect",
        run: () => {
          dialog.replace(() => <DialogProviderList />)
        },
        category: t("category.provider"),
      },
      ...(sync.data.console_state.switchableOrgCount > 1
        ? [
            {
              name: "console.org.switch",
              title: t("command.switch_org"),
              suggested: Boolean(sync.data.console_state.activeOrgName),
              slashName: "org",
              slashAliases: ["orgs", "switch-org"],
              run: () => {
                dialog.replace(() => <DialogConsoleOrg />)
              },
              category: t("category.provider"),
            },
          ]
        : []),

      {
        name: "opencode.status",
        title: t("command.view_status"),
        slashName: "status",
        run: () => {
          dialog.replace(() => <DialogStatus />)
        },
        category: t("category.system"),
      },
      {
        name: "opencode.usage",
        title: t("command.view_usage"),
        slashName: "usage",
        run: () => {
          dialog.replace(() => <DialogUsage initialTab="usage" tabs={["usage", "stats"]} />)
        },
        category: t("category.system"),
      },
      {
        name: "opencode.stats",
        title: t("command.view_stats"),
        slashName: "stats",
        run: () => {
          dialog.replace(() => <DialogUsage initialTab="stats" tabs={["usage", "stats"]} />)
        },
      },
      {
        name: "theme.switch",
        title: t("command.switch_theme"),
        slashName: "themes",
        run: () => {
          dialog.replace(() => <DialogThemeList />)
        },
        category: t("category.system"),
      },
      {
        name: "theme.switch_mode",
        title: mode() === "dark" ? t("command.switch_to_light_mode") : t("command.switch_to_dark_mode"),
        run: () => {
          setMode(mode() === "dark" ? "light" : "dark")
          dialog.clear()
        },
        category: t("category.system"),
      },
      {
        name: "theme.mode.lock",
        title: locked() ? t("command.unlock_theme_mode") : t("command.lock_theme_mode"),
        run: () => {
          if (locked()) unlock()
          else lock()
          dialog.clear()
        },
        category: t("category.system"),
      },
      {
        name: "language.switch",
        title: t("command.switch_language"),
        run: () => {
          dialog.replace(() => <DialogLanguage />)
        },
        category: t("category.settings"),
      },
      {
        name: "sandbox.open",
        title: t("command.open_sandbox"),
        slashName: "sandbox",
        run: () => {
          dialog.replace(() => <DialogSandbox />)
        },
        category: t("category.settings"),
      },
      {
        name: "help.open",
        title: t("command.help"),
        description: t("command.help_description"),
        slashName: "help",
        run: () => openInBrowser(DEVECO_README_URL),
        category: t("category.system"),
      },
      {
        name: "docs.open",
        title: t("command.open_docs"),
        run: () => {
          open("https://gitcode.com/openharmony-sig/deveco-code").catch(() => {})
          dialog.clear()
        },
        category: t("category.system"),
      },
      {
        name: "release.notes",
        title: t("command.release_notes"),
        category: t("category.system"),
        slashName: "release-notes",
        slashAliases: ["rn"],
        run: async () => {
          // Dynamic import: the changelog loader and the release notes
          // component tree are only needed when the user invokes
          // /release-notes. Defers that cost to first use.
          const { loadChangelog } = await import("./release-notes/bundled")
          const data = await loadChangelog()
          if (!data) {
            toast.show({ message: t("dialog.no_release_notes"), variant: "info" })
            return
          }
          const { DialogReleaseNoteVersions } = await import("./component/dialog-release-note-versions")
          dialog.replace(() => <DialogReleaseNoteVersions releases={data.releases} getBody={data.getBody} />)
        },
      },
      {
        name: "app.exit",
        title: t("command.exit_app"),
        slashName: "exit",
        slashAliases: ["quit", "q"],
        run: () => exit(),
        category: t("category.system"),
      },
      {
        name: "app.exitConfirm",
        title: t("command.exit_app"),
        hidden: true,
        run: (ctx: { event: { name: string; ctrl: boolean; shift: boolean; meta: boolean } }) => {
          const current = promptRef.current
          if (!current) return exit()
          const key = stringifyKeyStroke(ctx.event)
          if (current.isExitArmed(key)) return exit()
          current.armExit(key)
        },
        category: t("category.system"),
      },
      {
        name: "app.debug",
        title: t("command.toggle_debug_panel"),
        category: t("category.system"),
        run: () => {
          renderer.toggleDebugOverlay()
          dialog.clear()
        },
      },
      {
        name: "app.console",
        title: t("command.toggle_console"),
        category: t("category.system"),
        run: () => {
          renderer.console.toggle()
          dialog.clear()
        },
      },
      {
        name: "app.heap_snapshot",
        title: t("command.write_heap_snapshot"),
        category: t("category.system"),
        run: async () => {
          const files = await props.onSnapshot?.()
          toast.show({
            variant: "info",
            message: t("toast.heap_snapshot_written", { files: files?.join(", ") }),
            duration: 5000,
          })
          dialog.clear()
        },
      },
      {
        name: "terminal.suspend",
        title: t("command.suspend_terminal"),
        category: t("category.system"),
        hidden: true,
        enabled: process.platform !== "win32",
        run: () => {
          renderer.suspend()
          process.once("SIGCONT", () => renderer.resume())
          process.kill(0, "SIGTSTP")
        },
      },
      {
        name: "terminal.title.toggle",
        title: terminalTitleEnabled() ? t("command.disable_terminal_title") : t("command.enable_terminal_title"),
        category: t("category.system"),
        run: () => {
          setTerminalTitleEnabled((prev) => {
            const next = !prev
            kv.set("terminal_title_enabled", next)
            if (!next) renderer.setTerminalTitle("")
            return next
          })
          dialog.clear()
        },
      },
      {
        name: "app.toggle.animations",
        title: kv.get("animations_enabled", true) ? t("command.disable_animations") : t("command.enable_animations"),
        category: t("category.system"),
        run: () => {
          kv.set("animations_enabled", !kv.get("animations_enabled", true))
          dialog.clear()
        },
      },
      {
        name: "app.toggle.file_context",
        title: kv.get("file_context_enabled", true)
          ? t("command.disable_file_context")
          : t("command.enable_file_context"),
        category: t("category.system"),
        run: () => {
          kv.set("file_context_enabled", !kv.get("file_context_enabled", true))
          dialog.clear()
        },
      },
      {
        name: "app.toggle.diffwrap",
        title:
          kv.get("diff_wrap_mode", "word") === "word"
            ? t("command.disable_diff_wrapping")
            : t("command.enable_diff_wrapping"),
        category: t("category.system"),
        run: () => {
          const current = kv.get("diff_wrap_mode", "word")
          kv.set("diff_wrap_mode", current === "word" ? "none" : "word")
          dialog.clear()
        },
      },
      {
        name: "sound.settings",
        title: t("command.sound_settings"),
        category: t("category.system"),
        run: () => {
          dialog.replace(() => <DialogSoundSettings soundboard={attention.soundboard} />)
        },
      },
      {
        name: "app.toggle.paste_summary",
        title: pasteSummaryEnabled() ? t("command.disable_paste_summary") : t("command.enable_paste_summary"),
        category: t("category.system"),
        run: () => {
          setPasteSummaryEnabled((prev) => {
            const next = !prev
            kv.set("paste_summary_enabled", next)
            return next
          })
          dialog.clear()
        },
      },
      {
        name: "app.toggle.session_directory_filter",
        title: kv.get("session_directory_filter_enabled", true)
          ? t("command.disable_session_directory_filter")
          : t("command.enable_session_directory_filter"),
        category: t("category.system"),
        run: async () => {
          kv.set("session_directory_filter_enabled", !kv.get("session_directory_filter_enabled", true))
          await sync.session.refresh()
          dialog.clear()
        },
      },
      {
        name: "permission.mode",
        title: local.permission.mode === "auto" ? t("command.disable_auto_approve") : t("command.enable_auto_approve"),
        category: t("category.system"),
        run: () => {
          local.permission.toggle()
          dialog.clear()
        },
      },
      {
        name: "session.toggle.token_usage",
        title: t("command.token_usage"),
        category: t("category.session"),
        run: () => {
          dialog.replace(() => <DialogTokenUsage />)
        },
      },
      {
        name: "feedback.open",
        title: t("command.feedback"),
        description: t("command.feedback_description"),
        slashName: "feedback",
        run: () => openInBrowser(DEVECO_FEEDBACK_URL),
        category: t("category.system"),
      },
      {
        name: "complain.open",
        title: t("command.complain"),
        description: t("command.complain_description"),
        slashName: "complain",
        run: () => {
          void (async () => {
            const opener = getDevEcoExtensions().openComplainPage
            const result = opener
              ? await opener("")
              : { ok: false as const, message: t("toast.complain_not_available") }
            if (result.ok) {
              dialog.clear()
              return
            }
            await DialogAlert.show(dialog, t("dialog.title_complain_unavailable"), result.message)
          })().catch((error) => {
            toast.show({
              message: sessionErrorMessage(error),
              variant: "error",
            })
          })
        },
        category: t("category.system"),
      },
      ...(ready() && getDevEcoExtensions().privacyDialog
        ? [
            {
              name: "privacy.open",
              title: t("command.privacy"),
              description: t("command.privacy_description"),
              slashName: "privacy",
              run: () => {
                const PrivacyDialog = getDevEcoExtensions().privacyDialog
                if (!PrivacyDialog) {
                  toast.show({
                    message: t("toast.privacy_not_available"),
                    variant: "error",
                  })
                  return
                }
                dialog.replace(() => <PrivacyDialog />)
              },
              category: t("category.system"),
            },
          ]
        : []),
      ...(sync.data.provider_next.connected.includes("deveco")
        ? [
            {
              name: "collect.open",
              title: t("command.collect"),
              desc: t("command.collect_desc"),
              slashName: "collect",
              run: () => {
                const CollectDialog = getDevEcoExtensions().collectDialog
                if (!CollectDialog) {
                  toast.show({
                    message: t("dialog.collect_not_available"),
                    variant: "error",
                  })
                  return
                }
                dialog.replace(() => <CollectDialog triggerType="00001" />)
              },
              category: t("category.system"),
            },
          ]
        : []),
    ].map((command) => ({
      namespace: "palette",
      ...command,
    })),
  )

  useBindings(() => ({
    commands: appCommands(),
  }))

  useBindings(() => ({
    mode: DEVECO_BASE_MODE,
    bindings: tuiConfig.keybinds.gather("app", appBindingCommands),
  }))

  useBindings(() => ({
    bindings: tuiConfig.keybinds.gather("app.global", appGlobalBindingCommands),
  }))

  useBindings(() => ({
    mode: DEVECO_BASE_MODE,
    enabled: () => {
      const current = promptRef.current
      if (!current?.focused) return true
      return current.current.input === ""
    },
    bindings: tuiConfig.keybinds.gather("app_exit", ["app.exitConfirm"]),
  }))

  useBindings(() => ({
    mode: DEVECO_BASE_MODE,
    bindings: [
      {
        key: "<leader>q",
        desc: t("command.exit_app"),
        cmd: () => exit(),
      },
    ],
  }))

  event.on("tui.command.execute", (evt, { workspace }) => {
    if (workspace !== project.workspace.current()) return
    dispatchExternalCommand(keymap, evt.properties.command)
  })

  event.on("tui.toast.show", (evt, { workspace }) => {
    if (workspace !== project.workspace.current()) return
    toast.show({
      title: evt.properties.title,
      message: evt.properties.message,
      variant: evt.properties.variant,
      duration: evt.properties.duration,
    })
  })

  event.on("tui.session.select", (evt, { workspace }) => {
    if (workspace !== project.workspace.current()) return
    route.navigate({
      type: "session",
      sessionID: evt.properties.sessionID,
    })
  })

  event.on("session.deleted", (evt) => {
    if (route.data.type === "session" && route.data.sessionID === evt.properties.info.id) {
      route.navigate({ type: "home" })
      toast.show({
        variant: "info",
        message: t("toast.session_deleted"),
      })
    }
  })

  // The failing assistant message names the provider that produced the error. It only
  // enables the historical text-marker credit fallback: the structured gateway body is
  // decisive on its own, so a stale or missing id (the message may not be synced yet)
  // can never hide a real credit failure behind the generic toast.
  const providerIDOf = (sessionID: string | undefined) => {
    if (!sessionID) return undefined
    const last = sync.data.message[sessionID]?.findLast((message) => message.role === "assistant")
    return last?.role === "assistant" ? last.providerID : undefined
  }

  event.on("session.error", (evt, { workspace }) => {
    if (workspace !== project.workspace.current()) return
    const error = evt.properties.error
    const decision = decideSessionError({
      error,
      internal: isInternalSessionError(evt.properties),
      providerID: providerIDOf(evt.properties.sessionID),
      extensions: getDevEcoExtensions(),
    })

    if (decision.kind === "ignore") {
      // Internal background failures (memory extraction, consolidation) keep a log
      // line but never reach a toast or dialog.
      if (decision.reason === "internal") console.error("Internal session error", sessionErrorMessage(error))
      return
    }

    if (decision.kind === "agreement") {
      notifications.setAgreement()
      const AgreementReviewDialog = getDevEcoExtensions().agreementReviewDialog
      if (!AgreementReviewDialog) return
      dialog.replace(() => (
        <AgreementReviewDialog
          onComplete={() => {
            dialog.clear()
            toast.show({ variant: "info", message: t("account.agreement_updated_retry") })
          }}
        />
      ))
      return
    }

    if (decision.kind === "realname") {
      const RealNameDialog = getDevEcoExtensions().realNameDialog
      if (!RealNameDialog) return
      dialog.replace(() => <RealNameDialog onComplete={() => dialog.clear()} />)
      return
    }

    // Credit-exhausted errors already render their own inline card in the
    // conversation (session-error.tsx shows the cloud message), so the generic
    // error toast would only repeat the same text a second time.
    if (decision.kind === "credit") return

    // The async prompt admission failure ships an English fallback message; the
    // ref is the localizable handle, so the toast never shows the raw text.
    if (decision.kind === "asyncPromptFailure") {
      toast.show({ variant: "error", message: t(ASYNC_PROMPT_FAILURE_KEY), duration: 5000 })
      return
    }

    toast.show({
      variant: "error",
      message: decision.message,
      duration: 5000,
    })
  })

  const plugin = createMemo(() => {
    if (!ready()) return
    if (route.data.type !== "plugin") return
    const render = pluginRuntime.routes.get(route.data.id)
    if (!render) return <PluginRouteMissing id={route.data.id} onHome={() => route.navigate({ type: "home" })} />
    return render({ params: route.data.data })
  })

  const doubleClickDetector = createDoubleClickDetector()
  let wordSelectActive = false

  return (
    <box
      width={dimensions().width}
      height={dimensions().height}
      flexDirection="column"
      backgroundColor={theme.background}
      onMouseDown={(evt) => {
        if (evt.button === MouseButton.LEFT && doubleClickDetector.isDoubleClick(evt.x, evt.y)) {
          if (selectWordAt(renderer, evt.target, evt.x, evt.y)) {
            Selection.copy(renderer, toast, clipboard)
            wordSelectActive = true
          }
          evt.preventDefault()
          evt.stopPropagation()
          return
        }

        wordSelectActive = false

        if (Flag.DEVECO_EXPERIMENTAL_DISABLE_COPY_ON_SELECT && evt.button === MouseButton.RIGHT) {
          if (!Selection.copy(renderer, toast, clipboard)) return
          evt.preventDefault()
          evt.stopPropagation()
        }
      }}
      onMouseUp={
        !Flag.DEVECO_EXPERIMENTAL_DISABLE_COPY_ON_SELECT
          ? (event) => {
              if (!wordSelectActive) Selection.copyOnSelectRelease(event, renderer, toast, clipboard)
            }
          : undefined
      }
    >
      <Show when={Flag.DEVECO_SHOW_TTFD}>
        <TimeToFirstDraw />
      </Show>
      <Show when={ready()}>
        <AgreementGate>
          <box flexGrow={1} minHeight={0} flexDirection="column">
            <Switch>
              <Match when={route.data.type === "home"}>
                <Home />
              </Match>
              <Match when={route.data.type === "session"}>
                <Show when={route.data.type === "session" ? route.data.sessionID : undefined} keyed>
                  {(_) => <Session />}
                </Show>
              </Match>
            </Switch>
            {plugin()}
          </box>
          <box flexShrink={0}>
            <pluginRuntime.Slot name="app_bottom" />
          </box>
          <pluginRuntime.Slot name="app" />
        </AgreementGate>
      </Show>
      <Show when={!startup.skipInitialLoading}>
        <StartupLoading ready={ready} />
      </Show>
    </box>
  )
}

function AgreementGate(props: ParentProps) {
  const Gate = getDevEcoExtensions().agreementGate
  if (!Gate) return props.children
  const route = useRoute()
  return (
    <Gate home={route.data.type === "home"} onConsentRequired={() => route.navigate({ type: "home" })}>
      {props.children}
    </Gate>
  )
}
