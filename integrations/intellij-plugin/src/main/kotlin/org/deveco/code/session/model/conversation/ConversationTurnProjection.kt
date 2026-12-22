package org.deveco.code.session.model.conversation

internal data class SuggestionMessageIds(val userMessageId: String, val assistantMessageIds: List<String>)

internal fun ConversationThread.suggestionMessageIds(anchor: String): SuggestionMessageIds? {
    val items = activityForItem(anchor)?.items ?: return null
    val userIndex = items.indexOfLast { it is ConversationItem.User && !it.internalOnly }
    if (userIndex < 0) return null
    val userId = sourceMessageId(items[userIndex])?.takeIf { it.startsWith("msg_") } ?: return null
    val assistantIds = linkedSetOf<String>()
    for (index in userIndex + 1 until items.size) {
        val item = items[index]
        if (item !is ConversationItem.Assistant.Text || item.text.isBlank()) continue
        assistantIds += sourceMessageId(item)?.takeIf { it.startsWith("msg_") } ?: return null
        if (item.id == anchor) return SuggestionMessageIds(userId, assistantIds.toList())
    }
    return null
}

internal fun ConversationThread.latestReplyAnchor(): String? {
    val activity = activities.lastOrNull() ?: return null
    var replyId: String? = null
    for (item in activity.items.asReversed()) {
        if (item is ConversationItem.User && !item.internalOnly) return replyId
        if (replyId == null && item is ConversationItem.Assistant.Text && item.text.isNotBlank()) {
            replyId = item.id
        }
    }
    return null
}

/**
 * Rebuild replayed messages with boundaries before the first visible item of
 * each subtask turn. The server message parentID identifies the invisible USER
 * message that owns every assistant/tool segment in that turn.
 */
internal fun insertSubtaskTurnBoundaries(
    messages: List<ConversationItem>,
    parentByLocalItemId: Map<String, String?>,
    subtaskUserIds: Set<String>,
    createdAtBySubtaskUserId: Map<String, Long> = emptyMap(),
): List<ConversationItem> {
    val insertedParents = mutableSetOf<String>()
    return messages.flatMap { message ->
        val parentId = parentByLocalItemId[message.id]
        if (parentId != null &&
            parentId in subtaskUserIds &&
            insertedParents.add(parentId)
        ) {
            listOf(
                newTurnBoundary(
                    "TURN-$parentId",
                    createdAtBySubtaskUserId[parentId] ?: System.currentTimeMillis(),
                ),
                message,
            )
        } else {
            listOf(message)
        }
    }
}

/**
 * Text belonging to one logical agent turn. USER bubbles and invisible subtask
 * boundaries both stop the aggregation, so a subtask answer never includes the
 * preceding normal answer.
 */
internal fun collectTurnAgentText(messages: List<ConversationItem>, item: ConversationItem): String {
    val index = messages.indexOfFirst { it.id == item.id }
    if (index < 0) return item.text
    var start = index
    while (start > 0 && !isTurnBoundary(messages[start - 1])) start--
    var end = index
    while (end < messages.lastIndex && !isTurnBoundary(messages[end + 1])) end++
    return messages.subList(start, end + 1)
        .filter { it.textOutput() != null && it.text.isNotBlank() }
        .joinToString("\n\n") { it.text }
        .ifEmpty { item.text }
}

private fun ConversationItem.textOutput(): ConversationItem.Assistant.Text? = this as? ConversationItem.Assistant.Text

internal data class TurnFooterAnchors(
    val agentByAnchorId: Map<String, String>,
    val terminalStatusByAnchorId: Map<String, TurnTerminalStatus>,
    /** Wall-clock duration of each turn, keyed by its first assistant group. */
    val turnDurationByAnchorId: Map<String, Long> = emptyMap(),
    /** True while a turn is still streaming, keyed like [turnDurationByAnchorId]. */
    val turnRunningByAnchorId: Map<String, Boolean> = emptyMap(),
)

internal data class TurnTerminalStatus(
    // "stopped" | "failed"
    val status: String,
    val timestamp: Long,
    val errorText: String? = null,
    val creditExhausted: Boolean = false,
    val creditMessage: String? = null,
)

internal fun turnFooterAnchors(
    groups: List<MessageGroup>,
    initialTurnStartedAt: Long = 0,
    sourceMessageId: (ConversationItem) -> String? = { null },
): TurnFooterAnchors {
    val agentByAnchorId = mutableMapOf<String, String>()
    val terminalStatusByAnchorId = mutableMapOf<String, TurnTerminalStatus>()
    val turnDurationByAnchorId = mutableMapOf<String, Long>()
    val turnRunningByAnchorId = mutableMapOf<String, Boolean>()
    var turnAgents = mutableListOf<ConversationItem.Assistant.Text>()
    var turnGroups = mutableListOf<MessageGroup>()
    var lastVisibleGroupId: String? = null
    var turnStartedAt = initialTurnStartedAt
    var firstAssistantGroupId: String? = null
    var turnHasIncomplete = false

    fun isVisible(group: MessageGroup): Boolean = when (val parent = group.parent) {
        is ConversationItem.Assistant.Text -> parent.text.isNotBlank()
        is ConversationItem.Assistant.ToolItem -> !isTodoTool(parent)
        is ConversationItem.User -> !parent.internalOnly
        is ConversationItem.System -> !parent.internalOnly
        is ConversationItem.Assistant.Thought -> true
    }

    fun flushTurn() {
        val agentId = turnAgents.lastOrNull { it.text.isNotBlank() }?.id
        lastVisibleGroupId?.let { anchorId -> agentId?.let { agentByAnchorId[anchorId] = it } }
        firstAssistantGroupId?.let { anchorId ->
            val lastActivityAt = turnGroups
                .flatMap { listOf(it.parent) + it.children }
                .map { if (it.completedAt > 0) it.completedAt else it.createdAt }
                .maxOrNull()
                ?: 0L
            if (turnStartedAt > 0 && lastActivityAt > turnStartedAt) {
                turnDurationByAnchorId[anchorId] = lastActivityAt - turnStartedAt
                turnRunningByAnchorId[anchorId] = turnHasIncomplete
            }
        }
        turnAgents
            .filter { it.interrupted || it.errorText != null }
            .forEach { terminal ->
                val messageAnchorId = sourceMessageId(terminal)?.let { sourceId ->
                    turnGroups.asReversed().firstOrNull { group ->
                        isVisible(group) &&
                            (
                                sourceMessageId(group.parent) == sourceId ||
                                    group.children.any { sourceMessageId(it) == sourceId }
                                )
                    }?.parent?.id ?: turnGroups.asReversed().firstOrNull { group ->
                        sourceMessageId(group.parent) == sourceId ||
                            group.children.any { sourceMessageId(it) == sourceId }
                    }?.parent?.id
                }
                val anchorId = messageAnchorId ?: terminal.id.takeIf { source ->
                    turnGroups.any { it.parent.id == source }
                } ?: lastVisibleGroupId
                if (anchorId != null) {
                    terminalStatusByAnchorId[anchorId] = TurnTerminalStatus(
                        status = if (terminal.errorText != null) "failed" else "stopped",
                        timestamp = terminal.completedAt.takeIf { it > 0 } ?: terminal.createdAt,
                        errorText = terminal.errorText,
                        creditExhausted = terminal.creditExhausted,
                        creditMessage = terminal.errorText?.takeIf { terminal.creditExhausted && it.isNotBlank() },
                    )
                }
            }
        turnAgents = mutableListOf()
        turnGroups = mutableListOf()
        lastVisibleGroupId = null
        turnStartedAt = 0L
        firstAssistantGroupId = null
        turnHasIncomplete = false
    }

    for (group in groups) {
        val parent = group.parent
        if (isTurnBoundary(parent)) {
            flushTurn()
            turnStartedAt = parent.createdAt
            continue
        }
        if (firstAssistantGroupId == null && parent is ConversationItem.Assistant) {
            firstAssistantGroupId = parent.id
        }
        if (parent is ConversationItem.Assistant.Content && !parent.isComplete) {
            turnHasIncomplete = true
        }
        turnGroups += group
        if (parent is ConversationItem.Assistant.Text) turnAgents += parent
        if (isVisible(group)) lastVisibleGroupId = parent.id
    }
    flushTurn()
    return TurnFooterAnchors(
        agentByAnchorId,
        terminalStatusByAnchorId,
        turnDurationByAnchorId,
        turnRunningByAnchorId,
    )
}
