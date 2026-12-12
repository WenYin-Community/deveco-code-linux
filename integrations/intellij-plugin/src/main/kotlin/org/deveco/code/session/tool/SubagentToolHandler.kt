package org.deveco.code.session.tool

import com.agentclientprotocol.model.ContentBlock
import com.agentclientprotocol.model.ToolCallContent
import com.agentclientprotocol.model.ToolCallStatus
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.util.messages.MessageBus
import org.deveco.code.acp.AcpClientService
import org.deveco.code.acp.AcpToolInputParser
import org.deveco.code.session.model.ChatSession
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.SubagentLink
import org.deveco.code.session.model.conversation.SubagentMode
import org.deveco.code.session.model.conversation.TOOL_BUS_TOPIC
import org.deveco.code.session.model.conversation.ToolBusEvent
import org.deveco.code.session.model.conversation.ToolBusListener
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.model.conversation.publishToolBusEvent
import org.deveco.code.session.model.conversation.rawOutput
import org.deveco.code.session.model.conversation.status

/** Derives subagent links and folds background completion notices into their task cards. */
internal class SubagentToolHandler(
    private val messageBus: MessageBus,
    private val service: AcpClientService,
    private val chatSession: ChatSession,
    private val currentSessionId: () -> String,
    disposable: Disposable,
    private val updateUi: (() -> Unit) -> Unit,
    private val onToolExpanded: (id: String, expanded: Boolean) -> Unit,
    private val noteSubagentDispatch: (parentSessionId: String, childSessionId: String) -> Unit,
) {
    private val log = Logger.getInstance(SubagentToolHandler::class.java)

    init {
        messageBus.connect(disposable).subscribe(
            TOOL_BUS_TOPIC,
            ToolBusListener(::handleSafely),
        )
    }

    fun mergeNotification(text: String) {
        val wrapper = AcpToolInputParser.parseTaskWrapper(text) ?: return
        if (wrapper.state == "running") return
        mergeBackgroundCard(wrapper.id, wrapper.body, wrapper.state)
    }

    fun onBackgroundSettled(childSessionId: String, state: String, finalText: String?) {
        mergeBackgroundCard(childSessionId, finalText, state)
    }

    fun reconcileActiveCards() {
        val stale = chatSession.conversation.items()
            .filterIsInstance<ConversationItem.Assistant.ToolItem.Subagent>()
            .filter {
                !it.backgroundMerged &&
                    (it.status() == ToolCallStatus.PENDING || it.status() == ToolCallStatus.IN_PROGRESS)
            }
            .mapNotNull { AcpToolInputParser.backgroundJobId(it.rawOutput()) }
            .toSet()
        if (stale.isNotEmpty()) {
            log.info("Reconciling ${stale.size} stale background card(s): ${stale.joinToString()}")
            service.reconcileBackgroundCards(stale)
        }
    }

    private fun handleSafely(event: ToolBusEvent) {
        if (event.sessionId != currentSessionId()) return
        try {
            when (event) {
                is ToolBusEvent.Updated -> handleUpdate(event)
                else -> Unit
            }
        } catch (error: Exception) {
            log.warn("Subagent tool module failed", error)
        }
    }

    private fun handleUpdate(update: ToolBusEvent.Updated) {
        val subagent = update.after as? ConversationItem.Assistant.ToolItem.Subagent ?: return
        val childId = subagent.backgroundJobId() ?: return
        subagent.backgroundParentId()?.let { noteSubagentDispatch(it, childId) }
        val activityId = update.activityId ?: return
        messageBus.publishToolBusEvent(
            ToolBusEvent.SubagentLinked(
                sessionId = update.sessionId,
                activityId = activityId,
                toolCallId = update.toolCallId,
                link = SubagentLink(
                    id = childId,
                    parentActivityId = activityId,
                    anchorItemId = "tool-${update.toolCallId}",
                    childThreadId = childId,
                    mode = SubagentMode.BACKGROUND,
                ),
                replay = update.replay,
            ),
        )
    }

    private fun mergeBackgroundCard(id: String, body: String?, state: String) {
        updateUi {
            val items = chatSession.conversation.items()
            val index = mergeBackgroundCardInto(items, id, body, state) ?: return@updateUi
            log.info(
                "mergeBackgroundCard: id=$id state=$state index=$index card=${items[index].id}",
            )
            val mergedId = items[index].id
            onToolExpanded(mergedId, false)
        }
    }
}

/**
 * Folds a background settle notice into its task card: terminal status, merged
 * body and the settle stamp. The completedAt write matters beyond the card
 * itself: the completion banner slots at this stamp, so without it a live
 * settled subagent would surface at its creation position.
 */
internal fun mergeBackgroundCardInto(
    items: List<ConversationItem>,
    id: String,
    body: String?,
    state: String,
    now: Long = System.currentTimeMillis(),
): Int? {
    val matches = items.indices.filter {
        val item = items[it] as? ConversationItem.Assistant.ToolItem.Subagent
        item != null && AcpToolInputParser.backgroundJobId(item.rawOutput()) == id
    }
    val index = matches.firstOrNull {
        val item = items[it] as? ToolItem
        item?.status() == ToolCallStatus.PENDING || item?.status() == ToolCallStatus.IN_PROGRESS
    } ?: matches.lastOrNull() ?: return null
    (items[index] as? ToolItem)?.apply {
        native = native.copy(
            status = if (state == "completed") ToolCallStatus.COMPLETED else ToolCallStatus.FAILED,
            content = body
                ?.takeIf { it.isNotBlank() }
                ?.let { listOf(ToolCallContent.Content(ContentBlock.Text(it))) }
                ?: native.content,
        )
        setEnvelope(
            completedAt = completedAt.takeIf { it > 0 } ?: now,
            backgroundMerged = true,
        )
    }
    return index
}
