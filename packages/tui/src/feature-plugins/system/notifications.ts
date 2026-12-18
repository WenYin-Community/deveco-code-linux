import type { Event } from "@opencode-ai/sdk/v2"
import type { TuiAttentionSoundName, TuiPlugin, TuiPluginApi } from "@opencode-ai/plugin/tui"
import type { BuiltinTuiPlugin } from "../builtins"
import { getDevEcoExtensions } from "../../deveco-extensions"
import { translate } from "../../i18n"
import {
  ASYNC_PROMPT_FAILURE_KEY,
  creditExhaustion,
  isAsyncPromptFailure,
  isInternalSessionError,
} from "../../util/session-error"

const id = "internal:notifications"

type SessionError = Extract<Event, { type: "session.error" }>["properties"]["error"]

function notify(api: TuiPluginApi, sessionID: string | undefined, message: string, sound: TuiAttentionSoundName) {
  const session = sessionID ? api.state.session.get(sessionID) : undefined
  const isSubagent = session?.parentID !== undefined
  void api.attention.notify({

    message,

    sound: { name: sound, when: "always" },
  })
}

function sessionErrorMessage(error: SessionError) {
  if (error?.name === "MessageAbortedError") return "Session aborted"
  // The admission failure only carries an English fallback message; this channel has
  // no i18n context, so it translates by the ref's key outside the provider tree.
  if (isAsyncPromptFailure(error)) return translate(ASYNC_PROMPT_FAILURE_KEY)
  const data = error?.data
  if (!isRecordWithMessage(data)) return "Session error"
  if (data.message === "SSE read timed out") return "Model stopped responding"
  // Credit exhaustion still raises an OS notification (this channel only
  // fires when the terminal is unfocused — it is the background attention
  // path, not a popup); the conversation inline card remains the single
  // in-app entry point. The shared decision keeps this label aligned with the
  // global toast and the inline card instead of re-detecting the error here.
  if (creditExhaustion({ error, extensions: getDevEcoExtensions() })) return "Credits exhausted"
  return "Session error"
}

function isRecordWithMessage(value: unknown): value is { message: unknown } {
  return typeof value === "object" && value !== null && "message" in value
}

const tui: TuiPlugin = async (api) => {
  const active = new Set<string>()
  const errored = new Set<string>()
  const questions = new Set<string>()
  const permissions = new Set<string>()

  api.event.on("question.asked", (event) => {
    if (questions.has(event.properties.id)) return
    questions.add(event.properties.id)
    notify(api, event.properties.sessionID, "Question needs input", "question")
  })

  api.event.on("question.replied", (event) => {
    questions.delete(event.properties.requestID)
  })

  api.event.on("question.rejected", (event) => {
    questions.delete(event.properties.requestID)
  })

  api.event.on("permission.asked", (event) => {
    if (permissions.has(event.properties.id)) return
    permissions.add(event.properties.id)
    notify(api, event.properties.sessionID, "Permission needs input", "permission")
  })

  api.event.on("permission.replied", (event) => {
    permissions.delete(event.properties.requestID)
  })

  api.event.on("session.status", (event) => {
    const sessionID = event.properties.sessionID
    if (event.properties.status.type === "busy" || event.properties.status.type === "retry") {
      active.add(sessionID)
      errored.delete(sessionID)
      return
    }

    if (event.properties.status.type !== "idle") return
    if (!active.has(sessionID)) return
    active.delete(sessionID)

    if (errored.has(sessionID)) {
      errored.delete(sessionID)
      return
    }

    const session = api.state.session.get(sessionID)
    notify(api, sessionID, "Session done", session?.parentID ? "subagent_done" : "done")
  })

  api.event.on("session.error", (event) => {
    const sessionID = event.properties.sessionID
    if (!sessionID) return
    if (!active.has(sessionID)) return
    // Mark it errored even when suppressed: a failed internal turn must not chime
    // "Session done" on the idle that follows.
    errored.add(sessionID)
    if (isInternalSessionError(event.properties)) return
    notify(api, sessionID, sessionErrorMessage(event.properties.error), "error")
  })
}

const plugin: BuiltinTuiPlugin = {
  id,
  tui,
}

export default plugin
