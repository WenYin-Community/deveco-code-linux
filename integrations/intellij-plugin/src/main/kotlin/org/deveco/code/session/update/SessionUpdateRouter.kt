package org.deveco.code.session.update

import com.agentclientprotocol.model.ContentBlock
import com.agentclientprotocol.model.SessionConfigOption
import com.agentclientprotocol.model.SessionUpdate
import com.intellij.openapi.diagnostic.Logger
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import org.deveco.code.acp.AcpSessionUpdate
import org.deveco.code.session.model.conversation.ActivityError

/**
 * A terminal failure the stream already rendered, with the id of the assistant
 * message it belongs to. A live `session.error` carries a synthetic
 * `error-<eventId>` id that can only dedupe, never attribute a durable
 * assistant message; replay carries the real assistant message id.
 */
internal data class TerminalTurnError(val messageId: String, val error: ActivityError)

internal class SessionUpdateRouter(
    private val sessionId: () -> String,
    private val queue: SessionUpdateQueue,
    private val onLiveTurnEvent: () -> Unit,
    private val isSessionLoading: () -> Boolean,
    private val isPrompting: () -> Boolean,
    private val isServerTurn: () -> Boolean,
    private val isStopped: () -> Boolean,
    private val finishThought: () -> Unit,
    private val resetAnonymousUserReplay: () -> Unit,
    private val onAgentMessage: (SessionUpdate.AgentMessageChunk) -> Unit,
    private val onTerminalTurnError: (TerminalTurnError) -> Boolean,
    private val onUnownedTerminalError: (TerminalTurnError) -> Unit,
    private val onUserMessage: (SessionUpdate.UserMessageChunk) -> Unit,
    private val onEditAdmission: (String) -> Unit,
    private val onThought: (SessionUpdate.AgentThoughtChunk) -> Unit,
    private val onToolCall: (SessionUpdate) -> Unit,
    private val applyCurrentMode: (String) -> Unit,
    private val updateConfigOptions: (List<SessionConfigOption>) -> Unit,
    private val acceptAvailableCommands: (SessionUpdate.AvailableCommandsUpdate) -> Unit,
    private val handleUsageUpdate: (Long, Long) -> Unit,
    private val reportOrderingWarning: (String) -> Unit,
    private val onOutOfWindowMessage: () -> Unit,
    private val log: Logger = Logger.getInstance(SessionUpdateRouter::class.java),
) {
    fun accept(notification: AcpSessionUpdate) {
        // Filter on the ACP notification thread so another session's events
        // never consume this session's ordered UI queue.
        if (notification.sessionId.value != sessionId()) return
        queue.enqueue {
            onLiveTurnEvent()
            route(notification.update)
        }
    }

    private fun route(update: SessionUpdate) {
        if (update is SessionUpdate.SessionInfoUpdate) {
            val meta = update._meta as? JsonObject
            val deveco = meta?.get("deveco") as? JsonObject
            val admission = (deveco?.get("admission") as? JsonPrimitive)?.contentOrNull
                ?.takeIf { it.isNotBlank() }
            if (admission != null) onEditAdmission(admission)
            return
        }
        // A terminal failure is never dropped by the window filters below: it
        // settles an active turn, or the unowned path decides how to surface
        // it. Replay carries the real assistant message id, so attribution
        // must not depend on the turn being live.
        val terminalError = (update as? SessionUpdate.AgentMessageChunk)?.let(::terminalError)
        if (terminalError != null) {
            finishThought()
            resetAnonymousUserReplay()
            if (!onTerminalTurnError(terminalError)) {
                // No active turn accepted it. Dropping the result here would
                // leave the failure invisible, so the unowned path decides
                // between durable attribution and a session-level notice.
                log.warn(
                    "Terminal turn error not owned by an active turn: " +
                        "sessionId=${sessionId()}, messageId=${terminalError.messageId}, " +
                        "errorName=${terminalError.error.name}",
                )
                onUnownedTerminalError(terminalError)
            }
            return
        }
        // During backend load, historical config, mode, command, and usage
        // updates are applied inline. Message-producing events fall through so
        // replay still populates the conversation.
        if (isSessionLoading()) {
            when (update) {
                is SessionUpdate.CurrentModeUpdate -> {
                    applyCurrentMode(update.currentModeId.value)
                    return
                }

                is SessionUpdate.ConfigOptionUpdate -> {
                    updateConfigOptions(update.configOptions)
                    return
                }

                is SessionUpdate.AvailableCommandsUpdate -> {
                    acceptAvailableCommands(update)
                    return
                }

                is SessionUpdate.UsageUpdate -> {
                    handleUsageUpdate(update.used, update.size)
                    return
                }

                is SessionUpdate.AgentMessageChunk,
                is SessionUpdate.UserMessageChunk,
                is SessionUpdate.AgentThoughtChunk,
                is SessionUpdate.ToolCall,
                is SessionUpdate.ToolCallUpdate,
                -> Unit

                else -> return
            }
        } else if (!isPrompting() && !isServerTurn() && !isStopped()) {
            // A message event outside replay/turn is not live output the
            // transcript can place by arrival. Appending it here pins it to
            // the tail (e.g. all USER bubbles sinking below every AGENT
            // reply), so drop it and let the durable snapshot re-project the
            // timeline in server order instead. Server-driven turns are live
            // and must keep streaming through the normal path below.
            when (update) {
                is SessionUpdate.AgentMessageChunk,
                is SessionUpdate.UserMessageChunk,
                is SessionUpdate.AgentThoughtChunk,
                is SessionUpdate.ToolCall,
                is SessionUpdate.ToolCallUpdate,
                -> {
                    reportOrderingWarning(
                        "Message event outside replay/turn: ${update::class.java.simpleName} " +
                            "for sessionId=${sessionId()} — replay ordering contract may be violated",
                    )
                    onOutOfWindowMessage()
                    return
                }

                else -> Unit
            }
        }

        // After stop, queued message events must not append content below the
        // interrupted turn's action bar. Usage updates still apply because they
        // can legitimately report partial billing.
        if (isStopped()) {
            when (update) {
                is SessionUpdate.AgentMessageChunk,
                is SessionUpdate.AgentThoughtChunk,
                is SessionUpdate.UserMessageChunk,
                is SessionUpdate.ToolCall,
                is SessionUpdate.ToolCallUpdate,
                -> {
                    log.info(
                        "onSessionUpdate STOPPED: dropping ${update::class.java.simpleName} " +
                            "for sessionId=${sessionId()}",
                    )
                    return
                }

                else -> Unit
            }
        }

        if (update is SessionUpdate.AgentMessageChunk ||
            update is SessionUpdate.UserMessageChunk ||
            update is SessionUpdate.ToolCall
        ) {
            finishThought()
        }
        when (update) {
            is SessionUpdate.AgentMessageChunk -> {
                resetAnonymousUserReplay()
                onAgentMessage(update)
            }

            is SessionUpdate.UserMessageChunk -> onUserMessage(update)

            is SessionUpdate.AgentThoughtChunk -> {
                resetAnonymousUserReplay()
                onThought(update)
            }

            is SessionUpdate.ToolCall -> {
                resetAnonymousUserReplay()
                onToolCall(update)
            }

            is SessionUpdate.ToolCallUpdate -> {
                resetAnonymousUserReplay()
                onToolCall(update)
            }

            is SessionUpdate.CurrentModeUpdate -> applyCurrentMode(update.currentModeId.value)

            is SessionUpdate.AvailableCommandsUpdate -> acceptAvailableCommands(update)

            is SessionUpdate.UsageUpdate -> handleUsageUpdate(update.used, update.size)

            else -> Unit
        }
    }

    /**
     * A mirrored `session.error` chunk. Everything on this path is terminal —
     * retries are exhausted or the error is not retryable — so the turn can
     * settle now instead of waiting for the prompt RPC to return.
     */
    private fun terminalError(update: SessionUpdate.AgentMessageChunk): TerminalTurnError? {
        val error = (update._meta as? JsonObject)?.get("error") as? JsonObject ?: return null
        val name = (error["name"] as? JsonPrimitive)?.contentOrNull
        val message = (update.content as? ContentBlock.Text)?.text?.takeIf { it.isNotBlank() }
            ?: (error["message"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: name
            ?: "unknown error"
        return TerminalTurnError(
            messageId = update.messageId?.value.orEmpty(),
            error = ActivityError(
                name = name,
                message = message,
                type = (error["type"] as? JsonPrimitive)?.contentOrNull,
                statusCode = error.numericStatusCode(),
            ),
        )
    }

    /** `intOrNull` also parses a quoted value, so a JSON string stays unknown. */
    private fun JsonObject.numericStatusCode(): Int? =
        (this["statusCode"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
}
