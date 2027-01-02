# TUI plugins

Technical reference for the current TUI plugin system.

## Overview

- TUI plugin config lives in `tui.json`.
- Author package entrypoint is `@opencode-ai/plugin/tui`.
- Internal plugins load inside the CLI app the same way external TUI plugins do.
- Package plugins can be installed from CLI or TUI.
- v1 plugin modules are target-exclusive: a module can export `server` or `tui`, never both.
- Server runtime keeps v0 legacy fallback (function exports / enumerated exports) after v1 parsing.
- npm packages can be TUI theme-only via `package.json["oc-themes"]` without a `./tui` entrypoint.

## TUI config

Example:

```json
{
  "$schema": "https://opencode.ai/tui.json",
  "theme": "smoke-theme",
  "leader_timeout": 2000,
  "keybinds": {
    "leader": "ctrl+x",
    "command_list": "ctrl+p",
    "session_new": "<leader>n"
  },
  "plugin": ["@acme/opencode-plugin@1.2.3", ["./plugins/demo.tsx", { "label": "demo" }]],
  "plugin_enabled": {
    "acme.demo": false
  },
  "attention": {
    "enabled": true,
    "notifications": true,
    "suppress_when_focused": true,
    "sound": true,
    "volume": 0.4,
    "sounds": {
      "error": "/Users/me/sounds/error.mp3"
    },
    "notification_system": "ghostty",
    "timeout": 5
  }
}
```

- `plugin` entries can be either a string spec or `[spec, options]`.
- Plugin specs can be npm specs, `file://` URLs, relative paths, or absolute paths.
- Relative path specs are resolved relative to the config file that declared them.
- A file module listed in `tui.json` must be a TUI module (`default export { id?, tui }`) and must not export `server`.
- Duplicate npm plugins are deduped by package name; higher-precedence config wins.
- Duplicate file plugins are deduped by exact resolved file spec. This happens while merging config, before plugin modules are loaded.
- `plugin_enabled` is keyed by plugin id, not by plugin spec.
- For file plugins, that id must come from the plugin module's exported `id`. For npm plugins, it is the exported `id` or the package name if `id` is omitted.
- Plugins are enabled by default. `plugin_enabled` is only for explicit overrides, usually to disable a plugin with `false`.
- Internal plugins can declare `enabled: false` to be registered but inactive by default; `plugin_enabled` and runtime KV can still enable them by id.
- `plugin_enabled` is merged across config layers.
- Runtime enable/disable state is also stored in KV under `plugin_enabled`; that KV state overrides config on startup.
- `attention.enabled` defaults to `true`; when `false`, it disables all `api.attention.notify(...)` delivery.
- `attention.notifications` and `attention.sound` independently control OS notifications and built-in sounds. Sounds default to `true`; desktop notifications default to `false` and are opt-in.
- `attention.volume` sets the default built-in sound volume from `0` to `1`.
- `attention.suppress_when_focused` defaults to `true`: the built-in notifications and sounds are suppressed only for the session currently being viewed; focusing the terminal on another session, or moving it to the background, still delivers. Set it to `false` to deliver even while viewing the notified session. Requests without a `sessionId` and an unknown focus state fail open. Plugin calls that set `when` explicitly keep their own focus semantics.
- `attention.sounds` overrides individual semantic sound slots such as `error`, `done`, or `subagent_done`. Runtime per-slot choices made in the sound picker are stored in KV and take precedence.
- `attention.hero` adds a Windows toast hero image per event (364x180 recommended); relative paths resolve from `tui.json`.
- `attention.scenario` selects the Windows toast scenario per event (`default`, `reminder`, `urgent`, `alarm`, `incomingCall`). All events use a short toast and omit the scenario unless explicitly configured.
- `attention.notification_system` selects the OS notification backend: `"winrt"` (Windows in-process shim), `"osascript"` (macOS), or `"ghostty"` (OSC 9 escape sequence, works over SSH/tmux). Unset means the platform default: `osascript` on macOS and `winrt` on Windows. On Windows `osascript` is a legacy alias for `winrt`; new configs should use `winrt`. DevEco Code does not ship on Linux, so Linux has no default OS backend; select `ghostty` there explicitly.
- `attention.timeout` is the notification lifetime in seconds. When set, the in-process shim (`dev_notify_show_ex`) removes the toast from the notification center after that time (`ToastNotification.ExpirationTime`); unset keeps it until the user clears it. The on-screen banner duration itself stays system-controlled. Defaults to unset.
- The notification settings dialog persists `attention_enabled`, `attention_notifications_enabled`, `attention_suppress_when_focused`, `attention_sound_enabled`, and `attention_volume` in TUI KV state; those values override `tui.json` at startup and take effect immediately.
- Focus decisions are appended to the shared `deveco.log` (under `<data>/log`) as structured lines shaped like the server logger's output: `timestamp="…" level=INFO run=tui pid=… message="attention focus" focus=… source=probe reason=… notify=… sound=…`. `run=tui` marks the writer and `pid` identifies the instance when several TUIs are open. Lines are written only when the focus state changes, capped at 20 per 10s and 2000 per process, with dropped transitions reported as `suppressed=N`; once the process cap is reached a single `attention log muted` line marks it.
- Delivery outcomes share that log, format, and budget: one `message="attention delivery"` line per attempt, e.g. `backend=winrt-shim ok=true event=permission engine=shim`. A skipped app setting is logged as `backend=winrt-shim ok=false failure=notifications-disabled engine=shim setting=disabled`; an absent or failed shim as `backend=winrt-shim ok=false failure=toast-failed engine=shim unavailable`. Windows AUMID registration writes its own `message="attention aumid"` lines with one of `result=registered|skipped|failed`, e.g. `result=registered engine=registry icon=registered` or `result=skipped reason=deveco-studio`.
- Delivery is per TUI process. By default each TUI owns its own embedded server, so a second window only alerts for its own sessions and duplicates cannot happen. Several TUIs attached to one shared server (`--port`, `--hostname`, `--mdns`, or `server.port`/`server.hostname`) all receive the same events and each delivers its own alert: there is no cross-window claim, so expect one sound per attached window and one desktop notification per unfocused window.
- `leader_timeout` is a top-level TUI setting.
- `keybinds` is a flat object keyed by command id; values are key binding values (`false`, `"none"`, a key string/object, a binding object, or an array of key strings/objects/binding objects).
- `keybinds.leader` sets the key used by `<leader>` shortcuts.

## Author package shape

Package entrypoint:

- Import types from `@opencode-ai/plugin/tui`.
- `@opencode-ai/plugin` exports `./tui` and declares optional peer deps on `@opentui/core` and `@opentui/solid`.

Minimal module shape:

```tsx
/** @jsxImportSource @opentui/solid */
import type { TuiPlugin, TuiPluginModule } from "@opencode-ai/plugin/tui"

const tui: TuiPlugin = async (api, options, meta) => {
  api.keymap.registerLayer({
    commands: [
      {
        name: "demo.open",
        title: "Demo",
        category: "Plugin",
        namespace: "palette",
        slashName: "demo",
        run() {
          api.route.navigate("demo")
        },
      },
    ],
    bindings: [{ key: "ctrl+shift+m", cmd: "demo.open", desc: "Open demo" }],
  })

  api.route.register([
    {
      name: "demo",
      render: () => (
        <box>
          <text>demo</text>
        </box>
      ),
    },
  ])
}

const plugin: TuiPluginModule & { id: string } = {
  id: "acme.demo",
  tui,
}

export default plugin
```

- Loader only reads the module default export object. Named exports are ignored.
- TUI shape is `default export { id?, tui }`; including `server` is rejected.
- A single module cannot export both `server` and `tui`.
- `tui` signature is `(api, options, meta) => Promise<void>`.
- If package `exports` contains `./tui`, the loader resolves that entrypoint.
- If package `exports` exists, loader only resolves `./tui` or `./server`; it never falls back to `exports["."]`.
- For npm package specs, TUI does not use `package.json` `main` as a fallback entry.
- `package.json` `main` is only used for server plugin entrypoint resolution.
- If a configured TUI package has no `./tui` entrypoint and no valid `oc-themes`, it is skipped with a warning (not a load failure).
- If a configured TUI package has no `./tui` entrypoint but has valid `oc-themes`, runtime creates a no-op module record and still loads it for theme sync and plugin state.
- If a package supports both server and TUI, use separate files and package `exports` (`./server` and `./tui`) so each target resolves to a target-only module.
- File/path plugins must export a non-empty `id`.
- npm plugins may omit `id`; package `name` is used.
- Runtime identity is the resolved plugin id. Later plugins with the same id are rejected, including collisions with internal plugin ids.
- If a path spec points at a directory, server loading can use `package.json` `main`.
- TUI path loading never uses `package.json` `main`.
- Legacy compatibility: path specs like `./plugin` can resolve to `./plugin/index.ts` (or `index.js`) when `package.json` is missing.
- The `./plugin -> ./plugin/index.*` fallback applies to both server and TUI v1 loading.
- There is no directory auto-discovery for TUI plugins; they must be listed in `tui.json`.

## Package manifest and install

Install target detection is inferred from `package.json` entrypoints and theme metadata:

- `server` target when `exports["./server"]` exists or `main` is set.
- `tui` target when `exports["./tui"]` exists.
- `tui` target when `oc-themes` exists and resolves to a non-empty set of valid package-relative theme paths.

`oc-themes` rules:

- `oc-themes` is an array of relative paths.
- Absolute paths and `file://` paths are rejected.
- Resolved theme paths must stay inside the package directory.
- Invalid `oc-themes` causes manifest read failure for install.

Example:

```json
{
  "name": "@acme/opencode-plugin",
  "type": "module",
  "main": "./dist/server.js",
  "exports": {
    "./server": {
      "import": "./dist/server.js",
      "config": { "custom": true }
    },
    "./tui": {
      "import": "./dist/tui.js",
      "config": { "compact": true }
    }
  },
  "engines": {
    "opencode": "^1.0.0"
  }
}
```

### Version compatibility

npm plugins can declare a version compatibility range in `package.json` using the standard `engines` field:

```json
{
  "engines": {
    "opencode": "^1.0.0"
  }
}
```

- The value is a semver range checked against the running OpenCode version.
- If the range is not satisfied, the plugin is skipped with a warning and a session error.
- If `engines.opencode` is absent, no check is performed (backward compatible).
- File plugins are never checked; only npm package plugins are validated.

- Install flow is shared by CLI and TUI in `src/plugin/install.ts`.
- Shared helpers are `installPlugin`, `readPluginManifest`, and `patchPluginConfig`.
- `opencode plugin <module>` and TUI install both run install → manifest read → config patch.
- Alias: `opencode plug <module>`.
- `-g` / `--global` writes into the global config dir.
- Local installs resolve target dir inside `patchPluginConfig`.
- For local scope, path is `<worktree>/.opencode` only when VCS is git and `worktree !== "/"`; otherwise `<directory>/.opencode`.
- Root-worktree fallback (`worktree === "/"` uses `<directory>/.opencode`) is covered by regression tests.
- `patchPluginConfig` applies all detected targets (`server` and/or `tui`) in one call.
- `patchPluginConfig` returns structured result unions (`ok`, `code`, fields by error kind) instead of custom thrown errors.
- `patchPluginConfig` serializes per-target config writes with `Flock.acquire(...)`.
- `patchPluginConfig` uses targeted `jsonc-parser` edits, so existing JSONC comments are preserved when plugin entries are added or replaced.
- npm plugin package installs are executed with `--ignore-scripts`, so package `install` / `postinstall` lifecycle scripts are not run.
- `exports["./server"].config` and `exports["./tui"].config` can provide default plugin options written on first install.
- Without `--force`, an already-configured npm package name is a no-op.
- With `--force`, replacement matches by package name. If the existing row is `[spec, options]`, those tuple options are kept.
- Explicit npm specs with a version suffix (for example `pkg@1.2.3`) are pinned. Runtime install requests that exact version and does not run stale/latest checks for newer registry versions.
- Bare npm specs (`pkg`) are treated as `latest` and can refresh when the cached version is stale.
- Tuple targets in `oc-plugin` provide default options written into config.
- A package can target `server`, `tui`, or both.
- If a package targets both, each target must still resolve to a separate target-only module. Do not export `{ server, tui }` from one module.
- There is no uninstall, list, or update CLI command for external plugins.
- Local file plugins are configured directly in `tui.json`.

When `plugin` entries exist in a writable `.opencode` dir or `OPENCODE_CONFIG_DIR`, OpenCode installs `@opencode-ai/plugin` into that dir and writes:

- `package.json`
- `bun.lock`
- `node_modules/`
- `.gitignore`

That is what makes local config-scoped plugins able to import `@opencode-ai/plugin/tui`.

## TUI plugin API

Top-level API groups exposed to `tui(api, options, meta)`:

- `api.app.version`
- `api.attention.notify(input)`
- `api.keys.formatSequence(parts)`, `formatBindings(bindings)`
- `api.keymap`
- `api.mode.current()`, `api.mode.push(mode)`
- `api.route.register(routes)` / `api.route.navigate(name, params?)` / `api.route.current`
- `api.ui.Dialog`, `DialogAlert`, `DialogConfirm`, `DialogPrompt`, `DialogSelect`, `Slot`, `Prompt`, `ui.toast`, `ui.dialog`
- `api.tuiConfig`
- `api.kv.get`, `set`, `ready`
- `api.state`
- `api.theme.current`, `selected`, `has`, `set`, `install`, `mode`, `ready`
- `api.client`
- `api.event.on(type, handler)`
- `api.renderer`
- `api.slots.register(plugin)`
- `api.plugins.list()`, `activate(id)`, `deactivate(id)`, `add(spec)`, `install(spec, options?)`
- `api.lifecycle.signal`, `api.lifecycle.onDispose(fn)`

### Keymap

- `api.keymap` exposes the raw `Keymap<Renderable, KeyEvent>` instance from the host.
- The host already installs the default OpenTUI bundle (`default keys`, metadata fields, and enabled fields) plus OpenCode's comma bindings, leader token, base layout fallback, pending-sequence helpers, and managed textarea layer.
- Register commands with `api.keymap.registerLayer({ commands: [...] })`.
- Register key bindings with `bindings: [{ key, cmd, desc }]` in the same layer or a separate layer.
- Use `api.keymap.acquireResource(...)` for shared plugin addon setup that should ref-count against the host keymap.
- To surface a command in the host command palette, set `namespace: "palette"` and provide metadata such as `title`, `category`, `desc`, `suggested`, `hidden`, `enabled`, `slashName`, and `slashAliases` on the command.
- Use `api.keymap.dispatchCommand(name)` for user-style execution semantics and `api.keymap.runCommand(name)` only for forced programmatic execution.
- Disposers returned by `api.keymap` registrations and `acquireResource(...)` are automatically cleaned up when the plugin deactivates. You do not need to add those disposers to `api.lifecycle.onDispose(...)` yourself.
- Built-in which-key shortcuts are resolved from flat `keybinds` command ids such as `which_key_toggle`, not plugin options.

#### Mode-aware layers

OpenCode registers a `mode` layer field on the host keymap. Plugins can use it to keep bindings active only in the relevant UI state.

Built-in modes:

- `base`: normal app, route, and prompt interaction.
- `modal`: host dialog stack is open, including dialogs rendered through `api.ui.dialog` and `api.ui.Dialog*` components.
- `autocomplete`: host prompt autocomplete is open.
- `api.mode.current()` returns the active top mode, or `base` when no pushed mode is active.

Example: register a command and shortcut that are active only in normal app mode:

```tsx
api.keymap.registerLayer({
  mode: "base",
  commands: [
    {
      name: "demo.open",
      title: "Demo",
      category: "Plugin",
      namespace: "palette",
      run() {
        api.route.navigate("demo")
      },
    },
  ],
  bindings: [{ key: "ctrl+shift+m", cmd: "demo.open", desc: "Open demo" }],
})
```

Layers without `mode` are not mode-gated and can remain active while dialogs or autocomplete are open. Use that only for intentionally global commands or low-level keymap extensions.

Plugins that own a full-screen route or modal-like UI can temporarily push a plugin-specific mode with `api.mode.push(...)`. Use a plugin-scoped mode name. The returned disposer pops that specific stack entry and is idempotent, so popping an older mode while a newer mode is on top leaves the newer mode active.

```tsx
import { onCleanup } from "solid-js"

api.route.register([
  {
    name: "demo",
    render: () => {
      const popMode = api.mode.push("acme.demo")
      onCleanup(popMode)

      return (
        <box>
          <text>demo</text>
        </box>
      )
    },
  },
])

api.keymap.registerLayer({
  mode: "acme.demo",
  bindings: [{ key: "escape", cmd: () => api.route.navigate("home"), desc: "Close demo" }],
})
```

Mode pushes are automatically tracked by the plugin runtime. If a plugin is disabled, fails during activation, or the TUI shuts down before the plugin calls the disposer, OpenCode pops the plugin's pushed modes during plugin cleanup. Calling the disposer yourself is still recommended for component lifetimes; cleanup remains idempotent.

### Keys

- `api.keys` exposes host-formatted shortcut display helpers for plugin UI.
- `formatSequence(parts)` formats parsed key sequence parts using the host's display policy.
- `formatBindings(bindings)` formats binding lists and returns `undefined` when there is nothing to show.
- For generic config-to-bindings helpers, import `createBindingLookup` from `@opencode-ai/plugin/tui`.

### Attention

- `api.attention.notify({ title?, message, notification?, sound?, sessionId?, requestId?, choices? })` requests user attention while keeping terminal focus, notifications, and audio owned by the host.
- `message` is required; `title` is optional — built-in events pass the bare session title and fall back to `"DevEco Code"` for an untitled session; when `title` is absent the Windows toast omits the title line, while other backends fall back to `"DevEco Code"`; `notification` defaults to enabled with `when: "blurred"`; `sound` defaults to enabled with `when: "always"`.
- `sessionId` identifies the session that opens when the user clicks a Windows toast. Completion and error toasts open the session without submitting a new message. `requestId` identifies a blocking prompt so `api.attention.closeNotification(requestId)` can cancel pending delivery and remove the toast after the prompt is resolved. The Windows shim renders up to five permission buttons from `choices` (`{ id, label }`).
- Built-in permission previews show the permission target. Windows permission buttons submit the selected answer immediately. The `details` button opens the session without answering. Multiple targets or rules, missing details, or a preview wider than 96 columns limit the toast to that button. Credential markers or control characters in the full title or displayed body also replace the title with the product name and hide the details. Undisplayed allow rules are excluded from credential and width checks. Shell operators alone do not disable quick approval. Detection is best effort. Desktop notifications can expose command arguments.
- `api.attention.closeNotification(requestId)` removes the toast and its Action Center entry after the request was answered or resolved elsewhere. It is optional and a no-op on backends without closable toasts.
- `when: "always"` requests delivery regardless of terminal focus state.
- `when: "focused"` and `when: "blurred"` request delivery only when focus is known to match; while focus is still unknown the host skips with reason `focus_unknown`.
- Example: `notification: { when: "blurred" }, sound: { name: "question", when: "always" }` plays sound while focused but only triggers system notifications when blurred.
- Semantic sound names are `"default"`, `"question"`, `"permission"`, `"error"`, `"done"`, and `"subagent_done"`.
- `sound: true` plays the `"default"` sound; `sound: { name: "question" }` plays a named semantic sound.
- `sound: { volume }` overrides volume for that call; `sound: false` disables sound for that call; `notification: false` disables the OS notification for that call.
- `notify` resolves to `{ ok, notification, sound, skipped? }`. `ok` is true when either channel delivered, and `skipped` explains why nothing was delivered: `attention_disabled`, `empty_message`, `focus_unknown`, `focused`, `blurred`, or `renderer_destroyed`.
- Notification and sound are gated independently: a blurred-only notification can be suppressed while an always-on sound still plays, and vice versa.
- On Windows the terminal never reports focus events, so the host probes real Win32 window state: the console window, the terminal window that owns its ConPTY (GA_ROOTOWNER, so a multi-window Windows Terminal still resolves correctly), or the nearest ancestor process with a top-level window. A host with several windows is ambiguous and counts as blurred, and a failing probe fails open (delivers) — an extra popup beats a missing permission prompt.
- A notification for the same `requestId` (when present) or the same session title + message, and a sound, are each debounced to once per second, so stacked events (permission plus completion for one moment) produce one popup and one ping while two distinct blocking prompts are both delivered. Skipped or muted requests do not consume the debounce window, and neither does a sound whose candidates all fail to resolve.
- Sound resolution order is the KV custom sound for that slot, then config `attention.sounds`, then the built-in catalog default. A candidate that fails to decode falls through to the next one, and the debounce slot is claimed only once a playable handle exists.
- Notification and sound are delivered concurrently, so a slow OS notification backend never delays the sound.
- `api.attention.soundboard.available()` returns the built-in catalog as `{ id, name, category, path }` entries for sound-picker UI.
- `api.attention.soundboard.preview(soundId)` plays one catalog entry at the configured volume and resolves to whether playback started.
- `api.attention.soundboard.getCustomSound(event)` and `setCustomSound(event, soundId | undefined)` read and write the per-slot choice in TUI KV state, not `tui.json`; passing `undefined` clears it.
- The host strips ANSI/control characters and normalizes newlines before sending text to the OS notifier: ordinary messages collapse newlines to spaces.
- Notifier failures are logged and swallowed: they never throw into the plugin, and a failed OS notification does not prevent the sound from playing.
- When the Windows toast cannot be delivered, the host classifies the failure and raises a one-time TUI warning toast: `notifications-disabled` (the per-app Windows notification setting) or `toast-failed` (the shim is missing, failed to load, or refused the toast). The delivery log line carries `failure=...`, and `deveco.log` keeps the detailed reason. The hint is best-effort because it is visible only in the TUI; a heavily blurred session may see it only after returning, and the log remains authoritative.
- Terminal and OS settings decide whether a requested notification is visibly displayed.
- On Windows the toast is built as `ToastGeneric` with text only: no `appLogoOverride` content image is embedded next to the message, because the header already shows the DevEco Code icon from the TUI's own AUMID identity. `attention.hero` can still add a hero image, and an unusable `png`/`jpg`/`jpeg`/`gif` path degrades to a text-only toast instead of failing the notification. The only Windows path is the in-process `notify_shim.dll` (shipped under `vendor/notifications/`); when it is missing or refuses a toast, the notification is dropped and the failure is logged. A `setting=Disabled*` result is reported as `notifications-disabled`. macOS keeps the existing `osascript` backend. Both backends silence their own audio (`<audio silent="true"/>`) because the TUI owns sounds; `attention.scenario` controls reminder/urgent behavior. The shim keys each toast by `requestId` (or session + event for DONE/ERROR), so `closeNotification(requestId)` can remove a resolved prompt and a repeated event replaces its own entry instead of stacking. Toast content imagery is limited to `attention.hero`; Windows builds ship no app-logo content image. When notifications are enabled, the TUI registers the `DevEcoCode.Tui` AUMID with the display name `DevEco Code TUI` through `HKCU\Software\Classes\AppUserModelId\DevEcoCode.Tui` (`DisplayName` + `IconUri`). The TUI leaves Start Menu shortcuts untouched. The DLL and icon are resolved from the versioned installation or package under `vendor/notifications/`. The launcher never falls back to the shared `~/.local/vendor` directory. At registration time the TUI refreshes `%LOCALAPPDATA%\deveco\tui-code.ico` from that directory and registers only that stable path: Windows resolves an AUMID's display name and icon once and caches them in the notification platform, so an `IconUri` inside a build output or version directory stops resolving as soon as that path is rebuilt or pruned, leaving the toast header without an icon until the session restarts. The TUI-specific file name keeps the IDE plugin's own icon (`deveco-code.ico`, same directory, its own AUMID) out of reach of `--purge-notifications`. The executable itself keeps Bun's default icon, so Explorer and the taskbar are not branded. This is idempotent, best-effort, skipped in `deveco-studio` mode and for source runs, and runs again when notifications are enabled mid-session.
- The built-in notification plugin subscribes immediately and checks the synchronized server config at delivery without fetching it again. Idle, terminal error, and session deletion close pending permission and question notifications for that session, including deliveries still in flight.
- The built-in `internal:notifications` plugin defers entirely to `@mohak34/opencode-notifier` when it is declared in the **server** config's `plugin` field (the OpenCode v1 install method, e.g. `deveco.json`/`opencode.json`). DevEco Code is based on OpenCode v1, so the package's `./tui` entry is a v2 terminal component whose work lives in a `setup` hook the v1 TUI plugin contract does not run (`tui()` is a no-op); a `tui.json` install therefore never suppresses the built-in, or both sides would stay silent. Server-config matching is by presence only, because the server exposes no loaded-plugin state yet, so a notifier declared there but failed to load also leaves both sides silent (tracked in issue 1305).
- Built-in event messages ("Task completed", "Task failed. Check your network connection or provider configuration and retry.", "Permission required: <detail>", "Please answer the question: <detail>") go through the TUI i18n catalogs (en, zh); built-ins use the session title as the notification title and fall back to "DevEco Code" for an untitled session, so a toast reads session name plus state. A cancelled turn (`MessageAbortedError`) raises no notification, matching the IDE plugin.
- Sessions the server runs on its own — memory extraction, dream consolidation, skill review, semantic selection — are forked without a `parentID`, so they would otherwise look exactly like a session the user opened. The memory plugin marks them in session metadata (`deveco_background_agent`), and the built-in plugin skips them entirely: no toast and no sound, for both completion and errors.
- Prefer privacy-safe messages such as `"A question needs your input"`; avoid full commands, paths, prompts, errors, secrets, or file contents unless the plugin intentionally exposes them.

### Routes

- Reserved route names: `home` and `session`.
- Any other name is treated as a plugin route.
- `api.route.current` returns one of:
  - `{ name: "home" }`
  - `{ name: "session", params: { sessionID, initialPrompt? } }`
  - `{ name: string, params?: Record<string, unknown> }`
- `api.route.navigate("session", params)` only uses `params.sessionID`. It cannot set `initialPrompt`.
- If multiple plugins register the same route name, the last registered route wins.
- Unknown plugin routes render a fallback screen with a `go home` action.

### Dialogs and toast

- `ui.Dialog` is the base dialog wrapper.
- `ui.DialogAlert`, `ui.DialogConfirm`, `ui.DialogPrompt`, `ui.DialogSelect` are built-in dialog components.
- `ui.Slot` renders host or plugin-defined slots by name from plugin JSX.
- `ui.Prompt` renders the same prompt component used by the host app and accepts `sessionID`, `workspaceID`, `ref`, and `right` for the prompt meta row's right side.
- `ui.toast(...)` shows a toast.
- `ui.dialog` exposes the host dialog stack:
  - `replace(render, onClose?)`
  - `clear()`
  - `setSize("medium" | "large" | "xlarge")`
  - readonly `size`, `depth`, `open`

### KV, state, client, events

- `api.kv` is the shared app KV store backed by `state/kv.json`. It is not plugin-namespaced.
- `api.kv` exposes `ready`.
- `api.tuiConfig` and `api.state` are live host objects/getters, not frozen snapshots.
- `api.state` exposes synced TUI state:
  - `ready`
  - `config`
  - `provider`
  - `path.{state,config,worktree,directory}`
  - `vcs?.branch`
  - `session.count()`
  - `session.diff(sessionID)`
  - `session.todo(sessionID)`
  - `session.messages(sessionID)`
  - `session.status(sessionID)`
  - `session.permission(sessionID)`
  - `session.question(sessionID)`
  - `part(messageID)`
  - `lsp()`
  - `mcp()`
- `api.client` always reflects the current runtime client.
- `api.event.on(type, handler)` subscribes to the TUI event stream and returns an unsubscribe function.
- `api.renderer` exposes the raw `CliRenderer`.

### Theme

- `api.theme.current` exposes the resolved current theme tokens.
- `api.theme.selected` is the selected theme name.
- `api.theme.has(name)` checks for an installed theme.
- `api.theme.set(name)` switches theme and returns `boolean`.
- `api.theme.mode()` returns `"dark" | "light"`.
- `api.theme.install(jsonPath)` installs a theme JSON file.
- `api.theme.ready` reports theme readiness.

Theme install behavior:

- Relative theme paths are resolved from the plugin root.
- Theme name is the JSON basename.
- `api.theme.install(...)` and `oc-themes` auto-sync share the same installer path.
- Theme copy/write runs under cross-process lock key `tui-theme:<dest>`.
- First install writes only when the destination file is missing.
- If the theme name already exists, install is skipped unless plugin metadata state is `updated`.
- On `updated`, host skips rewrite when tracked `mtime`/`size` is unchanged.
- When a theme already exists and state is not `updated`, host can still persist theme metadata when destination already exists.
- Local plugins persist installed themes under the local `.opencode/themes` area near the plugin config source.
- Global plugins persist installed themes under the global `themes` dir.
- Invalid or unreadable theme files are ignored.

### Slots

Current host slot names:

- `app`
- `app_bottom`
- `home_logo`
- `home_prompt` with props `{ workspace_id?, ref? }`
- `home_prompt_right` with props `{ workspace_id? }`
- `session_prompt` with props `{ session_id, visible?, disabled?, on_submit?, ref? }`
- `session_prompt_right` with props `{ session_id }`
- `home_bottom`
- `home_footer`
- `sidebar_title` with props `{ session_id, title, share_url? }`
- `sidebar_content` with props `{ session_id }`
- `sidebar_footer` with props `{ session_id }`

Slot notes:

- Slot context currently exposes only `theme`.
- `api.slots.register(plugin)` returns the host-assigned slot plugin id.
- `api.slots.register(plugin)` does not return an unregister function.
- Returned ids are `pluginId`, `pluginId:1`, `pluginId:2`, and so on.
- Plugin-provided `id` is not allowed.
- The current host renders `home_logo`, `home_prompt`, and `session_prompt` with `replace`, `home_footer`, `sidebar_title`, and `sidebar_footer` with `single_winner`, and `app`, `app_bottom`, `home_prompt_right`, `session_prompt_right`, `home_bottom`, and `sidebar_content` with the slot library default mode.
- `app_bottom` is rendered in normal layout flow below the active route, while `app` is rendered afterward for global app-level UI.
- Plugins can define custom slot names in `api.slots.register(...)` and render them from plugin UI with `ui.Slot`.

### Plugin control and lifecycle

- `api.plugins.list()` returns `{ id, source, spec, target, enabled, active }[]`.
- `enabled` is the persisted desired state. `active` means the plugin is currently initialized.
- `api.plugins.activate(id)` sets `enabled=true`, persists it into KV, and initializes the plugin.
- `api.plugins.deactivate(id)` sets `enabled=false`, persists it into KV, and disposes the plugin scope.
- `api.plugins.add(spec)` trims the input and returns `false` for an empty string.
- `api.plugins.add(spec)` treats the input as the runtime plugin spec and loads it without re-reading `tui.json`.
- `api.plugins.add(spec)` no-ops when that resolved spec (or resolved plugin id) is already loaded.
- `api.plugins.add(spec)` assumes enabled and always attempts initialization (it does not consult config/KV enable state).
- `api.plugins.add(spec)` can load theme-only packages (`oc-themes` with no `./tui`) as runtime entries.
- `api.plugins.install(spec, { global? })` runs install -> manifest read -> config patch using the same helper flow as CLI install.
- `api.plugins.install(...)` returns either `{ ok: false, message, missing? }` or `{ ok: true, dir, tui }`.
- `api.plugins.install(...)` does not load plugins into the current session. Call `api.plugins.add(spec)` to load after install.
- If activation fails, the plugin can remain `enabled=true` and `active=false`.
- `api.lifecycle.signal` is aborted before cleanup runs.
- `api.lifecycle.onDispose(fn)` registers cleanup and returns an unregister function.

## Plugin metadata

`meta` passed to `tui(api, options, meta)` contains:

- `state`: `first | updated | same`
- `id`, `source`, `spec`, `target`
- npm-only fields when available: `requested`, `version`
- file-only field when available: `modified`
- `first_time`, `last_time`, `time_changed`, `load_count`, `fingerprint`

Metadata is persisted by plugin id.

- File plugin fingerprint is `target|modified`.
- npm plugin fingerprint is `target|requested|version`.
- Internal plugins get synthetic metadata with `state: "same"`.

## Runtime behavior

- Internal TUI plugins load first.
- External TUI plugins load from `tuiConfig.plugin`.
- `--pure` / `OPENCODE_PURE` skips external TUI plugins only.
- External plugin resolution and import are parallel.
- Packages with no `./tui` entrypoint and valid `oc-themes` are loaded as synthetic no-op TUI plugin modules.
- Theme-only packages loaded this way appear in `api.plugins.list()` and plugin manager rows like other external plugins.
- Packages with no `./tui` entrypoint and no valid `oc-themes` are skipped with warning.
- External plugin activation is sequential to keep command, route, and side-effect order deterministic.
- Theme auto-sync from `oc-themes` runs before plugin `tui(...)` execution and only on metadata state `first` or `updated`.
- File plugins that fail initially are retried once after waiting for config dependency installation.
- Runtime add uses the same external loader path, including the file-plugin retry after dependency wait.
- Runtime add skips duplicates by resolved spec and returns `true` when the spec is already loaded.
- Runtime install and runtime add are separate operations.
- Plugin init failure rolls back that plugin's tracked registrations and loading continues.
- TUI runtime tracks and disposes:
  - command registrations
  - route registrations
  - event subscriptions
  - slot registrations
  - explicit `lifecycle.onDispose(...)` handlers
- Cleanup runs in reverse order.
- Cleanup is awaited.
- Total cleanup budget per plugin is 5 seconds; timeout/error is logged and shutdown continues.

## Built-in plugins

- `internal:home-tips`
- `internal:sidebar-context`
- `internal:sidebar-mcp`
- `internal:sidebar-lsp`
- `internal:sidebar-todo`
- `internal:sidebar-files`
- `internal:sidebar-footer`
- `internal:plugin-manager`

Sidebar content order is currently: context `100`, mcp `200`, lsp `300`, todo `400`, files `500`.

The plugin manager is exposed as a command with title `Plugins` and value `plugins.list`.

- Keybind name is `plugin_manager`.
- Default keybind is `none`.
- It lists both internal and external plugins.
- It toggles based on `active`.
- Its own row is disabled only inside the manager dialog.
- It also exposes command `plugins.install` with title `Install plugin`.
- Inside the Plugins dialog, key `shift+i` opens the install prompt.
- Install prompt asks for npm package name.
- Scope defaults to local, and `tab` toggles local/global.
- Install is blocked until `api.state.path.directory` is available; current guard message is `Paths are still syncing. Try again in a moment.`.
- Manager install uses `api.plugins.install(spec, { global })`.
- If the installed package has no `tui` target (`tui=false`), manager reports that and does not expect a runtime load.
- `tui` target detection includes `exports["./tui"]` and valid `oc-themes`.
- If install reports `tui=true`, manager then calls `api.plugins.add(spec)`.
- If runtime add fails, TUI shows a warning and restart remains the fallback.

## Current in-repo examples

- Local smoke plugin: `.opencode/plugins/tui-smoke.tsx`
- Local vim plugin: `.opencode/plugins/tui-vim.tsx`
- Local smoke config: `.opencode/tui.json`
- Local smoke theme: `.opencode/plugins/smoke-theme.json`
