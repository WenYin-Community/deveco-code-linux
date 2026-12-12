import { describe, expect, test } from "bun:test"
import Notifications, { PERMISSION_GRACE_MS } from "../../../../src/feature-plugins/system/notifications"
import { changeLanguage, translate } from "../../../../src/i18n"
import type { Event, PermissionRequest, QuestionRequest, Session } from "@opencode-ai/sdk/v2"
import type { TuiAttentionNotifyInput, TuiPluginApi } from "@opencode-ai/plugin/tui"
import { createTuiPluginApi } from "../../../fixture/tui-plugin"

interface PermissionLookupState {
  pending: Set<string>
  owners: Map<string, string>
  lookups: Array<{ directory?: string; workspace?: string } | undefined>
  lookupFails: boolean
  lookupMalformed: boolean
  beforeLookupReturns?: () => void
}

function makeSessions(): Record<string, Session> {
  const session = (
    id: string,
    title: string,
    parentID?: string,
    location?: { directory?: string; workspaceID?: string },
  ): Session => ({
    id,
    title,
    slug: id,
    projectID: "project",
    directory: location?.directory ?? "/workspace",
    ...(location?.workspaceID && { workspaceID: location.workspaceID }),
    ...(parentID && { parentID }),
    version: "0.0.0-test",
    time: { created: 0, updated: 0 },
  })
  return {
    session: session("session", "Demo session"),
    subagent: session("subagent", "Subagent session", "session"),
    abort: session("abort", "Abort session"),
    timeout: session("timeout", "Timeout session"),
    other: session("other", "Worktree session", undefined, { directory: "/worktree", workspaceID: "wrk-2" }),
  }
}

function makeClient(state: PermissionLookupState, sessions: Record<string, Session>) {
  return {
    permission: {
      async list(query?: { directory?: string; workspace?: string }) {
        state.lookups.push(query)
        if (state.lookupFails) throw new Error("lookup failed")
        // A shape the SDK never promises still has to fail open: the caller
        // must not suppress an alert it cannot disprove.
        if (state.lookupMalformed) return { data: {} }
        // The server only returns requests owned by the instance the query
        // routes to. Model that so a query without a location cannot see a
        // request raised by another directory/workspace.
        const result = {
          data: [...state.pending]
            .filter((id) => {
              const session = sessions[state.owners.get(id) ?? ""]
              if (!session) return true
              return (
                query?.directory === session.directory &&
                (query?.workspace ?? undefined) === (session.workspaceID ?? undefined)
              )
            })
            .map((id) => permission(id, state.owners.get(id))),
        }
        state.beforeLookupReturns?.()
        return result
      },
    },
  }
}

function makeEventSubscription(handlers: Map<Event["type"], ((event: Event) => void)[]>) {
  return {
    on: <Type extends Event["type"]>(type: Type, handler: (event: Extract<Event, { type: Type }>) => void) => {
      const list = handlers.get(type) ?? []
      const wrapped = handler as (event: Event) => void
      list.push(wrapped)
      handlers.set(type, list)
      return () => {
        handlers.set(
          type,
          (handlers.get(type) ?? []).filter((item) => item !== wrapped),
        )
      }
    },
  }
}

function makeHarness(
  notifications: TuiAttentionNotifyInput[],
  closures: string[],
  state: PermissionLookupState,
  emit: (event: Event) => void,
) {
  return {
    notifications,
    closures,
    lookups: state.lookups,
    emit,
    failLookup() {
      state.lookupFails = true
    },
    malformLookup() {
      state.lookupMalformed = true
    },
    beforeLookupReturns(callback: () => void) {
      state.beforeLookupReturns = callback
    },
    askPermission(id: string, sessionID = "session", overrides: Partial<PermissionRequest> = {}) {
      state.pending.add(id)
      state.owners.set(id, sessionID)
      emit({
        id: `permission-asked-${id}`,
        type: "permission.asked",
        properties: permission(id, sessionID, overrides),
      })
    },
    replyPermission(id: string, sessionID = "session") {
      state.pending.delete(id)
      state.owners.delete(id)
      emit({
        id: `permission-replied-${id}`,
        type: "permission.replied",
        properties: { sessionID, requestID: id, reply: "once" },
      })
    },
  }
}

async function setup() {
  const notifications: TuiAttentionNotifyInput[] = []
  const closures: string[] = []
  const handlers = new Map<Event["type"], ((event: Event) => void)[]>()
  const sessions = makeSessions()
  const state: PermissionLookupState = {
    pending: new Set(),
    owners: new Map(),
    lookups: [],
    lookupFails: false,
    lookupMalformed: false,
  }

  await Notifications.tui(
    createTuiPluginApi({
      client: makeClient(state, sessions) as unknown as TuiPluginApi["client"],
      attention: {
        async notify(input) {
          notifications.push(input)
          return { ok: true, notification: true, sound: true }
        },
        closeNotification(requestId) {
          closures.push(requestId)
        },
      },
      event: makeEventSubscription(handlers),
      state: {
        session: {
          get: (sessionID: string) => sessions[sessionID],
        },
      },
    }),
    undefined,
    {} as never,
  )

  const emit = (event: Event) => {
    for (const handler of handlers.get(event.type) ?? []) handler(event)
  }

  return makeHarness(notifications, closures, state, emit)
}

// The permission path waits out its grace before alerting, so assertions have
// to outlive it.
function settlePermission() {
  return new Promise((resolve) => setTimeout(resolve, PERMISSION_GRACE_MS + 150))
}

function question(id: string, sessionID = "session", text?: string): QuestionRequest {
  return {
    id,
    sessionID,
    questions: text ? [{ question: text, header: "Confirm", options: [] }] : [],
  }
}

function permission(
  id: string,
  sessionID = "session",
  overrides: Partial<PermissionRequest> = {},
): PermissionRequest {
  return {
    id,
    sessionID,
    permission: "edit",
    patterns: ["src/index.ts"],
    metadata: {},
    always: [],
    ...overrides,
  }
}

// The plugin always sends the whole payload shape (explicit undefineds for the
// fields that do not apply), so expectations name every key here once instead
// of repeating the constant keys in each case.
function notifyInput(
  overrides: Partial<TuiAttentionNotifyInput> & Pick<TuiAttentionNotifyInput, "title" | "message">,
): TuiAttentionNotifyInput {
  return {
    notification: undefined,
    hostControlled: true,
    sessionId: "session",
    requestId: undefined,
    choices: undefined,
    ...overrides,
  }
}

const questionNotification = notifyInput({
  title: "Demo session",
  requestId: "question-1",
  message: "Please answer the question:",
  sound: { name: "question" },
})

const permissionNotification = notifyInput({
  title: "Demo session",
  message: "Permission required: edit src/index.ts",
  requestId: "permission-1",
  choices: [
    { id: "once", label: "Allow once" },
    { id: "reject", label: "Reject" },
  ],
  sound: { name: "permission" },
})

const doneNotification = notifyInput({
  title: "Demo session",
  message: "Task completed",
  sound: { name: "done" },
})

const errorNotification = notifyInput({
  title: "Demo session",
  message: "Task failed. Check your network connection or provider configuration and retry.",
  sound: { name: "error" },
})

describe("internal notifications TUI plugin", () => {
  test("notifies for question and permission requests with host-controlled channels", async () => {
    const harness = await setup()

    harness.emit({ id: "event-1", type: "question.asked", properties: question("question-1") })
    harness.askPermission("permission-1")
    await settlePermission()

    expect(harness.notifications).toEqual([questionNotification, permissionNotification])
  })

  test("carries the concrete question and permission target in the body", async () => {
    const harness = await setup()

    harness.emit({ id: "event-1", type: "question.asked", properties: question("question-1", "session", "Which file?") })
    harness.askPermission("permission-1", "session", {
      permission: "bash",
      patterns: ["git status"],
      metadata: { description: "Inspect status", command: "git status --short" },
    })
    await settlePermission()

    expect(harness.notifications).toEqual([
      notifyInput({
        title: "Demo session",
        requestId: "question-1",
        message: "Please answer the question: Which file?",
        sound: { name: "question" },
      }),
      notifyInput({
        title: "Demo session",
        message: "Permission required: $ git status --short",
        requestId: "permission-1",
        choices: [
          { id: "once", label: "Allow once" },
          { id: "reject", label: "Reject" },
        ],
        sound: { name: "permission" },
      }),
    ])
  })

  test("falls back to the product name when a session has no title", async () => {
    const harness = await setup()

    harness.emit({
      id: "event-1",
      type: "question.asked",
      properties: question("question-1", "untitled"),
    })

    expect(harness.notifications).toEqual([
      notifyInput({
        title: "DevEco Code",
        sessionId: "untitled",
        requestId: "question-1",
        message: "Please answer the question:",
        sound: { name: "question" },
      }),
    ])
  })

  test("dedupes pending questions until they are resolved", async () => {
    const harness = await setup()

    harness.emit({ id: "event-1", type: "question.asked", properties: question("question-1") })
    harness.emit({ id: "event-2", type: "question.asked", properties: question("question-1") })
    harness.emit({
      id: "event-3",
      type: "question.replied",
      properties: { sessionID: "session", requestID: "question-1", answers: [] },
    })
    harness.emit({ id: "event-4", type: "question.asked", properties: question("question-1") })

    expect(harness.notifications).toEqual([questionNotification, questionNotification])
  })

  test("stays silent for a permission answered inside the grace period", async () => {
    const harness = await setup()

    harness.askPermission("permission-1")
    harness.replyPermission("permission-1")
    await settlePermission()

    expect(harness.notifications).toEqual([])
  })

  test("notifies once for a permission asked repeatedly while still pending", async () => {
    const harness = await setup()

    harness.askPermission("permission-1")
    harness.emit({ id: "event-2", type: "permission.asked", properties: permission("permission-1") })
    await settlePermission()

    expect(harness.notifications).toEqual([permissionNotification])
  })

  test("alerts a permission raised by a session in another instance", async () => {
    const harness = await setup()

    harness.askPermission("permission-2", "other")
    await settlePermission()

    // The lookup has to name the request's instance; the TUI's launch
    // directory only sees its own pending map.
    expect(harness.lookups.at(-1)).toEqual({ directory: "/worktree", workspace: "wrk-2" })
    expect(harness.notifications).toHaveLength(1)
  })

  test("keeps the alert when the session location is unknown", async () => {
    const harness = await setup()

    harness.askPermission("permission-3", "missing")
    await settlePermission()

    expect(harness.notifications).toHaveLength(1)
  })

  test("notifies again when the same request is asked after a reply", async () => {
    const harness = await setup()

    harness.askPermission("permission-1")
    await settlePermission()
    harness.replyPermission("permission-1")
    harness.askPermission("permission-1")
    await settlePermission()

    expect(harness.notifications).toEqual([permissionNotification, permissionNotification])
  })

  test("alerts a permission that the pending lookup cannot confirm", async () => {
    const harness = await setup()
    harness.failLookup()

    harness.askPermission("permission-1")
    await settlePermission()

    expect(harness.notifications).toEqual([permissionNotification])
  })

  test("alerts a permission when the pending lookup returns an unexpected shape", async () => {
    const harness = await setup()
    harness.malformLookup()

    harness.askPermission("permission-1")
    await settlePermission()

    expect(harness.notifications).toEqual([permissionNotification])
  })

  test("notifies when an active session becomes idle and suppresses no-op idle", async () => {
    const harness = await setup()

    harness.emit({
      id: "event-1",
      type: "session.status",
      properties: { sessionID: "session", status: { type: "idle" } },
    })
    harness.emit({
      id: "event-2",
      type: "session.status",
      properties: { sessionID: "session", status: { type: "busy" } },
    })
    harness.emit({
      id: "event-3",
      type: "session.status",
      properties: { sessionID: "session", status: { type: "idle" } },
    })

    expect(harness.notifications).toEqual([doneNotification])
  })

  test.each(["automatic", "manual", "failed"])("only notifies the final result of %s compaction", async (mode) => {
    const harness = await setup()
    const sessionID = "session"
    harness.emit({ id: "busy", type: "session.status", properties: { sessionID, status: { type: "busy" } } })
    if (mode !== "manual") {
      harness.emit({
        id: "overflow",
        type: "session.error",
        properties: {
          sessionID,
          terminal: false,
          error: { name: "ContextOverflowError", data: { message: "Context limit reached" } },
        },
      })
      expect(harness.notifications).toEqual([])
    }
    if (mode === "failed") {
      harness.emit({
        id: "failed",
        type: "session.error",
        properties: {
          sessionID,
          terminal: true,
          error: { name: "UnknownError", data: { message: "Compaction failed" } },
        },
      })
    }
    if (mode !== "failed") {
      harness.emit({ id: "compacted", type: "session.compacted", properties: { sessionID } })
      expect(harness.notifications).toEqual([])
    }
    harness.emit({ id: "idle", type: "session.status", properties: { sessionID, status: { type: "idle" } } })
    expect(harness.notifications).toEqual([mode === "failed" ? errorNotification : doneNotification])
  })

  test("treats a retry status as an active session so the following idle notifies", async () => {
    const harness = await setup()

    harness.emit({
      id: "event-1",
      type: "session.status",
      properties: { sessionID: "session", status: { type: "retry", attempt: 1, message: "retrying", next: 1_000 } },
    })
    harness.emit({
      id: "event-2",
      type: "session.status",
      properties: { sessionID: "session", status: { type: "idle" } },
    })

    expect(harness.notifications).toEqual([doneNotification])
  })

  test("uses sound-only notifications and subagent_done sound for subagent sessions", async () => {
    const harness = await setup()

    harness.emit({ id: "event-1", type: "question.asked", properties: question("question-1", "subagent") })
    harness.emit({
      id: "event-2",
      type: "session.status",
      properties: { sessionID: "subagent", status: { type: "busy" } },
    })
    harness.emit({
      id: "event-3",
      type: "session.status",
      properties: { sessionID: "subagent", status: { type: "idle" } },
    })

    expect(harness.notifications).toEqual([
      notifyInput({
        title: "Subagent session",
        sessionId: "subagent",
        requestId: "question-1",
        message: "Please answer the question:",
        sound: { name: "question" },
      }),
      notifyInput({
        title: "Subagent session",
        sessionId: "subagent",
        message: "Task completed",
        notification: false,
        sound: { name: "subagent_done" },
      }),
    ])
  })

  test("notifies session errors once and suppresses the following idle done notification", async () => {
    const harness = await setup()

    harness.emit({
      id: "event-1",
      type: "session.status",
      properties: { sessionID: "session", status: { type: "busy" } },
    })
    harness.emit({
      id: "event-2",
      type: "session.error",
      properties: { sessionID: "session", error: { name: "UnknownError", data: { message: "boom" } } },
    })
    harness.emit({
      id: "event-3",
      type: "session.status",
      properties: { sessionID: "session", status: { type: "idle" } },
    })

    expect(harness.notifications).toEqual([errorNotification])
  })

  test("suppresses an internal background failure and the idle that follows it", async () => {
    const harness = await setup()

    harness.emit({
      id: "event-1",
      type: "session.status",
      properties: { sessionID: "session", status: { type: "busy" } },
    })
    // Memory extraction fails on the same event as a user turn, but with the
    // internal flag the backend marks it as background work.
    harness.emit({
      id: "event-2",
      type: "session.error",
      properties: {
        sessionID: "session",
        error: { name: "APIError", data: { message: "余额不足，内部整合任务失败", isRetryable: false } },
        internal: true,
      },
    })
    harness.emit({
      id: "event-3",
      type: "session.status",
      properties: { sessionID: "session", status: { type: "idle" } },
    })

    // Neither the raw cloud text nor a "Session done" chime reaches the user.
    expect(harness.notifications).toEqual([])
  })

  test("localizes the async prompt admission failure instead of showing its backend text", async () => {
    const harness = await setup()

    harness.emit({
      id: "event-1",
      type: "session.status",
      properties: { sessionID: "session", status: { type: "busy" } },
    })
    // The message is the backend's English fallback; the notification must render the
    // localized copy keyed by the ref.
    harness.emit({
      id: "event-2",
      type: "session.error",
      properties: {
        sessionID: "session",
        error: {
          name: "UnknownError",
          data: { message: "prompt failed: Cause.pretty(cause) diagnostic dump", ref: "prompt_async_failed" },
        },
      },
    })

    expect(harness.notifications).toEqual([{ ...errorNotification, message: "Request failed. Check the logs for details." }])
  })

  test("ignores session errors that cannot be attributed to an active session", async () => {
    const harness = await setup()

    // No session id: nothing to attribute the failure to.
    harness.emit({
      id: "event-1",
      type: "session.error",
      properties: { error: { name: "UnknownError", data: { message: "boom" } } },
    })
    // Known session, but it never reported busy: no completion was in flight,
    // so an error here is not a user-visible failure to report.
    harness.emit({
      id: "event-2",
      type: "session.error",
      properties: { sessionID: "session", error: { name: "UnknownError", data: { message: "boom" } } },
    })

    expect(harness.notifications).toEqual([])
  })

  test("keeps aborts silent and reports model response timeouts as failures", async () => {
    const harness = await setup()

    harness.emit({
      id: "event-1",
      type: "session.status",
      properties: { sessionID: "abort", status: { type: "busy" } },
    })
    harness.emit({
      id: "event-2",
      type: "session.error",
      properties: { sessionID: "abort", error: { name: "MessageAbortedError", data: { message: "Aborted" } } },
    })
    harness.emit({
      id: "event-3",
      type: "session.status",
      properties: { sessionID: "timeout", status: { type: "busy" } },
    })
    harness.emit({
      id: "event-4",
      type: "session.error",
      properties: { sessionID: "timeout", error: { name: "UnknownError", data: { message: "SSE read timed out" } } },
    })

    // A cancelled turn raises nothing at all, matching the IDE plugin; a timeout
    // is just another failed task.
    expect(harness.notifications).toEqual([
      notifyInput({
        title: "Timeout session",
        sessionId: "timeout",
        message: "Task failed. Check your network connection or provider configuration and retry.",
        sound: { name: "error" },
      }),
    ])
  })

  test("does not offer actions for a request answered during the pending lookup", async () => {
    const harness = await setup()
    harness.beforeLookupReturns(() => harness.replyPermission("perm-1"))
    harness.askPermission("perm-1")
    await settlePermission()
    expect(harness.closures).toEqual(["perm-1"])
    expect(harness.notifications).toHaveLength(0)
  })

  test("shows the command with one-click actions", async () => {
    const harness = await setup()
    try {
      await changeLanguage("zh")
      harness.askPermission("install", "session", {
        permission: "bash",
        metadata: { command: "npm install lodash", description: "安装依赖" },
        patterns: ["npm install lodash"],
        always: ["npm install *"],
      })
      await settlePermission()
      expect(harness.notifications[0]).toMatchObject({
        message: "权限待确认： $ npm install lodash",
        choices: [
          { id: "once", label: "允许一次" },
          { id: "always", label: "始终允许" },
          { id: "reject", label: "拒绝" },
        ],
      })
    } finally {
      await changeLanguage("en")
    }
  })

  test("keeps ordinary short flags and URL queries actionable", async () => {
    const harness = await setup()
    const commands = [
      "git commit -a",
      "ls -a",
      "redis-cli ping",
      "curl -k example.org",
      "curl 'https://example.org/?status_code=200'",
      "curl 'https://example.org/?page=1'",
      "curl 'https://example.org/?q=hello&lang=zh'",
      "git show " + "0123456789abcdefabcd".repeat(2),
      "echo " + "a".repeat(47),
      "mkdir -p build",
      "git add -p",
      "python -u script.py",
      "ssh -p 2222 host",
      "curl -fsSL example.org",
      "curl -o build.zip example.org",
      "mysql -P 3306",
      "docker run -p 8080:80 web",
    ]
    commands.forEach((command) => {
      harness.askPermission(command, "session", { permission: "bash", patterns: [command], always: [] })
    })
    await settlePermission()
    expect(harness.notifications).toHaveLength(commands.length)
    for (const notification of harness.notifications) {
      expect(notification.choices?.map((choice) => choice.id)).toEqual(["once", "reject"])
    }
  })

  test("keeps short shell commands actionable when there is only one target and rule", async () => {
    const harness = await setup()
    const commands = ["git status && git diff", "cat file.txt | grep error", "echo hello > test.txt", "echo $HOME"]
    commands.forEach((command) => {
      harness.askPermission(command, "session", {
        permission: "bash",
        metadata: { command },
        patterns: [command],
        always: [command],
      })
    })
    await settlePermission()
    expect(harness.notifications).toHaveLength(commands.length)
    for (const command of commands) {
      const notification = harness.notifications.find((item) => item.requestId === command)
      expect(notification?.message).toContain(command)
      expect(notification?.choices?.map((choice) => choice.id)).toEqual(["once", "always", "reject"])
    }
  })

  test("undisplayed allow rules do not affect preview filtering or appear in the toast", async () => {
    const harness = await setup()
    const rules = ["redis-cli -a demo123 *", "git status --password abc", "git status " + "more ".repeat(20)]
    rules.forEach((rule, index) => {
      harness.askPermission(`rule-${index}`, "session", {
        permission: "bash",
        patterns: ["git status"],
        always: [rule],
      })
    })
    await settlePermission()
    expect(harness.notifications).toHaveLength(rules.length)
    for (const notification of harness.notifications) {
      expect(notification.message).toBe("Permission required: $ git status")
      expect(notification.choices?.map((choice) => choice.id)).toEqual(["once", "always", "reject"])
    }
  })

  test("offers only details when a permission cannot be safely previewed in full", async () => {
    const harness = await setup()
    const cases = [
      { metadata: { command: "git status && git push" }, patterns: ["git status", "git push"] },
      { metadata: { command: "echo ready && deploy --token abc" } },
      { metadata: { command: "git status\ngit push" } },
      { metadata: { command: "echo " + "long argument ".repeat(20) } },
      { metadata: { command: "echo " + "宽".repeat(45) } },
      { metadata: { command: "deploy --token abc", description: "Deploy" } },
      { metadata: { command: "curl 'https://example.org/?page=1&Signature=demo123'" } },
      { metadata: { command: "curl 'https://example.org/?X-Amz-Signature=demo123'" } },
      { metadata: { command: "curl 'https://example.org/?auth_code=demo123'" } },
      { metadata: { command: "curl 'https://example.org/?sid=demo123'" } },
      { metadata: { command: "curl 'https://example.org/?session_id=demo123'" } },
      { metadata: { command: "curl 'https://example.org/?code=demo123'" } },
      { metadata: { command: "curl 'https://example.org/?token=demo123'" } },
      { metadata: { command: "curl 'https://example.org/?api_key=demo123'" } },
      { metadata: { command: "curl 'https://example.org/?auth=demo123'" } },
      { metadata: { command: "curl 'https://example.org/?sig=demo123'" } },
      { metadata: { command: "curl 'https://example.org/?session=demo123'" } },
      { metadata: { command: "curl 'https://example.org/?key=demo123'" } },
      { metadata: { command: "curl -su alice:demo123 example.org" } },
      { metadata: { command: "curl -sb sid=demo123 example.org" } },
      { metadata: { command: "curl -sSH X:demo123 example.org" } },
      { metadata: { command: "curl -x proxy -U alice:demo123" } },
      { metadata: { command: "echo ok && CURL.exe -su alice:demo123" } },
      { metadata: { command: "mysql -pdemo123" } },
      { metadata: { command: "docker login -p demo123" } },
      { metadata: { command: "sshpass -p demo123 ssh host" } },
      { metadata: { command: "sqlcmd -P demo123" } },
      { metadata: { command: "deploy --user alice:demo123" } },
      { metadata: { command: "echo " + "a".repeat(48) } },
      { metadata: { command: "curl -u alice:abc example.org" } },
      { metadata: { command: "redis-cli -a demo123 ping" } },
      { metadata: { command: '"/opt/bin/redis-cli" -n 1 "-a" demo123 ping' } },
      { metadata: { command: "REDISCLI_AUTH=demo123 redis-cli ping" } },
      { metadata: { command: "DEPLOY_AUTH=demo123 deploy" } },
      { permission: "secret_tool" },
      { metadata: { command: "curl -b sid=demo123 example.org" } },
      { metadata: { command: "curl --proxy-user=alice:demo123 example.org" } },
      { metadata: { command: "openssl enc -aes-256-cbc -k demo123" } },
      { metadata: { command: "openssl rsa -passin pass:demo123" } },
      { patterns: ["valkey-cli.exe -a demo123 ping"] },
      { metadata: { command: "git clone https://alice:abc@example.org/repo" } },
      { patterns: ["git status", "git push"] },
      { patterns: [] },
      { always: ["git status *", "git push *"] },
      { always: ["  "] },
    ]
    cases.forEach((input, index) => {
      harness.askPermission(`private-${index}`, "session", {
        permission: "bash",
        patterns: ["git status"],
        ...input,
      })
    })
    await settlePermission()
    expect(harness.notifications).toHaveLength(cases.length)
    for (const notification of harness.notifications) {
      expect(notification).toMatchObject({
        sessionId: "session",
        message: "Open the session to review this permission request.",
        choices: [{ id: "details", label: "View details" }],
      })
    }
  })

  test("localizes notification messages to the current language", async () => {
    const harness = await setup()
    try {
      await changeLanguage("zh")
      harness.emit({ id: "event-1", type: "question.asked", properties: question("question-1") })
    } finally {
      // Never leave the process-wide i18next language changed for later tests.
      await changeLanguage("en")
    }
    expect(harness.notifications).toEqual([
      notifyInput({
        title: "Demo session",
        requestId: "question-1",
        message: "请回答问题:",
        sound: { name: "question" },
      }),
    ])
  })

  // Every built-in message must resolve in both catalogs: a missing key would
  // appear as a literal "notify.task_done" in an OS notification.
  test("every built-in notification message has a localized string", async () => {
    const keys = [
      "notify.task_done",
      "notify.task_error",
      "notify.permission_required",
      "notify.permission_review",
      "notify.question_required",
    ] as const
    try {
      await changeLanguage("zh")
      for (const key of keys) expect(translate(key)).not.toBe(key)
    } finally {
      await changeLanguage("en")
    }
    for (const key of keys) expect(translate(key)).not.toBe(key)
  })
})

test("idle during a permission lookup prevents a stale notification without a prior busy event", async () => {
  const harness = await setup()
  harness.beforeLookupReturns(() =>
    harness.emit({ id: "idle", type: "session.status", properties: { sessionID: "session", status: { type: "idle" } } }),
  )
  harness.askPermission("perm-1")
  await settlePermission()
  expect(harness.closures).toEqual(["perm-1"])
  expect(harness.notifications).toEqual([])
})

test("resolving a request closes its toast", async () => {
  const harness = await setup()

  harness.askPermission("perm-1")
  harness.replyPermission("perm-1")
  expect(harness.closures).toEqual(["perm-1"])

  harness.emit({ id: "question-rejected-q1", type: "question.rejected", properties: { sessionID: "session", requestID: "q-1" } })
  expect(harness.closures).toEqual(["perm-1", "q-1"])
})
