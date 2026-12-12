import { expect, test } from "bun:test"
import type { TuiPluginApi, TuiPluginMeta } from "@opencode-ai/plugin/tui"
import plugin, { isOpencodeNotifierActive } from "../src/feature-plugins/system/notifications"
import { translate } from "../src/i18n"

test("detects @mohak34/opencode-notifier in plugin list", () => {
  expect(isOpencodeNotifierActive({ plugin: ["@mohak34/opencode-notifier@latest"] })).toBe(true)
  expect(isOpencodeNotifierActive({ plugin: ["other-plugin", "@mohak34/opencode-notifier"] })).toBe(true)
  expect(isOpencodeNotifierActive({ plugin: ["opencode-notifier"] })).toBe(true)
  expect(isOpencodeNotifierActive({ plugin: ["opencode-notifier@1.2.3"] })).toBe(true)
})

test("detects url and file path spec forms", () => {
  expect(isOpencodeNotifierActive({ plugin: ["https://github.com/mohak34/opencode-notifier"] })).toBe(true)
  expect(isOpencodeNotifierActive({ plugin: ["https://github.com/mohak34/opencode-notifier.git"] })).toBe(true)
  expect(isOpencodeNotifierActive({ plugin: ["file:../packages/opencode-notifier"] })).toBe(true)
  expect(isOpencodeNotifierActive({ plugin: ["C:\\dev\\opencode-notifier"] })).toBe(true)
})

test("names merely containing the substring do not match", () => {
  expect(isOpencodeNotifierActive({ plugin: ["my-opencode-notifier-fork"] })).toBe(false)
  expect(isOpencodeNotifierActive({ plugin: ["opencode-notifier-test"] })).toBe(false)
  expect(isOpencodeNotifierActive({ plugin: ["@scope/opencode-notifier-plus"] })).toBe(false)
  expect(isOpencodeNotifierActive({ plugin: ["https://github.com/x/opencode-notifier-fork.git"] })).toBe(false)
})

test("absent returns false", () => {
  expect(isOpencodeNotifierActive({ plugin: ["other-plugin"] })).toBe(false)
  expect(isOpencodeNotifierActive({})).toBe(false)
  expect(isOpencodeNotifierActive({ plugin: [] })).toBe(false)
})

test("tuple spec form is detected", () => {
  expect(isOpencodeNotifierActive({ plugin: [["@mohak34/opencode-notifier", { enabled: true }]] })).toBe(true)
})

interface DeliveredNotification {
  title?: string
  message: string
  sessionId?: string
  requestId?: string
  notification?: boolean | false
  sound?: unknown
  choices?: Array<{ id: string; label: string }>
}

interface FakeApiInput {
  tuiPlugins?: string[]
  serverPlugins?: string[]
  registry?: Array<{ spec: string; enabled?: boolean }>
  session?: { title?: string; metadata?: Record<string, unknown>; parentID?: string }
  /** When set, `permission.list` reports these as still pending. */
  permissions?: Array<{ id: string }>
  /** Suspends `attention.notify` after it records the request. */
  notifyGate?: Promise<void>
}

function pluginRegistry(input: FakeApiInput) {
  return {
    list: () =>
      (input.registry ?? []).map((entry) => ({
        id: entry.spec,
        source: "npm",
        spec: entry.spec,
        target: entry.spec,
        enabled: entry.enabled ?? true,
        // External plugins activate after internal ones, so the built-in sees
        // them as registered-but-inactive; the deferral check reads `enabled`.
        active: false,
      })),
  }
}

function clientApi(input: FakeApiInput) {
  return {
    // Only present when the test wants a real pending list; otherwise the
    // lookup fails and the plugin fails open, as it did before.
    ...(input.permissions
      ? { permission: { list: () => Promise.resolve({ data: input.permissions }) } }
      : {}),
  }
}

function eventApi(subscribed: string[], listeners: Map<string, Array<(event: unknown) => void>>) {
  return {
    on: (name: string, listener: (event: unknown) => void) => {
      subscribed.push(name)
      listeners.set(name, [...(listeners.get(name) ?? []), listener])
    },
  }
}

function attentionApi(
  input: FakeApiInput,
  delivered: DeliveredNotification[],
  events: string[],
  closed: string[],
) {
  return {
    notify: async (request: {
      title?: string
      message: string
      sessionId?: string
      requestId?: string
      choices?: Array<{ id: string; label: string }>
    }) => {
      delivered.push({ ...request })
      events.push("notify:start")
      if (input.notifyGate) await input.notifyGate
      events.push("notify:end")
      return { ok: true, notification: false, sound: false }
    },
    closeNotification: (requestId: string) => {
      closed.push(requestId)
      events.push(`close:${requestId}`)
    },
  }
}

function fakeApi(input: FakeApiInput) {
  const subscribed: string[] = []
  const listeners = new Map<string, Array<(event: unknown) => void>>()
  const events: string[] = []
  const closed: string[] = []
  const delivered: DeliveredNotification[] = []
  const api = {
    tuiConfig: { plugin: input.tuiPlugins ?? [] },
    plugins: pluginRegistry(input),
    client: clientApi(input),
    event: eventApi(subscribed, listeners),
    attention: attentionApi(input, delivered, events, closed),
    state: {
      get config() {
        return { plugin: input.serverPlugins ?? [] }
      },
      session: { get: () => input.session },
    },
  }
  const emit = (name: string, event: unknown) => {
    for (const listener of listeners.get(name) ?? []) listener(event)
  }
  return { api: api as unknown as TuiPluginApi, subscribed, delivered, emit, events, closed }
}

const meta = {} as TuiPluginMeta

test("subscribes immediately and respects server config synced after activation", async () => {
  const input: FakeApiInput = {}
  const { api, subscribed, emit, delivered, closed } = fakeApi(input)
  const activation = plugin.tui(api, undefined, meta)
  expect(subscribed).toContain("session.status")
  emit("session.status", { properties: { sessionID: "first", status: { type: "busy" } } })
  await activation
  emit("session.status", { properties: { sessionID: "first", status: { type: "idle" } } })
  expect(delivered).toHaveLength(1)

  input.serverPlugins = ["@mohak34/opencode-notifier"]
  emit("session.status", { properties: { sessionID: "second", status: { type: "busy" } } })
  emit("question.asked", { properties: { id: "q", sessionID: "second", questions: [] } })
  emit("session.status", { properties: { sessionID: "second", status: { type: "idle" } } })
  expect(delivered).toHaveLength(1)
  expect(closed).toEqual([])
})

test("subscribes when the server config does not declare it", async () => {
  const { api, subscribed } = fakeApi({ serverPlugins: ["other-plugin"] })
  await plugin.tui(api, undefined, meta)
  expect(subscribed).toContain("session.status")
  expect(subscribed).toContain("permission.asked")
})

test("deleting a session closes a question even if delivery finishes later", async () => {
  const gate = Promise.withResolvers<void>()
  const { api, emit, events } = fakeApi({ notifyGate: gate.promise })
  await plugin.tui(api, undefined, meta)
  emit("question.asked", { properties: { id: "q", sessionID: "s", questions: [] } })
  emit("session.deleted", { properties: { info: { id: "s" } } })
  expect(events).toEqual(["notify:start", "close:q"])
  gate.resolve()
  await until(() => events.length === 4)
  expect(events.slice(-2)).toEqual(["notify:end", "close:q"])
})

test("aborting closes only this session's requests and suppresses completion", async () => {
  const { api, emit, delivered, closed } = fakeApi({})
  await plugin.tui(api, undefined, meta)
  emit("session.status", { properties: { sessionID: "s", status: { type: "busy" } } })
  emit("question.asked", { properties: { id: "q", sessionID: "s", questions: [] } })
  emit("question.asked", { properties: { id: "other-q", sessionID: "other", questions: [] } })
  emit("permission.asked", {
    properties: { id: "p", sessionID: "s", permission: "bash", patterns: ["git status"], always: [] },
  })
  await until(() => delivered.length === 3)
  emit("session.error", { properties: { sessionID: "s", terminal: false } })
  expect(closed).toEqual([])
  emit("session.error", { properties: { sessionID: "s", error: { name: "MessageAbortedError" } } })
  expect(closed).toEqual(["q", "p"])
  emit("session.status", { properties: { sessionID: "s", status: { type: "idle" } } })
  expect(delivered).toHaveLength(3)
  expect(closed).toEqual(["q", "p"])
  emit("session.status", { properties: { sessionID: "other", status: { type: "idle" } } })
  expect(closed).toEqual(["q", "p", "other-q"])
})

test("a notifier installed through tui.json never suppresses the built-in", async () => {
  // DevEco Code is based on OpenCode v1. The package's ./tui entry is an
  // OpenCode v2 terminal component whose work lives in a `setup` hook this TUI
  // does not run, so its `tui()` is a no-op. Deferring to it would leave both
  // sides silent, so the registry must not influence the decision.
  const { api, subscribed } = fakeApi({
    tuiPlugins: ["@mohak34/opencode-notifier"],
    registry: [{ spec: "@mohak34/opencode-notifier" }],
  })
  await plugin.tui(api, undefined, meta)
  expect(subscribed).toContain("session.status")
  expect(subscribed).toContain("permission.asked")
})

test("notification title is the session name", async () => {
  const { api, delivered, emit } = fakeApi({
    serverPlugins: ["other-plugin"],
    session: { title: "Fix parser" },
  })
  await plugin.tui(api, undefined, meta)

  emit("session.status", { properties: { sessionID: "ses_1", status: { type: "busy" } } })
  emit("session.status", { properties: { sessionID: "ses_1", status: { type: "idle" } } })

  // The copy is covered by the localization tests; assert against the catalog
  // so a process-wide language change in another test file cannot fail this.
  expect(delivered).toHaveLength(1)
  expect(delivered[0]).toMatchObject({
    title: "Fix parser",
    message: translate("notify.task_done"),
    sessionId: "ses_1",
  })
})

test("an untitled session falls back to the product name", async () => {
  const { api, delivered, emit } = fakeApi({ serverPlugins: ["other-plugin"] })
  await plugin.tui(api, undefined, meta)

  emit("session.status", { properties: { sessionID: "ses_1", status: { type: "busy" } } })
  emit("session.status", { properties: { sessionID: "ses_1", status: { type: "idle" } } })

  expect(delivered).toHaveLength(1)
  expect(delivered[0]).toMatchObject({ title: "DevEco Code", message: translate("notify.task_done"), sessionId: "ses_1" })
})

test("background agent sessions stay silent", async () => {
  // Memory extraction and friends are forked as top-level sessions, so the
  // server marks them in session metadata; the TUI must not toast or ping.
  const { api, delivered, emit } = fakeApi({
    serverPlugins: ["other-plugin"],
    session: { title: "🧠 记忆提取 — x (@extraction subagent)", metadata: { deveco_background_agent: "extraction" } },
  })
  await plugin.tui(api, undefined, meta)

  emit("session.status", { properties: { sessionID: "ses_1", status: { type: "busy" } } })
  emit("session.status", { properties: { sessionID: "ses_1", status: { type: "idle" } } })
  emit("session.error", { properties: { sessionID: "ses_1", error: { name: "UnknownError", data: {} } } })

  expect(delivered).toEqual([])
})

test("permission toasts carry the request id and reply buttons", async () => {
  const { api, delivered, emit } = fakeApi({ serverPlugins: ["other-plugin"], session: { title: "S" } })
  await plugin.tui(api, undefined, meta)

  emit("permission.asked", {
    properties: {
      id: "perm-1",
      sessionID: "ses_1",
      permission: "bash",
      patterns: ["git push"],
      metadata: {},
      always: [],
    },
  })

  // notifyPermission waits out the auto-approval grace period first.
  await new Promise((resolve) => setTimeout(resolve, 400))

  expect(delivered).toHaveLength(1)
  expect(delivered[0]?.requestId).toBe("perm-1")
  expect(delivered[0]?.sessionId).toBe("ses_1")
  expect(delivered[0]?.choices?.map((choice) => choice.id)).toEqual(["once", "reject"])
})

test("a credential in the full session title hides both fields and disables quick approval", async () => {
  const { api, delivered, emit } = fakeApi({ session: { title: "Review ".repeat(10) + "a".repeat(48) } })
  await plugin.tui(api, undefined, meta)
  emit("permission.asked", {
    properties: { id: "perm-title", sessionID: "s", permission: "bash", patterns: ["git status"], always: ["git *"] },
  })
  await until(() => delivered.length === 1)
  expect(delivered[0]).toMatchObject({
    title: "DevEco Code",
    message: translate("notify.permission_review"),
    requestId: "perm-title",
    sessionId: "s",
    choices: [{ id: "details", label: translate("dialog.action_view_detail") }],
  })
})

test("permission toasts add always-allow only when a rule can be persisted", async () => {
  const { api, delivered, emit } = fakeApi({ serverPlugins: ["other-plugin"], session: { title: "S" } })
  await plugin.tui(api, undefined, meta)

  emit("permission.asked", {
    properties: {
      id: "perm-2",
      sessionID: "ses_1",
      permission: "bash",
      patterns: ["git push"],
      metadata: {},
      always: ["git push:*"],
    },
  })

  await new Promise((resolve) => setTimeout(resolve, 400))

  expect(delivered[0]?.choices?.map((choice) => choice.id)).toEqual(["once", "always", "reject"])
})

test("subagent errors are sound-only", async () => {
  const { api, delivered, emit } = fakeApi({
    serverPlugins: ["other-plugin"],
    session: { title: "child", parentID: "ses_parent" },
  })
  await plugin.tui(api, undefined, meta)

  emit("session.status", { properties: { sessionID: "ses_1", status: { type: "busy" } } })
  emit("session.error", { properties: { sessionID: "ses_1", error: { name: "UnknownError", data: {} } } })

  expect(delivered).toHaveLength(1)
  expect(delivered[0]).toMatchObject({ message: translate("notify.task_error"), notification: false })
})

test("top-level errors link to the session without actions", async () => {
  const { api, delivered, emit } = fakeApi({ serverPlugins: ["other-plugin"], session: { title: "root" } })
  await plugin.tui(api, undefined, meta)

  emit("session.status", { properties: { sessionID: "ses_1", status: { type: "busy" } } })
  emit("session.error", { properties: { sessionID: "ses_1", error: { name: "UnknownError", data: {} } } })

  expect(delivered[0]).toMatchObject({ message: translate("notify.task_error"), sessionId: "ses_1" })
  expect(delivered[0]?.choices).toBeUndefined()
})

test("closes a permission toast that was answered while it was being delivered", async () => {
  let release!: () => void
  const gate = new Promise<void>((resolve) => (release = resolve))
  const { api, delivered, emit, events } = fakeApi({
    serverPlugins: ["other-plugin"],
    session: { title: "S" },
    permissions: [{ id: "perm-1" }],
    notifyGate: gate,
  })
  await plugin.tui(api, undefined, meta)

  emit("permission.asked", {
    properties: {
      id: "perm-1",
      sessionID: "ses_1",
      permission: "bash",
      patterns: ["git push"],
      metadata: {},
      always: [],
    },
  })
  // The notification is now suspended mid-delivery, past the grace period.
  await until(() => events.includes("notify:start"))
  emit("permission.replied", { properties: { requestID: "perm-1" } })
  release()
  await until(() => events.includes("notify:end"))
  await until(() => events.filter((event) => event === "close:perm-1").length === 2)

  expect(delivered).toHaveLength(1)
  // The first close ran before the toast existed; the second must follow delivery.
  expect(events.slice(-2)).toEqual(["notify:end", "close:perm-1"])
})

async function until(check: () => boolean, timeoutMs = 2000) {
  const start = Date.now()
  while (!check()) {
    if (Date.now() - start > timeoutMs) throw new Error("timed out waiting for the notification pipeline")
    await new Promise((resolve) => setTimeout(resolve, 5))
  }
}
