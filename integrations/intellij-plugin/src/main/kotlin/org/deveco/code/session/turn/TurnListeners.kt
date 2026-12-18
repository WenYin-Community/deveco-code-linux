package org.deveco.code.session.turn

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.util.messages.MessageBusConnection
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.SessionContext
import org.deveco.code.session.SessionStorage
import org.deveco.code.session.model.conversation.ActivityResult
import org.deveco.code.session.model.conversation.ConversationInput
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.IncompleteReason
import org.deveco.code.session.model.isCreditFailureType
import org.deveco.code.session.model.localizedCreditExhaustedError
import org.deveco.code.session.model.prompt.promptMimeType

internal class TurnStatusListener(
    private val context: SessionContext,
    connection: MessageBusConnection,
    private val onSettled: () -> Unit = {},
) : TurnEventListener {
    init {
        connection.subscribeTurnEvents(this)
    }

    override fun onTurnEvent(event: TurnEvent) {
        if (event.sessionId != context.sessionId) return
        ApplicationManager.getApplication().invokeLater {
            context.status.clearRetryNotice()
            when (event) {
                is TurnEvent.Started ->
                    context.chatSession.status.promptStarted(MyMessageBundle.message("session.status.responding"))

                is TurnEvent.Settled -> if (!event.refined) {
                    val activity = context.conversation.activity(event.activityId)
                    val turnHadOutput = activity?.items?.any(ConversationItem::hasGeneratedContent) == true
                    val retracting = event.result is ActivityResult.Cancelled &&
                        event.dispatched &&
                        !turnHadOutput
                    context.chatSession.status.promptSettled(
                        readiness = !retracting,
                        statusText = MyMessageBundle.message("session.status.connected"),
                    )
                    // Readiness is restored on the EDT; draining any queued prompt
                    // before this point is rejected by the submit guard.
                    onSettled()
                }
            }
        }
    }
}

internal class TurnPromptListener(
    private val context: SessionContext,
    private val promptSent: (String, String?) -> Unit,
    connection: MessageBusConnection,
) : TurnEventListener {
    init {
        connection.subscribeTurnEvents(this)
    }

    override fun onTurnEvent(event: TurnEvent) {
        if (event is TurnEvent.Started && event.sessionId == context.sessionId) {
            promptSent(event.sessionId, event.promptTitle)
        }
    }
}

/**
 * Durable credit message of a settled turn, or null when the failure is not a credit one.
 *
 * The provider id is deliberately absent: the structured gateway type is the same signal
 * the snapshot path trusts, so gating on `deveco` would make the IDE and the TUI disagree
 * about the same payload. Only the historical text marker would need a provider, and this
 * read-back always carries the structured type.
 */
internal fun creditReadBackMessage(error: Pair<String, String>?): String? =
    error?.takeIf { isCreditFailureType(it.first) }?.second

internal class TurnNoResponseListener(
    private val context: SessionContext,
    connection: MessageBusConnection,
    private val selectedModelId: () -> String?,
    private val appendError: (String) -> Unit,
    private val appendCreditError: (String, String?) -> Unit,
    private val log: Logger = Logger.getInstance(TurnNoResponseListener::class.java),
) : TurnEventListener {
    init {
        connection.subscribeTurnEvents(this)
    }

    override fun onTurnEvent(event: TurnEvent) {
        if (event !is TurnEvent.Settled || event.refined || event.sessionId != context.sessionId) return
        if (!event.dispatched) return
        if (event.result is ActivityResult.Cancelled) return
        if (isCreditFailureType((event.result as? ActivityResult.Failed)?.error?.type)) return
        // A 402 from the gateway ends the ACP turn normally (PromptResponse
        // arrives, no error travels the ACP wire) while the reason is persisted
        // on the backend's newest assistant message — so the only way to name
        // the cause is this HTTP read-back. The same read-back repairs a failed
        // ACP turn whose prompt error lost the structured gateway type: a
        // generic gray footer must become the credit card instead of leaving
        // both surfaces. It runs off the EDT with a 2s cap; the card lands
        // through the update queue so the turn-end UI is never delayed.
        ApplicationManager.getApplication().executeOnPooledThread {
            val creditMessage = turnEndedInCreditExhaustion(event.userMessageId)
            context.updateUi {
                // Re-read inside the callback: the pooled read-back above can
                // take seconds, and the turn may have produced output or a
                // refined terminal since this event was published.
                val items = context.conversation.activity(event.activityId)?.items ?: return@updateUi
                if (creditMessage != null) {
                    appendCreditError(
                        event.activityId,
                        creditMessage.takeIf { it.isNotBlank() && localizedCreditExhaustedError(it) == null },
                    )
                    return@updateUi
                }
                // A canonical failure already carries its own reason.
                if (event.result is ActivityResult.Failed) return@updateUi
                // One judgement for every surface: text, an error the turn
                // already shows, or a tool row all mean the turn produced output.
                if (items.any(ConversationItem::hasGeneratedContent)) return@updateUi
                val input = items.asReversed()
                    .filterIsInstance<ConversationItem.User>()
                    .firstOrNull()
                    ?.input
                    ?: return@updateUi
                appendNoResponseMessage(input, event.result)
            }
        }
    }

    // No provider gate: decision 3 makes any provider's structured credit code a DevEco
    // credit failure, and the snapshot path already trusts the same type without asking
    // which provider served the turn.
    private fun turnEndedInCreditExhaustion(userMessageId: String?): String? {
        val error = runCatching {
            context.acp.lastAssistantCreditError(context.sessionId, expectedParentId = userMessageId)
        }.getOrElse { failure ->
            log.debug("Credit read-back failed for session ${context.sessionId}", failure)
            null
        }
        return creditReadBackMessage(error)
    }

    private fun appendNoResponseMessage(input: ConversationInput, result: ActivityResult) {
        val hasAttachments = input.prompt.attachmentParts.isNotEmpty()
        val model = selectedModelId()
        val modelInfo = model?.let { " (model: $it)" } ?: " (no model selected)"
        log.debug(
            "Prompt produced no agent/tool output, sessionId=${context.sessionId}, " +
                "hasAttachments=$hasAttachments, " +
                "MIMEs=${input.prompt.contextParts.joinToString(",") { it.promptMimeType().orEmpty() }}, " +
                "model=$model",
        )
        val message = when {
            (result as? ActivityResult.Incomplete)?.reason == IncompleteReason.REFUSED ->
                MyMessageBundle.message("session.error.refused")

            hasAttachments -> MyMessageBundle.message(
                "session.error.noResponseWithAttachments",
                input.prompt.contextParts
                    .joinToString(", ") { it.promptMimeType().orEmpty().ifBlank { "-" } },
            ) + modelInfo

            else -> MyMessageBundle.message("session.error.noResponsePlain") + modelInfo
        }
        appendError(message)
    }
}

internal class TurnDurationListener(private val context: SessionContext, connection: MessageBusConnection) :
    TurnEventListener {
    init {
        connection.subscribeTurnEvents(this)
    }

    override fun onTurnEvent(event: TurnEvent) {
        if (event !is TurnEvent.Settled || event.sessionId != context.sessionId) return
        if (event.refined) return
        if (!event.dispatched) return
        val activity = context.conversation.activity(event.activityId) ?: return
        val completedAt = activity.completedAt ?: return
        if (activity.startedAt !in 1..completedAt) return
        SessionStorage.saveLastDuration(context.project, context.sessionId, completedAt - activity.startedAt)
    }
}
