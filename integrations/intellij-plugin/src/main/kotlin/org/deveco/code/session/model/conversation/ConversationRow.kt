package org.deveco.code.session.model.conversation

/** One visible transcript row after folding a turn's intermediate agent activity. */
internal sealed interface ConversationRow {
    val id: String
    val groups: List<IndexedMessageGroup>

    data class Item(override val groups: List<IndexedMessageGroup>) : ConversationRow {
        override val id: String get() = groups.single().group.parent.id
    }

    data class Process(
        override val groups: List<IndexedMessageGroup>,
        /** Trailing assistant text rendered after, and outside, the turn process fold. */
        val finalBodyIndices: List<Int> = emptyList(),
    ) : ConversationRow {
        override val id: String get() = "process:${groups.first().group.parent.id}"
        val activityGroups: List<IndexedMessageGroup>
            get() = groups.filterNot { it.index in finalBodyIndices }
        val finalBodies: List<IndexedMessageGroup>
            get() = groups.filter { it.index in finalBodyIndices }
        val finalBody: IndexedMessageGroup?
            get() = finalBodies.lastOrNull()
        val activityRowId: String?
            get() = activityGroups.firstOrNull()?.let { "activity:${it.group.parent.id}" }
    }

    data class Activity(override val groups: List<IndexedMessageGroup>) : ConversationRow {
        override val id: String get() = "activity:${groups.first().group.parent.id}"
    }
}

internal data class IndexedMessageGroup(val index: Int, val group: MessageGroup)

/**
 * Folds each terminal assistant turn into one process row. The final assistant
 * body stays outside that fold but remains part of the row so the turn footer has
 * one stable owner. Users and system messages remain hard boundaries because they
 * can carry prompts, notices, or actionable state.
 */
internal fun conversationRows(groups: List<MessageGroup>): List<ConversationRow> =
    conversationRows(groups, expandedTurnStartIndex = null)

/**
 * Projects visible rows. Groups at or after [expandedTurnStartIndex] belong to
 * the active turn and remain expanded until that turn reaches a terminal state.
 */
internal fun conversationRows(
    groups: List<MessageGroup>,
    expandedTurnStartIndex: Int?,
    standaloneSystemIds: Set<String> = emptySet(),
): List<ConversationRow> {
    val rows = mutableListOf<ConversationRow>()
    var turn = mutableListOf<IndexedMessageGroup>()

    fun flushTurn() {
        if (turn.isEmpty()) return
        if (expandedTurnStartIndex != null && turn.any { it.index >= expandedTurnStartIndex }) {
            var activity = mutableListOf<IndexedMessageGroup>()

            fun flushActivity() {
                if (activity.isEmpty()) return
                rows += ConversationRow.Activity(activity.toList())
                activity = mutableListOf()
            }

            turn.forEach { indexed ->
                val item = indexed.group.parent
                if (item is ConversationItem.Assistant.Thought ||
                    item is ConversationItem.Assistant.ToolItem ||
                    item is ConversationItem.System && !item.turnBoundary &&
                    item.id !in standaloneSystemIds
                ) {
                    activity += indexed
                } else {
                    flushActivity()
                    rows += ConversationRow.Item(listOf(indexed))
                }
            }
            flushActivity()
            turn = mutableListOf()
            return
        }
        val lastActivityIndex = turn.indexOfLast { indexed ->
            indexed.group.parent is ConversationItem.Assistant.Thought ||
                indexed.group.parent is ConversationItem.Assistant.ToolItem ||
                indexed.group.children.any {
                    it is ConversationItem.Assistant.Thought ||
                        it is ConversationItem.Assistant.ToolItem
                }
        }
        val finalBodies = turn.drop(lastActivityIndex + 1)
            .dropLastWhile { indexed ->
                val parent = indexed.group.parent
                parent is ConversationItem.Assistant.Text && parent.text.isBlank()
            }
            .takeLastWhile { indexed ->
                val parent = indexed.group.parent
                parent is ConversationItem.Assistant.Text && parent.text.isNotBlank()
            }
        rows += ConversationRow.Process(turn.toList(), finalBodies.map { it.index })
        turn = mutableListOf()
    }

    groups.forEachIndexed { index, group ->
        val indexed = IndexedMessageGroup(index, group)
        when (group.parent) {
            is ConversationItem.User -> {
                flushTurn()
                rows += ConversationRow.Item(listOf(indexed))
            }

            is ConversationItem.System -> {
                if (group.parent.turnBoundary || group.parent.id in standaloneSystemIds) {
                    flushTurn()
                    rows += ConversationRow.Item(listOf(indexed))
                } else {
                    turn += indexed
                }
            }

            else -> turn += indexed
        }
    }
    flushTurn()
    return rows
}
