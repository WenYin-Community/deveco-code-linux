package org.deveco.code.session.model

import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.AcpToolInputParser
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.ConversationThread
import org.deveco.code.session.ui.messages.SubagentState
import org.deveco.code.session.ui.messages.subagentCardTitle
import org.deveco.code.session.ui.messages.subagentStateOf

/**
 * Parent-side subagent read model: derivations over the owning
 * [ConversationThread], shared by the main-chat aggregation block and the
 * panel's list/detail views. The thread — items, dispatch side tables, and
 * the terminal outcome folded into each card — is the single source of
 * parent-side truth; child transcript content lives in [SubagentStore]'s
 * child threads.
 */

/** All THINK cards of the owner, in stream order. */
internal fun ConversationThread.subagentListItems(): List<ConversationItem> =
    items().filter { it.toolCall() is ConversationItem.Assistant.ToolItem.Subagent }

/** Child session id from raw output, task wrapper, or the dispatch side table. */
internal fun ConversationThread.subagentChildId(item: ConversationItem): String? = childSessionIdOf(item)

/**
 * Card state: creating until the child session links up, then running; a
 * completed card whose transcript ended on an error shows failed. The
 * outcome is recorded durably, so an error tail loaded before the card
 * settled — or a rebuild that re-landed it as completed — still folds in.
 */
internal fun ConversationThread.subagentDisplayState(item: ConversationItem): SubagentState {
    val child = subagentChildId(item)
    val base = subagentStateOf(item, child != null)
    if (base != SubagentState.COMPLETED) return base
    return if (child?.let { subagentOutcomes[it] } == true) SubagentState.FAILED else base
}

/** Wall-clock ms when the child session linked up; dispatch time as fallback. */
internal fun ConversationThread.subagentStartedAt(item: ConversationItem): Long =
    subagentStartedAtById[item.id] ?: item.createdAt

/** Stable parent-side start time for the card that owns [childSessionId]. */
internal fun ConversationThread.subagentStartedAtForChild(childSessionId: String): Long =
    subagentListItems()
        .firstOrNull { subagentChildId(it) == childSessionId }
        ?.let(::subagentStartedAt)
        ?: 0L

/** Stream-order index of a THINK card; picks its avatar without repeats. */
internal fun ConversationThread.subagentOrdinal(item: ConversationItem): Int =
    subagentListItems().indexOfFirst { it.id == item.id }.coerceAtLeast(0)

/** A child's display title: its card title first, else the section default. */
internal fun ConversationThread.subagentTitle(childSessionId: String): String =
    subagentListItems().firstOrNull { subagentChildId(it) == childSessionId }
        ?.let(::subagentCardTitle)
        ?: MyMessageBundle.message("subagents.title")

/** Whether one of the owner's THINK cards still runs that child session. */
internal fun ConversationThread.isSubagentRunning(childSessionId: String): Boolean =
    subagentListItems().any {
        subagentChildId(it) == childSessionId && subagentDisplayState(it) == SubagentState.RUNNING
    }

/**
 * Terminal error of a loaded child transcript, if its final row is an error.
 * Only the transcript projection writes system rows into a child thread, so a
 * trailing system item is the durable error marker.
 */
internal fun ConversationThread.terminalTranscriptError(): String? {
    val last = items().lastOrNull() as? ConversationItem.System ?: return null
    return last.text.takeIf { it.isNotBlank() }
}

/** End time from the transcript's last message stamp, or zero when unknown. */
internal fun ConversationThread.transcriptEndedAt(): Long {
    val last = items().lastOrNull() ?: return 0L
    return last.completedAt.takeIf { it > 0 } ?: last.createdAt
}
