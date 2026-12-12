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

// Internal forks lack a parentID. Their metadata distinguishes them from user sessions.
const BACKGROUND_AGENT_METADATA_KEY = "deveco_background_agent"

function isBackgroundSession(session: { metadata?: Record<string, unknown> } | undefined) {
  return session?.metadata?.[BACKGROUND_AGENT_METADATA_KEY] !== undefined
}

type SessionError = Extract<Event, { type: "session.error" }>["properties"]["error"]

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
  if (isOpencodeNotifierActive(api.state.config)) return Promise.resolve()
  const session = sessionID ? api.state.session.get(sessionID) : undefined
  if (isBackgroundSession(session)) return Promise.resolve()
  const title = session?.title || NOTIFIER_DEFAULT_TITLE
  // Check the complete preview before the host truncates either field.
  const review = sound === "permission" && (needsPrivateReview(title) || needsPrivateReview(message))
    ? permissionReview()
    : undefined
  return api.attention
    .notify({
      title: review ? NOTIFIER_DEFAULT_TITLE : title,
      message: review?.message ?? message,
      notification,
      sound: sound === false ? false : { name: sound },
      hostControlled: true,
      sessionId: sessionID,
      requestId: extra?.requestId,
      choices: review?.choices ?? extra?.choices,
    })
    .then(
      () => undefined,
      (error) => console.debug("failed to send attention notification", { error }),
    )
}

function withDetail(key: string, detail: string | undefined) {
  const label = translate(key)
  return detail ? `${label} ${detail}` : label
}

// @mohak34/opencode-notifier's TUI entry relies on the v2 setup hook, which this v1 host
// does not run. Only its server plugin should suppress built-in alerts.
// Match the package name exactly to avoid suppressing alerts for similarly named plugins.
const NOTIFIER_PLUGIN_NAME = "opencode-notifier"

// Give auto-approved requests time to settle before alerting.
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
        requestId: event.properties.id,
      },
    ).then(() => {
      // An answer can arrive before the backend finishes showing the toast.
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
    // Parallel subagents can finish in bursts, so only play a sound.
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
    // Suppress the following idle notification even for silent failures.
    state.errored.add(sessionID)
    if (isInternalSessionError(event.properties)) return
    if (event.properties.error?.name === "MessageAbortedError") return
    if (api.state.session.get(sessionID)?.parentID) {
      void notify(api, sessionID, translate(sessionErrorKey(event.properties.error)), "error", false)
      return
    }
    void notify(api, sessionID, translate(sessionErrorKey(event.properties.error)), "error")
  })
}

async function notifyPermission(api: TuiPluginApi, state: NotifyState, request: PermissionRequest) {
  await new Promise((resolve) => setTimeout(resolve, PERMISSION_GRACE_MS))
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
  // A reply can arrive before the toast appears. The first close may miss it,
  // so close it again once delivery completes.
  if (!state.requestSessions.has(request.id)) api.attention.closeNotification?.(request.id)
}

// Keep the displayed permission target within a compact banner.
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

// Partial redaction can make an approval misleading. Hide the entire preview instead.
function needsPrivateReview(text: string) {
  if (/[\p{Cc}\p{Cf}\p{Zl}\p{Zp}]/u.test(text)) return true
  if (/pass(word|wd|phrase)|token|secret|(?:api|private|access)[-_]?key|authorization|bearer|cookie|credential/i.test(text)) {
    return true
  }
  if (/(?:^|\s)["']?--(?:auth|user|pass|pwd|key|header|proxy-user)\b/.test(text)) return true
  // Short flags are tool-specific and case-sensitive. curl accepts clusters such as -su.
  if (/\bcurl\b/i.test(text) && /\s["']?-[a-zA-Z0-9#]*[uUHb]/.test(text)) return true
  if (/\b(?:mysql|mysqldump|mariadb|mariadb-dump|sshpass|(?:docker|podman)(?:\.exe)?\s+login)\b/i.test(text) && /\s["']?-p/.test(text)) return true
  if (/\bsqlcmd\b/i.test(text) && /\s["']?-P/.test(text)) return true
  if (/\b(?:redis|valkey|keydb)-cli\b/i.test(text) && /\s["']?-a/.test(text)) return true
  if (/\bopenssl\b/i.test(text) && /\s["']?-(?:k|pass(?:in|out)?)\b/.test(text)) return true
  if (/[?&](?:auth(?:[_-]?code)?|key|(?:[\w-]+[-_])?sig(?:nature)?|session(?:[_-]?id)?|sid|code)=/i.test(text)) return true
  return /:\/\/[^\s/]*@|[\w-]{48,}|\b\w*(?:PASS|PWD|KEY|_AUTH)=/i.test(text)
}

// Pending requests are instance-local. If the lookup fails, keep the alert.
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

  const message = permissionPreviewMessage(request, shell, detail)
  if (message.length > PERMISSION_PREVIEW_WIDTH || Bun.stringWidth(message) > PERMISSION_PREVIEW_WIDTH) return review
  return { message, choices: permissionChoices(rule) }
}

const plugin: BuiltinTuiPlugin = {
  id,
  tui,
}

export default plugin
