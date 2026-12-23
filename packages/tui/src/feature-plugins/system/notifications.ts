import type { Event, PermissionRequest } from "@opencode-ai/sdk/v2"
import type { TuiAttentionChoice, TuiAttentionSoundName, TuiPlugin, TuiPluginApi } from "@opencode-ai/plugin/tui"
import type { BuiltinTuiPlugin } from "../builtins"
import { getDevEcoExtensions } from "../../deveco-extensions"
import { translate } from "../../i18n"
import {
  ASYNC_PROMPT_FAILURE_KEY,
  creditExhaustion,
  isAsyncPromptFailure,
  isInternalSessionError,
} from "../../util/session-error"
import { NOTIFIER_DEFAULT_TITLE } from "../../notify"

const id = "internal:notifications"

// Sessions the server starts on its own (memory extraction, dream
// consolidation, skill review, semantic selection) are forked as top-level
// sessions, so they look exactly like a session the user opened: no parentID, a
// normal title. The server marks them in session metadata; they must stay silent
// because the user never asked for them and they finish unattended.
const BACKGROUND_AGENT_METADATA_KEY = "deveco_background_agent"

function isBackgroundSession(session: { metadata?: Record<string, unknown> } | undefined) {
  return session?.metadata?.[BACKGROUND_AGENT_METADATA_KEY] !== undefined
}

type SessionError = Extract<Event, { type: "session.error" }>["properties"]["error"]

// Credit exhaustion keeps its specific copy from the session error card; every
// other failure (including an SSE timeout) uses the generic task-failure text.
function sessionErrorKey(error: SessionError) {
  if (creditExhaustion({ error: error ?? {}, extensions: getDevEcoExtensions() })) return "session.error_credit_exhausted"
  if (isAsyncPromptFailure(error)) return ASYNC_PROMPT_FAILURE_KEY
  return "notify.task_error"
}

function notify(
  api: TuiPluginApi,
  sessionID: string | undefined,
  message: string,
  sound: TuiAttentionSoundName | false,
  notification?: false,
  extra?: { requestId: string; choices?: TuiAttentionChoice[] },
): Promise<void> {
  // The TUI already syncs the server config. Read it at delivery so plugin
  // activation never waits for a second config request.
  if (isOpencodeNotifierActive(api.state.config)) return Promise.resolve()
  const session = sessionID ? api.state.session.get(sessionID) : undefined
  if (isBackgroundSession(session)) return Promise.resolve()
  // The session title is the notification title (not the product name), so the
  // toast reads session -> state. Untitled sessions fall back to the product
  // name, mirroring the IDE plugin.
  return api.attention
    .notify({
      title: session?.title || NOTIFIER_DEFAULT_TITLE,
      message,
      notification,
      // No explicit `when`: the host applies suppress_when_focused so the
      // "don't notify while viewing this session" switch controls both channels.
      sound: sound === false ? false : { name: sound },
      hostControlled: true,
      sessionId: sessionID,
      requestId: extra?.requestId,
      choices: extra?.choices,
    })
    .then(
      () => undefined,
      (error) => console.debug("failed to send attention notification", { error }),
    )
}

// Permission and question bodies carry the concrete request next to the state
// label, so the user can tell what is blocking without switching to the TUI.
function withDetail(key: string, detail: string | undefined) {
  const label = translate(key)
  return detail ? `${label} ${detail}` : label
}

// If `@mohak34/opencode-notifier` is declared in the server config, defer all
// event-driven notifications to it — both the built-in and that plugin subscribe
// to the same SDK events, so running both would duplicate every popup/sound.
//
// DevEco Code is based on OpenCode v1, so the plugin's supported install is the
// server `plugin` field and its V1 `server()` entry is what delivers alerts.
// Its `./tui` entry is an OpenCode v2 terminal component whose work lives in a
// `setup` hook that the v1 TUI plugin contract does not run (`tui()` is a
// no-op), so a `tui.json` install must NOT suppress the built-in: deferring to
// it would leave both sides silent. The plugin registry is therefore
// deliberately not consulted.
//
// Matching is by exact final name segment (version/tag and ".git" stripped), not
// substring — `includes("opencode-notifier")` would false-positive on specs like
// "my-opencode-notifier-fork" or "opencode-notifier-test", silently disabling the
// built-in notifications while no real notifier plugin is installed.
const NOTIFIER_PLUGIN_NAME = "opencode-notifier"

// Auto-approved requests settle in a few milliseconds. One grace period keeps
// a prompt that is already gone from flashing a toast and a ping.
export const PERMISSION_GRACE_MS = 300

function isNotifierSpec(spec: unknown): boolean {
  if (typeof spec !== "string") return false
  const last = spec.split(/[/\\]/).filter(Boolean).at(-1)
  if (!last) return false
  return last.replace(/\.git$/i, "").split("@")[0] === NOTIFIER_PLUGIN_NAME
}

export function isOpencodeNotifierActive(config: {
  readonly plugin?: ReadonlyArray<string | readonly unknown[]>
}): boolean {
  const specs = config.plugin ?? []
  return specs.some((spec) => isNotifierSpec(typeof spec === "string" ? spec : spec[0]))
}

type NotifyState = {
  active: Set<string>
  errored: Set<string>
  requestSessions: Map<string, string>
}

const tui: TuiPlugin = async (api) => {
  const state: NotifyState = {
    active: new Set(),
    errored: new Set(),
    requestSessions: new Map(),
  }
  registerQuestionEvents(api, state)
  registerPermissionEvents(api, state)
  registerSessionEvents(api, state)
}

// Interrupted tools can disappear without a reply or rejection event.
function closeSessionRequests(api: TuiPluginApi, state: NotifyState, sessionID: string) {
  for (const [requestID, owner] of state.requestSessions) {
    if (owner !== sessionID) continue
    state.requestSessions.delete(requestID)
    api.attention.closeNotification?.(requestID)
  }
}

function registerQuestionEvents(api: TuiPluginApi, state: NotifyState) {
  api.event.on("question.asked", (event) => {
    if (isOpencodeNotifierActive(api.state.config) || state.requestSessions.has(event.properties.id)) return
    state.requestSessions.set(event.properties.id, event.properties.sessionID)
    // The toast carries the actual questions, not the generic dialog title, so
    // the user can answer without switching back to the TUI.
    const questions = event.properties.questions
      .map((item) => item.question?.trim())
      .filter((item): item is string => !!item)
    const detail = Array.from(new Set(questions)).join(" / ")
    void notify(
      api,
      event.properties.sessionID,
      withDetail("notify.question_required", detail || undefined),
      "question",
      undefined,
      {
        // Key the toast by the request id so question.replied/rejected can close it.
        requestId: event.properties.id,
      },
    ).then(() => {
      // The toast may have been shown after the answer arrived; the close that
      // ran then had nothing to remove.
      if (!state.requestSessions.has(event.properties.id)) api.attention.closeNotification?.(event.properties.id)
    })
  })

  api.event.on("question.replied", (event) => {
    state.requestSessions.delete(event.properties.requestID)
    api.attention.closeNotification?.(event.properties.requestID)
  })

  api.event.on("question.rejected", (event) => {
    state.requestSessions.delete(event.properties.requestID)
    api.attention.closeNotification?.(event.properties.requestID)
  })
}

function registerPermissionEvents(api: TuiPluginApi, state: NotifyState) {
  api.event.on("permission.asked", (event) => {
    const request = event.properties
    if (isOpencodeNotifierActive(api.state.config) || state.requestSessions.has(request.id)) return
    state.requestSessions.set(request.id, request.sessionID)
    void notifyPermission(api, state, request)
  })

  api.event.on("permission.replied", (event) => {
    state.requestSessions.delete(event.properties.requestID)
    api.attention.closeNotification?.(event.properties.requestID)
  })
}

function registerSessionEvents(api: TuiPluginApi, state: NotifyState) {
  api.event.on("session.deleted", (event) => {
    const sessionID = event.properties.info.id
    closeSessionRequests(api, state, sessionID)
    state.active.delete(sessionID)
    state.errored.delete(sessionID)
  })

  api.event.on("session.status", (event) => {
    const sessionID = event.properties.sessionID
    const status = event.properties.status.type
    if (status === "busy" || status === "retry") {
      state.active.add(sessionID)
      state.errored.delete(sessionID)
      return
    }

    if (status !== "idle") return
    closeSessionRequests(api, state, sessionID)
    if (!state.active.has(sessionID)) return
    state.active.delete(sessionID)

    if (state.errored.has(sessionID)) {
      state.errored.delete(sessionID)
      return
    }

    const session = api.state.session.get(sessionID)
    // Subagent completions are sound-only: parallel agents finish in bursts
    // while their parent keeps running, so a popup per completion would be
    // noise. The user doc promises exactly this.
    if (session?.parentID) {
      void notify(api, sessionID, translate("notify.task_done"), "subagent_done", false)
      return
    }
    void notify(api, sessionID, translate("notify.task_done"), "done")
  })

  api.event.on("session.error", (event) => {
    const sessionID = event.properties.sessionID
    if (!sessionID) return
    // Automatic compaction can recover from overflow and continue the same turn.
    if (event.properties.terminal === false) return
    closeSessionRequests(api, state, sessionID)
    if (!state.active.has(sessionID)) return
    // Mark it errored even when suppressed: a failed internal turn must not chime
    // "Session done" on the idle that follows.
    state.errored.add(sessionID)
    if (isInternalSessionError(event.properties)) return
    // A cancelled turn is not a failure to report: the IDE plugin also ignores
    // it, so pressing ESC never raises an error toast.
    if (event.properties.error?.name === "MessageAbortedError") return
    // Like completions, subagent failures are sound-only.
    if (api.state.session.get(sessionID)?.parentID) {
      void notify(api, sessionID, translate(sessionErrorKey(event.properties.error)), "error", false)
      return
    }
    void notify(api, sessionID, translate(sessionErrorKey(event.properties.error)), "error")
  })
}

// Auto-approved requests resolve within a few milliseconds. Waiting one grace
// period before alerting keeps a prompt that is already gone from flashing a
// toast and a ping, which is the most common false positive for this event.
async function notifyPermission(api: TuiPluginApi, state: NotifyState, request: PermissionRequest) {
  await new Promise((resolve) => setTimeout(resolve, PERMISSION_GRACE_MS))
  // Replied, rejected or superseded while waiting: nothing is blocking the user.
  if (!state.requestSessions.has(request.id)) return
  if (!(await isPermissionPending(api, request))) {
    state.requestSessions.delete(request.id)
    return
  }
  if (!state.requestSessions.has(request.id)) return
  const prompt = permissionPrompt(request)
  await notify(api, request.sessionID, prompt.message, "permission", undefined, {
    requestId: request.id,
    choices: prompt.choices,
  })
  // The request can still be answered while the focus probe is in flight.
  // That close had no toast to remove, so remove the entry that exists now.
  if (!state.requestSessions.has(request.id)) api.attention.closeNotification?.(request.id)
}

// Leave room for the entire rule in a compact banner, well below the host's
// 240-character truncation limit. Windows controls the final line wrapping.
const PERMISSION_PREVIEW_WIDTH = 96

function permissionReview() {
  return {
    message: translate("notify.permission_review"),
    choices: [{ id: "details", label: translate("dialog.action_view_detail") }],
  }
}

function permissionChoices(rule: string | undefined) {
  return [
    { id: "once", label: translate("dialog.allow_once") },
    ...(rule ? [{ id: "always", label: translate("dialog.allow_always") }] : []),
    { id: "reject", label: translate("dialog.reject") },
  ]
}

function permissionPreviewMessage(request: PermissionRequest, shell: boolean, detail: string) {
  return withDetail("notify.permission_required", `${shell ? "$" : request.permission} ${detail}`)
}

function permissionTarget(request: PermissionRequest) {
  const command = request.metadata?.command
  if (request.permission === "bash") {
    return typeof command === "string" && command.trim() ? command : request.patterns[0]
  }
  const description = request.metadata?.description
  if (request.permission === "task" && typeof description === "string" && description.trim()) return description
  return request.patterns[0] ?? (typeof description === "string" ? description : undefined)
}

// Hide the whole preview for common credential arguments and control characters.
// Redacting a substring could leave a misleading command next to an allow button.
function needsPrivateReview(text: string) {
  if (/[\p{Cc}\p{Cf}\p{Zl}\p{Zp}]/u.test(text)) return true
  if (/pass(word|wd|phrase)|token|secret|(?:api|private|access)[-_]?key|authorization|bearer|cookie|credential/i.test(text)) {
    return true
  }
  if (/(?:^|\s)["']?(?:-[pPuUH]|--(?:auth|user|pass|pwd|key|header|proxy-user)\b)/.test(text)) return true
  if (/\b(?:REDISCLI|VALKEYCLI|KEYDBCLI)_AUTH=/i.test(text)) return true
  // Short options can be harmless on other tools (ls -a, curl -k).
  if (/\b(?:redis|valkey|keydb)-cli\b/i.test(text) && /\s["']?-a/.test(text)) return true
  if (/\bcurl\b/i.test(text) && /\s["']?-b/.test(text)) return true
  if (/\bopenssl\b/i.test(text) && /\s["']?-(?:k|pass(?:in|out)?)\b/.test(text)) return true
  return /:\/\/[^\s/]*@|[?&]\w+=|[\w-]{32,}|\b\w*(?:PASS|PWD|KEY)=/i.test(text)
}

// A failed lookup must fail open: an unreported permission blocks the session.
// The server's pending map is per instance, so the lookup has to name the
// request's directory/workspace; the TUI's default location only sees its own.
async function isPermissionPending(api: TuiPluginApi, request: PermissionRequest) {
  const session = api.state.session.get(request.sessionID)
  // Without a location an empty result proves nothing about this request.
  if (!session || (!session.directory && !session.workspaceID)) return true
  try {
    const { data } = await api.client.permission.list({
      directory: session.directory,
      workspace: session.workspaceID,
    })
    if (!Array.isArray(data)) return true
    return data.some((item) => item.id === request.id)
  } catch {
    return true
  }
}

function permissionPrompt(request: PermissionRequest) {
  const review = permissionReview()
  if (request.patterns.length > 1 || request.always.length > 1) return review

  const shell = request.permission === "bash"
  const detail = permissionTarget(request)
  const rule = request.always[0]
  if (!detail?.trim() || (request.always.length > 0 && !rule?.trim())) return review
  if (shell && /[;&|<>`$()]/.test(detail)) return review
  if (needsPrivateReview(detail) || (rule && needsPrivateReview(rule))) return review
  if (rule && (rule.length > PERMISSION_PREVIEW_WIDTH || Bun.stringWidth(rule) > PERMISSION_PREVIEW_WIDTH)) return review

  const message = permissionPreviewMessage(request, shell, detail)
  if (message.length > PERMISSION_PREVIEW_WIDTH || Bun.stringWidth(message) > PERMISSION_PREVIEW_WIDTH) return review
  return { message, choices: permissionChoices(rule) }
}

const plugin: BuiltinTuiPlugin = {
  id,
  tui,
}

export default plugin
