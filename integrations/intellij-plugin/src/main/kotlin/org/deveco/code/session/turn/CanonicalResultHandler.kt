package org.deveco.code.session.turn

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.util.messages.MessageBusConnection
import org.deveco.code.acp.DevEcoHttpApi
import org.deveco.code.session.SessionContext
import org.deveco.code.session.model.conversation.ActivityResult
import org.deveco.code.session.model.conversation.ActivityState
import org.deveco.code.session.replay.canonicalActivityResult
import org.deveco.code.session.replay.terminalAssistantMessage

internal class CanonicalResultHandler(
    private val context: SessionContext,
    connection: MessageBusConnection,
    private val onCanonicalUnavailable: (activityId: String, userMessageId: String?) -> Unit = { _, _ -> },
    private val retryDelay: (Long) -> Unit = Thread::sleep,
    private val log: Logger = Logger.getInstance(CanonicalResultHandler::class.java),
) : TurnEventListener {
    private val chatSession get() = context.chatSession
    private val acp get() = context.acp
    private val project get() = context.project
    private val sessionUpdateQueue get() = context.sessionUpdateQueue

    init {
        connection.subscribeTurnEvents(this)
    }

    private companion object {
        const val RETRY_ATTEMPTS = 25
        const val RETRY_DELAY_MS = 200L
    }

    override fun onTurnEvent(event: TurnEvent) {
        if (event !is TurnEvent.Settled || event.sessionId != chatSession.id) return
        if (event.refined) return
        if (!event.dispatched) return
        if (event.result == ActivityResult.Completed) return
        if (chatSession.conversation.activity(event.activityId) == null) return
        refresh(
            activityId = event.activityId,
            userMessageId = event.userMessageId,
            turnUserOrdinal = chatSession.conversation.visibleUserTurnOrdinal(event.activityId),
            fallback = event.result,
        )
    }

    private fun refresh(activityId: String, userMessageId: String?, turnUserOrdinal: Int?, fallback: ActivityResult) {
        ApplicationManager.getApplication().executeOnPooledThread {
            val canonicalMessage = awaitCanonicalMessage(activityId, userMessageId, turnUserOrdinal)
                ?: return@executeOnPooledThread
            sessionUpdateQueue.enqueue {
                if (chatSession.conversation.activity(activityId) == null) return@enqueue
                val result = canonicalActivityResult(canonicalMessage, acpFallback = fallback)
                val applied = chatSession.conversation.applyCanonicalTurnResult(
                    activityId = activityId,
                    result = result,
                    completedAt = canonicalMessage.completedAt,
                    serverMessageId = canonicalMessage.id,
                )
                // A terminal the transcript already showed rejected this read;
                // publishing it would let listeners settle a turn the UI kept.
                if (!applied) {
                    log.debug(
                        "Canonical result ignored: activity $activityId already settled, " +
                            "result=$result, sessionId=${chatSession.id}",
                    )
                    return@enqueue
                }
                project.messageBus.publishTurnEvent(
                    TurnEvent.Settled(
                        sessionId = chatSession.id,
                        activityId = activityId,
                        result = result,
                        userMessageId = userMessageId,
                        dispatched = true,
                        submittedFromComposer = false,
                        refined = true,
                    ),
                )
            }
        }
    }

    private fun awaitCanonicalMessage(
        activityId: String,
        userMessageId: String?,
        turnUserOrdinal: Int?,
    ): DevEcoHttpApi.SessionMessageTime? {
        var terminal: DevEcoHttpApi.SessionMessageTime? = null
        var attempt = 0
        while (terminal == null && attempt < RETRY_ATTEMPTS && !acp.isSessionClosed(chatSession.id)) {
            val messages = runCatching { acp.sessionMessages(chatSession.id) }
                .onFailure { log.debug("Canonical outcome fetch failed, sessionId=${chatSession.id}", it) }
                .getOrDefault(emptyList())
            terminal = terminalAssistantMessage(messages, userMessageId, turnUserOrdinal)
            if (terminal == null && attempt < RETRY_ATTEMPTS - 1) {
                runCatching { retryDelay(RETRY_DELAY_MS) }
                    .onFailure {
                        Thread.currentThread().interrupt()
                        return null
                    }
            }
            attempt++
        }
        if (terminal == null) {
            // Retries are exhausted without a durable terminal. Silence here is
            // what leaves a turn with metadata only and no visible outcome.
            log.warn(
                "Canonical outcome unavailable after $attempt attempts: " +
                    "sessionId=${chatSession.id}, activityId=$activityId, userMessageId=$userMessageId",
            )
            sessionUpdateQueue.enqueue {
                // The activity keeps its own result; a later refined read may
                // still converge, so this only makes the gap visible.
                val activity = chatSession.conversation.activity(activityId)
                if ((activity?.state as? ActivityState.Finished)?.result is ActivityResult.Incomplete) {
                    onCanonicalUnavailable(activityId, userMessageId)
                }
            }
        }
        return terminal
    }
}
