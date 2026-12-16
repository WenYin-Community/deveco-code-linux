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

    fun onBackgroundSettled(childSessionId: String, state: String?, finalText: String?) {
        mergeBackgroundCard(childSessionId, finalText, state)
    }

    /**
     * Collects the task cards that need a final-state probe: cards still
     * pending or running (background by their job wrapper, foreground by
     * their child session link — the orphan repair, a backend lost across an
     * IDE restart freezes a running foreground part forever), plus settled
     * background cards that a snapshot restore re-landed at their durable
     * running receipt with no fold or transcript load having recorded the
     * terminal outcome yet. For those the child session is the only
     * remaining source of the truth.
     */
    fun reconcileActiveCards() {
        val conversation = chatSession.conversation
        val stale = conversation.items()
            .filterIsInstance<ConversationItem.Assistant.ToolItem.Subagent>()
            .filter {
                !it.backgroundMerged &&
                    (it.status() == ToolCallStatus.PENDING || it.status() == ToolCallStatus.IN_PROGRESS)
            }
            .mapNotNull { card ->
                AcpToolInputParser.backgroundJobId(card.rawOutput()) ?: conversation.childSessionIdOf(card)
            }
            .toSet()
        val probe = stale + unprobedBackgroundCards(conversation.items(), conversation.subagentOutcomes)
        if (probe.isNotEmpty()) {
            log.info("Reconciling ${probe.size} stale subagent card(s): ${probe.joinToString()}")
            service.reconcileBackgroundCards(probe)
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

    private fun mergeBackgroundCard(id: String, body: String?, state: String?) {
        updateUi {
            val items = chatSession.conversation.items()
            val index =
                mergeBackgroundCardInto(
                    items,
                    id,
                    body,
                    state,
                    outcomes = chatSession.conversation.subagentOutcomes,
                    childLinkOf = { chatSession.conversation.childSessionIdOf(it) },
                ) ?: return@updateUi
            log.info(
                "mergeBackgroundCard: id=$id state=$state index=$index card=${items[index].id}",
            )
            val mergedId = items[index].id
            onToolExpanded(mergedId, false)
        }
    }
}

/**
 * Folds a settle notice into its task card: terminal status, merged body and
 * the settle stamp. Background cards match their job wrapper; foreground cards
 * match their child session link — the rawOutput metadata a running foreground
 * part already carries, extended by [childLinkOf] to the wrapper text and the
 * dispatch side table — so a card orphaned by a backend restart converges here
 * instead of spinning forever.
 *
 * A null [state] means the probe found no finalized assistant message. A
 * background card keeps the shipped completed default; a foreground card
 * settles as failed — its child died mid-turn, and "completed" would be a lie.
 *
 * The fold is in-memory only: a later snapshot restore re-lands the card at
 * its durable running receipt. A terminal failure therefore also records in
 * [outcomes] — the owner's ledger that survives restores — so the failed
 * display stays sticky instead of reverting to "completed, result returned".
 *
 * [childLinkOf] supplies the same three-source child link the reconcile
 * collect uses (rawOutput metadata, task wrapper, dispatch side table); with
 * it, cards whose metadata dropped but whose wrapper or side table still
 * carries the child converge too. Null keeps the rawOutput-only match.
 *
 * The completedAt write matters beyond the card itself: the completion banner
 * slots at this stamp, so without it a live settled subagent would surface at
 * its creation position.
 */
internal fun mergeBackgroundCardInto(
    items: List<ConversationItem>,
    id: String,
    body: String?,
    state: String?,
    now: Long = System.currentTimeMillis(),
    outcomes: MutableMap<String, Boolean>? = null,
    childLinkOf: ((ConversationItem) -> String?)? = null,
): Int? {
    val matches = items.indices.filter {
        val item = items[it] as? ConversationItem.Assistant.ToolItem.Subagent
        item != null &&
            (AcpToolInputParser.backgroundJobId(item.rawOutput()) == id ||
                AcpToolInputParser.childSessionId(item.rawOutput()) == id ||
                childLinkOf?.invoke(item) == id)
    }
    val index = matches.firstOrNull {
        val item = items[it] as? ToolItem
        item?.status() == ToolCallStatus.PENDING || item?.status() == ToolCallStatus.IN_PROGRESS
    } ?: matches.lastOrNull() ?: return null
    val card = items[index] as? ToolItem ?: return null
    val background = AcpToolInputParser.backgroundJobId(card.rawOutput()) == id
    val settledState = state ?: if (background) "completed" else "error"
    card.apply {
        native = native.copy(
            status = if (settledState == "completed") ToolCallStatus.COMPLETED else ToolCallStatus.FAILED,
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
    if (outcomes != null && card.status() == ToolCallStatus.FAILED) outcomes[id] = true
    return index
}

/**
 * Background child ids whose completed cards never recorded a terminal
 * outcome. A settle fold leaves the merged stamp, and a child transcript load
 * leaves a ledger entry; a card with neither is one a snapshot restore
 * re-landed at its durable running receipt (or a settle notice that never
 * arrived), so the child session still holds the only truth and the card
 * needs one final-state probe.
 */
internal fun unprobedBackgroundCards(
    items: List<ConversationItem>,
    outcomes: Map<String, Boolean>,
): Set<String> {
    val probe = mutableSetOf<String>()
    for (item in items) {
        val card = item as? ConversationItem.Assistant.ToolItem.Subagent ?: continue
        if (card.backgroundMerged || card.status() != ToolCallStatus.COMPLETED) continue
        val job = AcpToolInputParser.backgroundJobId(card.rawOutput()) ?: continue
        if (job in outcomes) continue
        probe.add(job)
    }
    return probe
}
