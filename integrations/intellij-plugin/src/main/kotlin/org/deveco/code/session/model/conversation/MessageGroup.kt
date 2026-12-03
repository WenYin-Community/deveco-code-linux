package org.deveco.code.session.model.conversation

import com.agentclientprotocol.model.ToolKind
import org.deveco.code.acp.AcpToolInputParser
import org.deveco.code.session.ui.messages.FileTreeParser

/**
 * A group of messages where an AGENT message acts as the parent
 * and subsequent THOUGHT/TOOL messages are its children.
 *
 * USER and SYSTEM messages are always standalone (no children).
 */
internal data class MessageGroup(
    val parent: ConversationItem,
    val children: List<ConversationItem> = emptyList(),
    val displayText: String? = null,
)

/**
 * Groups a flat list of [ConversationItem]s into [MessageGroup]s.
 *
 * Rules:
 * - AGENT messages start a new group; subsequent TOOL messages become children.
 * - THOUGHT messages never join AGENT/TOOL groups; consecutive ones merge into a
 *   single group (their text is concatenated).
 * - USER and SYSTEM messages are always standalone groups.
 * - Consecutive TOOL messages without a preceding AGENT are grouped together
 *   under a synthetic parent (the first TOOL in the sequence).
 * - A new AGENT/USER/SYSTEM message ends the current group's children collection.
 * - Consecutive TOOL items with the same [ToolKind] merge into one group, so three
 *   `read` calls collapse into one card. THINK (subagent) calls merge only with
 *   each other into a single collapsible block; EXECUTE (command) calls never
 *   merge. TODO calls stay standalone; interleaved kinds keep their stream order.
 */
internal fun groupMessages(messages: List<ConversationItem>): List<MessageGroup> {
    if (messages.isEmpty()) return emptyList()

    val groups = mutableListOf<MessageGroup>()
    var currentParent: ConversationItem? = null
    var currentChildren = mutableListOf<ConversationItem>()
    var orphanTools = mutableListOf<ConversationItem>()
    var thoughtBuffer = mutableListOf<ConversationItem>()

    fun flushGroup() {
        val parent = currentParent ?: return
        groups.add(MessageGroup(parent, currentChildren.toList()))
        currentParent = null
        currentChildren = mutableListOf()
    }

    fun flushOrphans() {
        if (orphanTools.isEmpty()) return
        // TODO tools should each be their own group (no children merged)
        val todoTools = orphanTools.filter { isTodoTool(it) }
        val otherTools = orphanTools.filterNot { isTodoTool(it) }
        // Each TODO tool is its own standalone group
        for (tool in todoTools) {
            groups.add(MessageGroup(tool))
        }
        // Orphan tools group in stream order: a run of one kind joins a single group.
        // THINK (subagent) runs merge into a single group; EXECUTE (command) calls
        // never merge: merging hides each call's own output behind a
        // working-directory row, so every command keeps its text at its original
        // position in the stream. Pathless tools never merge either (THINK runs
        // aside: their children carry no file rows and the isToolChildEmpty guard
        // below must not drop them).
        var runKind: ToolKind? = null
        var run = mutableListOf<ConversationItem>()
        fun flushRun() {
            if (run.isEmpty()) return
            if (runKind == ToolKind.EXECUTE) {
                run.forEach { groups.add(MessageGroup(it)) }
            } else {
                groups.add(MessageGroup(run.first(), run.drop(1)))
            }
            run = mutableListOf()
        }
        for (tool in otherTools) {
            val kind = tool.toolCall()?.kind()
            if (kind != runKind ||
                kind == ToolKind.EXECUTE ||
                (kind != ToolKind.THINK && isToolChildEmpty(tool))
            ) {
                flushRun()
                runKind = kind
            }
            run.add(tool)
        }
        flushRun()
        orphanTools = mutableListOf()
    }

    fun flushThoughts() {
        if (thoughtBuffer.isEmpty()) return
        // Consecutive THOUGHT items belong to one reasoning stream (older persisted
        // sessions split them). Keep the source nodes untouched and project display text separately.
        val thoughts = thoughtBuffer.toList()
        // Thoughts always stand alone; close the open group first to keep list order.
        flushGroup()
        groups.add(
            MessageGroup(
                parent = thoughts.first(),
                children = thoughts.drop(1),
                displayText = thoughts.joinToString(separator = "") { it.text },
            ),
        )
        thoughtBuffer = mutableListOf()
    }

    fun isSameToolKind(a: ConversationItem, b: ConversationItem): Boolean {
        val aTool = a.toolCall() ?: return false
        val bTool = b.toolCall() ?: return false
        val kind = aTool.kind()
        if (kind == null || kind != bTool.kind()) return false
        // Each command (EXECUTE) call stays its own group; merging would render
        // every call after the first as a bare working-directory row and drop
        // the command output the user needs to read.
        if (kind == ToolKind.EXECUTE) return false
        // Consecutive subagent (THINK) calls merge into one group so the UI
        // renders them as a single collapsible block; the children carry no
        // file rows, so the isToolChildEmpty guard below must not apply.
        if (kind == ToolKind.THINK) return true
        // TODO tools should never be merged as children - each call is a separate group
        if (isTodoTool(a) || isTodoTool(b)) return false
        // A merged child renders as a file row, so anything isToolChildEmpty would drop must
        // never be merged in the first place — otherwise a pathless call vanishes instead of
        // keeping its own card.
        if (isToolChildEmpty(b)) return false
        return true
    }

    for (item in messages) {
        when (item) {
            is ConversationItem.User -> {
                flushThoughts()
                flushOrphans()
                flushGroup()
                groups.add(MessageGroup(item))
            }

            is ConversationItem.System -> {
                flushThoughts()
                flushOrphans()
                flushGroup()
                groups.add(MessageGroup(item))
            }

            is ConversationItem.Assistant.Text -> {
                flushThoughts()
                flushOrphans()
                flushGroup()
                currentParent = item
            }

            is ConversationItem.Assistant.Thought -> {
                flushOrphans()
                thoughtBuffer.add(item)
            }

            is ConversationItem.Assistant.ToolItem -> {
                flushThoughts()
                val parent = currentParent
                if (parent != null && isSameToolKind(parent, item)) {
                    currentChildren.add(item)
                } else if (parent != null) {
                    flushGroup()
                    currentParent = item
                } else {
                    if (orphanTools.isNotEmpty() &&
                        isSameToolKind(orphanTools.last(), item)
                    ) {
                        orphanTools.add(item)
                    } else {
                        orphanTools.add(item)
                    }
                }
            }
        }
    }
    flushThoughts()
    flushOrphans()
    flushGroup()

    return groups
}

/**
 * Checks if a [ConversationItem] is a TODO tool call.
 */
internal fun isTodoTool(item: ConversationItem): Boolean = item.toolCall()?.let(::isTodoTool) == true

internal fun isTodoTool(tool: ToolItem): Boolean = tool.native.title.contains("todo", ignoreCase = true)

/**
 * A visible USER bubble or an invisible turn marker delimits one logical turn.
 * Hidden model-facing USER notifications are not turn boundaries.
 */
internal fun isTurnBoundary(item: ConversationItem): Boolean = when (item) {
    is ConversationItem.User -> !item.internalOnly
    is ConversationItem.System -> item.turnBoundary
    is ConversationItem.Assistant -> false
}

internal fun newTurnBoundary(id: String) = ConversationItem.system(
    id = id,
    title = "",
    text = "",
    internalOnly = true,
    role = SystemRole.TURN_BOUNDARY,
)

/**
 * Rebuild replayed messages with boundaries before the first visible item of
 * each subtask turn. The server message parentID identifies the invisible USER
 * message that owns every assistant/tool segment in that turn.
 */
internal fun insertSubtaskTurnBoundaries(
    messages: List<ConversationItem>,
    parentByLocalItemId: Map<String, String?>,
    subtaskUserIds: Set<String>,
): List<ConversationItem> {
    val insertedParents = mutableSetOf<String>()
    return messages.flatMap { message ->
        val parentId = parentByLocalItemId[message.id]
        if (parentId != null &&
            parentId in subtaskUserIds &&
            insertedParents.add(parentId)
        ) {
            listOf(newTurnBoundary("TURN-$parentId"), message)
        } else {
            listOf(message)
        }
    }
}

/**
 * True when a merged child would contribute no content to the parent card.
 *
 * Grouping reads only ACP fields from [ConversationItem]. It must not depend on card-local parsing
 * helpers, which would make the model layer depend on UI.
 */
internal fun isToolChildEmpty(item: ConversationItem): Boolean {
    val tool = item.toolCall() ?: return false
    val path = AcpToolInputParser.readOutputPath(tool.rawOutput())
        ?: tool.locations().firstOrNull()?.path
        ?: AcpToolInputParser.readPath(tool.rawInput())
    if (path.isNullOrBlank()) return true
    if (FileTreeParser.isDirectoryPath(path)) return true
    return false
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
    sourceMessageId: (ConversationItem) -> String? = { null },
): TurnFooterAnchors {
    val agentByAnchorId = mutableMapOf<String, String>()
    val terminalStatusByAnchorId = mutableMapOf<String, TurnTerminalStatus>()
    val turnDurationByAnchorId = mutableMapOf<String, Long>()
    val turnRunningByAnchorId = mutableMapOf<String, Boolean>()
    var turnAgents = mutableListOf<ConversationItem.Assistant.Text>()
    var turnGroups = mutableListOf<MessageGroup>()
    var lastVisibleGroupId: String? = null
    var turnStartedAt = 0L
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
            if (parent is ConversationItem.User && !parent.internalOnly) turnStartedAt = parent.createdAt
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
