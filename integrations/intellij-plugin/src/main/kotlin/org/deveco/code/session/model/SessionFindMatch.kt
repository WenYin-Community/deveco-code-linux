package org.deveco.code.session.model

import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.MessageGroup
import org.deveco.code.session.model.conversation.displayPath
import org.deveco.code.session.model.conversation.kind
import org.deveco.code.MyMessageBundle

internal data class SessionFindMatch(
    val groupIndex: Int,
    val itemId: String,
    val expandThoughtId: String? = null,
    val expandToolId: String? = null,
    val field: FindField = FindField.TEXT,
    val offset: Int = 0,
)

internal enum class FindField { TEXT, TITLE, PATH }

internal data class SessionFindResult(
    val groupIndex: Int,
    val itemId: String,
    val item: ConversationItem,
    val title: String,
    val snippet: String,
    val highlightRanges: List<IntRange>,
    val hitCount: Int,
    val timestamp: Long,
    val expandThoughtId: String?,
    val expandToolId: String?,
)

/** Builds find hits from grouped message snapshots, never from composed nodes. */
internal fun findSessionMatches(groups: List<MessageGroup>, query: String): List<SessionFindMatch> {
    val needle = query.trim()
    if (needle.isEmpty()) return emptyList()
    val result = mutableListOf<SessionFindMatch>()
    groups.forEachIndexed { groupIndex, group ->
        val parent = group.parent
        val internalOnly = when (parent) {
            is ConversationItem.User -> parent.internalOnly
            is ConversationItem.System -> parent.internalOnly || parent.turnBoundary && !parent.compactionDivider
            else -> false
        }
        if (internalOnly) return@forEachIndexed
        val parentThought = parent.id.takeIf { parent is ConversationItem.Assistant.Thought }
        val parentTool = parent.id.takeIf { parent is ConversationItem.Assistant.ToolItem }
        collectHits(parent.findFields(), groupIndex, parent.id, parentThought, parentTool, needle, result)
        group.children.forEach { child ->
            if ((child as? ConversationItem.User)?.internalOnly == true ||
                (child as? ConversationItem.System)?.internalOnly == true
            ) {
                return@forEach
            }
            collectHits(
                fields = child.findFields(),
                groupIndex = groupIndex,
                itemId = child.id,
                thoughtId = parentThought,
                toolId = parentTool ?: child.id.takeIf { child is ConversationItem.Assistant.ToolItem },
                needle = needle,
                result = result,
            )
        }
    }
    return result
}

private fun ConversationItem.findFields(): List<Pair<FindField, String>> = when (this) {
    is ConversationItem.User -> listOf(FindField.TEXT to text)
    is ConversationItem.Assistant.ToolItem -> listOf(
        FindField.TEXT to text,
        FindField.TITLE to native.title,
        FindField.PATH to displayPath().orEmpty(),
    )
    is ConversationItem.System -> listOf(FindField.TEXT to text, FindField.TITLE to title)
    else -> listOf(FindField.TEXT to text)
}

private fun collectHits(
    fields: List<Pair<FindField, String>>,
    groupIndex: Int,
    itemId: String,
    thoughtId: String?,
    toolId: String?,
    needle: String,
    result: MutableList<SessionFindMatch>,
) {
    fields.forEach { (field, text) ->
        if (text.isBlank()) return@forEach
        var start = 0
        while (true) {
            val index = text.indexOf(needle, startIndex = start, ignoreCase = true)
            if (index < 0) break
            result += SessionFindMatch(groupIndex, itemId, thoughtId, toolId, field, index)
            start = index + needle.length.coerceAtLeast(1)
        }
    }
}

internal fun findSessionResults(groups: List<MessageGroup>, query: String): List<SessionFindResult> {
    val needle = query.trim()
    if (needle.isEmpty()) return emptyList()
    return findSessionMatches(groups, needle).groupBy { it.groupIndex to it.itemId }.mapNotNull { (_, hits) ->
        val first = hits.first()
        val item = groups.getOrNull(first.groupIndex)?.let { group ->
            if (group.parent.id == first.itemId) group.parent else group.children.find { it.id == first.itemId }
        } ?: return@mapNotNull null
        val text = when (first.field) {
            FindField.TITLE -> when (item) {
                is ConversationItem.Assistant.ToolItem -> item.native.title
                is ConversationItem.System -> item.title
                else -> item.text
            }
            FindField.PATH -> item.displayPath().orEmpty()
            FindField.TEXT -> item.text
        }
        val snippet = buildSnippet(text, first.offset, needle)
        val ranges = mutableListOf<IntRange>()
        var offset = 0
        while (offset < snippet.length) {
            val index = snippet.indexOf(needle, offset, ignoreCase = true)
            if (index < 0) break
            ranges += index until index + needle.length
            offset = index + needle.length
        }
        SessionFindResult(
            groupIndex = first.groupIndex,
            itemId = first.itemId,
            item = item,
            title = findResultTitle(item),
            snippet = snippet,
            highlightRanges = ranges,
            hitCount = hits.size,
            timestamp = item.createdAt,
            expandThoughtId = first.expandThoughtId,
            expandToolId = first.expandToolId,
        )
    }
}

internal fun buildSnippet(text: String, offset: Int, needle: String): String {
    val normalized = text.replace(Regex("\\s+"), " ")
    if (normalized.length <= 60) return normalized.trim()
    val match = normalized.indexOf(needle, ignoreCase = true).coerceAtLeast(0)
    val start = (match - 30).coerceAtLeast(0).let {
        if (it > 0 && Character.isLowSurrogate(normalized[it])) it + 1 else it
    }
    val end = (match + needle.length + 30).coerceAtMost(normalized.length).let {
        if (it < normalized.length && it > 0 && Character.isHighSurrogate(normalized[it - 1])) it - 1 else it
    }
    val body = normalized.substring(start, end).trim()
    return (if (start > 0) "…" else "") + body + (if (end < normalized.length) "…" else "")
}

private fun findResultTitle(item: ConversationItem): String = when (item) {
    is ConversationItem.Assistant.ToolItem -> {
        val path = item.displayPath()?.replace('\\', '/')?.substringAfterLast('/').orEmpty()
        item.native.title.ifBlank { item.kind()?.name?.lowercase().orEmpty() } +
            if (path.isEmpty()) "" else " · $path"
    }
    is ConversationItem.System -> item.title.ifBlank { MyMessageBundle.message("session.find.role.system") }
    is ConversationItem.Assistant.Thought -> MyMessageBundle.message("session.find.role.thought")
    is ConversationItem.Assistant.Text -> item.text.lineSequence().firstOrNull { it.isNotBlank() }?.trim()
        ?: MyMessageBundle.message("session.find.role.assistant")
    else -> item.text.lineSequence().firstOrNull { it.isNotBlank() }?.trim()
        ?: MyMessageBundle.message("session.find.role.user")
}
