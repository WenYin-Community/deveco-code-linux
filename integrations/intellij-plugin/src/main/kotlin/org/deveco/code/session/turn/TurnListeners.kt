package org.deveco.code.session.turn

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.util.messages.MessageBusConnection
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.SessionContext
import org.deveco.code.session.SessionStorage
import org.deveco.code.session.model.conversation.ActivityResult
import org.deveco.code.session.model.conversation.CREDIT_INSUFFICIENT_ERROR_TYPE
import org.deveco.code.session.model.conversation.ConversationInput
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.localizedCreditExhaustedError
import org.deveco.code.session.model.prompt.promptMimeType
import org.deveco.code.session.model.prompt.promptName

internal class TurnStatusListener(private val context: SessionContext, connection: MessageBusConnection) :
    TurnEventListener {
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
                }
            }
        }
    }
}

internal class TurnTitleListener(
    private val context: SessionContext,
    private val promptSent: (String, String?) -> Unit,
    connection: MessageBusConnection,
) : TurnEventListener {
    init {
        connection.subscribeTurnEvents(this)
    }

    override fun onTurnEvent(event: TurnEvent) {
        if (event is TurnEvent.Started && event.sessionId == context.sessionId) {
            val conversation = context.conversation
            if (!conversation.isFirstUserActivity(event.activityId)) {
                promptSent(event.sessionId, null)
                return
            }
            if (!SessionStorage.customTitle(context.project, context.sessionId).isNullOrBlank()) {
                promptSent(event.sessionId, null)
                return
            }
            val anchorId = conversation.activity(event.activityId)?.userAnchorId
            val user = anchorId?.let(conversation::message) as? ConversationItem.User
            val titleText = user?.text
                ?.trim()
                .orEmpty()
                .ifBlank {
                    user?.attachments
                        ?.joinToString(", ") { it.promptName().orEmpty() }
                        .orEmpty()
                }
            val title = titleText
                .takeIf { it.isNotEmpty() }
                ?.let { if (it.length > MAX_TITLE_LEN) it.take(MAX_TITLE_LEN) + "..." else it }
            promptSent(event.sessionId, title)
        }
    }
}

internal class TurnNoResponseListener(
    private val context: SessionContext,
    connection: MessageBusConnection,
    private val selectedModelId: () -> String?,
    private val selectedProviderId: () -> String?,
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
        if ((event.result as? ActivityResult.Failed)?.error?.type == CREDIT_INSUFFICIENT_ERROR_TYPE) return
        val items = context.conversation.activity(event.activityId)?.items ?: return
        val answerText = items.any {
            it is ConversationItem.Assistant.Text && it.text.isNotBlank()
        }
        if (event.result == ActivityResult.Completed && answerText) return
        val hasAgentOrTool = items.any {
            it is ConversationItem.Assistant.Text || it is ConversationItem.Assistant.ToolItem
        }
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
                if (creditMessage != null) {
                    appendCreditError(
                        event.activityId,
                        creditMessage.takeIf { it.isNotBlank() && localizedCreditExhaustedError(it) == null },
                    )
                    return@updateUi
                }
                if (event.result is ActivityResult.Failed) return@updateUi
                if (hasAgentOrTool) return@updateUi
                val input = items.asReversed()
                    .filterIsInstance<ConversationItem.User>()
                    .firstOrNull()
                    ?.input
                    ?: return@updateUi
                appendNoResponseMessage(input)
            }
        }
    }

    // Only the built-in model runs through the Huawei credit gateway, so a
    // third-party turn can never end in credit exhaustion. The provider is read
    // at turn settle time, before the read-back, so a mid-turn model switch
    // cannot skew the gate.
    private fun turnEndedInCreditExhaustion(userMessageId: String?): String? {
        if (!selectedProviderId().equals("deveco", ignoreCase = true)) return null
        val error = runCatching {
            context.acp.lastAssistantCreditError(context.sessionId, expectedParentId = userMessageId)
        }.getOrElse { failure ->
            log.debug("Credit read-back failed for session ${context.sessionId}", failure)
            null
        }
        // The live read-back always carries the structured gateway type; matching
        // the raw text too would let a third-party quota error that merely
        // mentions credits render the Huawei credit card.
        return error?.takeIf { it.first == CREDIT_INSUFFICIENT_ERROR_TYPE }?.second
    }

    private fun appendNoResponseMessage(input: ConversationInput) {
        val hasAttachments = input.prompt.attachmentParts.isNotEmpty()
        val model = selectedModelId()
        val modelInfo = model?.let { " (model: $it)" } ?: " (no model selected)"
        log.debug(
            "Prompt produced no agent/tool output, sessionId=${context.sessionId}, " +
                "hasAttachments=$hasAttachments, " +
                "MIMEs=${input.prompt.contextParts.joinToString(",") { it.promptMimeType().orEmpty() }}, " +
                "model=$model",
        )
        val message = if (hasAttachments) {
            MyMessageBundle.message(
                "session.error.noResponseWithAttachments",
                input.prompt.contextParts
                    .joinToString(", ") { it.promptMimeType().orEmpty().ifBlank { "-" } },
            ) + modelInfo
        } else {
            MyMessageBundle.message("session.error.noResponsePlain") + modelInfo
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

private const val MAX_TITLE_LEN = 50
