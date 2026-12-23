package org.deveco.code.session.ui.selection

import com.intellij.openapi.ide.CopyPasteManager
import org.deveco.code.session.model.command.CommandChoice
import org.deveco.code.session.ui.markdown.MarkdownInlineNode
import java.awt.datatransfer.StringSelection
internal enum class SelectionJoin { INLINE, TABLE_CELL, NEWLINE, BLOCK }
internal data class TableCellPos(val tableKey: String, val row: Int, val column: Int)
internal enum class SelectionBlockKind { TEXT, ATOM, CODE }
internal enum class SelectionGranularity { CHARACTER, ROW }

internal data class SelectionBlock(
    val key: String,
    val messageId: String,
    val kind: SelectionBlockKind,
    val text: String,
    val join: SelectionJoin = SelectionJoin.BLOCK,
    val tableCell: TableCellPos? = null,
    val inlineGroup: String? = null,
    val textMap: SelectionTextMap = SelectionTextMap.identity(text.length),
    val granularity: SelectionGranularity = SelectionGranularity.CHARACTER,
) {
    companion object {
        fun text(
            key: String,
            messageId: String,
            text: String,
            join: SelectionJoin = SelectionJoin.BLOCK,
            tableCell: TableCellPos? = null,
            inlineGroup: String? = null,
            textMap: SelectionTextMap = SelectionTextMap.identity(text.length),
        ): SelectionBlock = SelectionBlock(
            key,
            messageId,
            SelectionBlockKind.TEXT,
            text,
            join,
            tableCell,
            inlineGroup,
            textMap,
        )

        fun atom(
            key: String,
            messageId: String,
            text: String,
            join: SelectionJoin = SelectionJoin.BLOCK,
            inlineGroup: String? = null,
        ): SelectionBlock =
            SelectionBlock(key, messageId, SelectionBlockKind.ATOM, text, join, inlineGroup = inlineGroup)

        fun code(
            key: String,
            messageId: String,
            text: String,
            join: SelectionJoin = SelectionJoin.BLOCK,
            inlineGroup: String? = null,
        ): SelectionBlock =
            SelectionBlock(key, messageId, SelectionBlockKind.CODE, text, join, inlineGroup = inlineGroup)
    }
}

internal class SelectionDocument(val blocks: List<SelectionBlock>) {
    val byKey: Map<String, SelectionBlock> = blocks.associateBy { it.key }
    private val indexByKey: Map<String, Int> = blocks.withIndex().associate { it.value.key to it.index }

    fun block(blockKey: String): SelectionBlock? = byKey[blockKey]
    internal fun indexOfKey(blockKey: String): Int? = indexByKey[blockKey]
}

internal data class SelectionEndpoint(
    val messageId: String,
    val blockKey: String,
    val offset: Int,
    val atomic: Boolean = false,
)

internal data class SelectionRange(val anchor: SelectionEndpoint, val focus: SelectionEndpoint)

internal data class SelectedFragment(val block: SelectionBlock, val start: Int, val end: Int)

internal data class SelectionBuildOptions(
    val detailsExpanded: Map<String, Boolean> = emptyMap(),
    val expandedTools: Map<String, Boolean> = emptyMap(),
    val expandedThoughts: Map<String, Boolean> = emptyMap(),
    val defaultExpandedProcesses: Set<String> = emptySet(),
    val commands: List<CommandChoice> = emptyList(),
    val imageText: (blockKey: String, image: MarkdownInlineNode.Image) -> String = { _, _ -> "" },
    val blockMathFailed: (blockKey: String, content: String) -> Boolean = { _, _ -> false },
    val inlineMathFailed: (String) -> Boolean = { false },
    val subtaskCommandNames: Set<String> = setOf("review", "analyze"),
    val cardInputs: SelectionCardInputs = SelectionCardInputs(),
    val renderedText: (blockKey: String) -> String? = { null },
)

internal fun SelectionDocument.normalizeRange(anchor: SelectionEndpoint, focus: SelectionEndpoint): SelectionRange? {
    val normalizedAnchor = normalizeEndpoint(anchor) ?: return null
    val normalizedFocus = normalizeEndpoint(focus) ?: return null
    val anchorIndex = indexOfKey(normalizedAnchor.blockKey) ?: return null
    val focusIndex = indexOfKey(normalizedFocus.blockKey) ?: return null
    val anchorBeforeFocus = anchorIndex < focusIndex ||
        (anchorIndex == focusIndex && normalizedAnchor.offset <= normalizedFocus.offset)
    return if (anchorBeforeFocus) {
        SelectionRange(normalizedAnchor, normalizedFocus)
    } else {
        SelectionRange(normalizedFocus, normalizedAnchor)
    }
}

private fun SelectionDocument.normalizeEndpoint(endpoint: SelectionEndpoint): SelectionEndpoint? {
    val block = block(endpoint.blockKey) ?: return null
    if (block.messageId != endpoint.messageId) return null
    return if (block.kind == SelectionBlockKind.ATOM || endpoint.atomic) {
        SelectionEndpoint(block.messageId, block.key, 0, atomic = true)
    } else {
        SelectionEndpoint(block.messageId, block.key, endpoint.offset.coerceIn(0, block.text.length))
    }
}

internal fun SelectionDocument.selectedFragments(
    range: SelectionRange,
    codeContributions: Map<String, List<IntRange>> = emptyMap(),
): List<SelectedFragment> {
    val normalized = normalizeRange(range.anchor, range.focus) ?: return emptyList()
    val startIndex = indexOfKey(normalized.anchor.blockKey) ?: return emptyList()
    val endIndex = indexOfKey(normalized.focus.blockKey) ?: return emptyList()
    if (startIndex > endIndex) return emptyList()
    val startOffset = normalized.anchor.offset.coerceIn(0, blocks[startIndex].text.length)
    val endOffset = normalized.focus.offset.coerceIn(0, blocks[endIndex].text.length)
    val fragments = mutableListOf<SelectedFragment>()

    for (index in startIndex..endIndex) {
        val block = blocks[index]
        val atomicEndpoint = (index == startIndex && normalized.anchor.atomic) ||
            (index == endIndex && normalized.focus.atomic)
        if (block.kind == SelectionBlockKind.ATOM || atomicEndpoint) {
            fragments += SelectedFragment(block, 0, block.text.length)
            continue
        }
        // Resolver contributions are authoritative for keys in range; keys without
        // contributions fall back to the plain endpoint substring.
        val contributions = codeContributions[block.key]
        if (contributions != null) {
            val length = block.text.length
            val ranges = contributions
                .map { it.first.coerceIn(0, length) to it.last.coerceIn(0, length) }
                .filter { if (block.tableCell != null) it.first <= it.second else it.first < it.second }
                .sortedBy { it.first }
            if (ranges.isEmpty() && block.tableCell != null) {
                fragments += SelectedFragment(block, 0, 0)
            } else {
                ranges.forEach { fragments += SelectedFragment(block, it.first, it.second) }
            }
            continue
        }

        val length = block.text.length
        val rawFrom = if (index == startIndex) startOffset else 0
        val rawTo = if (index == endIndex) endOffset else length
        val rowRange =
            if (block.granularity == SelectionGranularity.ROW) {
                rowExpandedRange(block.text, rawFrom, rawTo) ?: continue
            } else {
                null
            }
        val from = rowRange?.first ?: rawFrom
        val to = rowRange?.last ?: rawTo
        plainSelectionRanges(block, from, to).forEach { range ->
            fragments += SelectedFragment(block, range.first, range.last)
        }
    }
    return fragments
}

internal fun plainSelectionRanges(block: SelectionBlock, from: Int, to: Int): List<IntRange> {
    val length = block.text.length
    val low = from.coerceIn(0, length)
    val high = to.coerceIn(0, length)
    if (block.tableCell != null) {
        val selected = if (block.kind == SelectionBlockKind.TEXT && low < high) {
            snapTextRangeToAtoms(block, low, high) ?: (low..high)
        } else {
            low..high
        }
        return listOf(selected)
    }
    if (low >= high) return emptyList()
    if (block.kind == SelectionBlockKind.TEXT) {
        val snapped = snapTextRangeToAtoms(block, low, high) ?: return emptyList()
        return listOf(snapped)
    }
    return listOf(low..high)
}

internal data class SelectionSnapshot(val document: SelectionDocument, val range: SelectionRange)

internal fun reconcileEndpoint(
    oldDocument: SelectionDocument,
    newDocument: SelectionDocument,
    endpoint: SelectionEndpoint,
): SelectionEndpoint? = (resolveEndpoint(oldDocument, newDocument, endpoint) as? EndpointOutcome.Resolved)?.endpoint

internal fun reconcileSelection(previous: SelectionSnapshot, next: SelectionDocument): SelectionRange? {
    val oldRange = previous.document.normalizeRange(previous.range.anchor, previous.range.focus) ?: return null
    val anchorOutcome = resolveEndpoint(previous.document, next, oldRange.anchor)
    val focusOutcome = resolveEndpoint(previous.document, next, oldRange.focus)
    if (anchorOutcome is EndpointOutcome.Resolved && focusOutcome is EndpointOutcome.Resolved) {
        return resolveMeaningfulRange(next, anchorOutcome.endpoint, focusOutcome.endpoint)
    }
    if (anchorOutcome is EndpointOutcome.Resolved) {
        val end = shrinkEnd(previous.document, next, oldRange) ?: return null
        return resolveMeaningfulRange(next, anchorOutcome.endpoint, end)
    }
    if (focusOutcome is EndpointOutcome.Resolved) {
        val start = shrinkStart(previous.document, next, oldRange) ?: return null
        return resolveMeaningfulRange(next, start, focusOutcome.endpoint)
    }
    return null
}

private fun resolveMeaningfulRange(
    document: SelectionDocument,
    anchor: SelectionEndpoint,
    focus: SelectionEndpoint,
): SelectionRange? = document.normalizeRange(anchor, focus)?.takeIf { range -> isMeaningfulRange(document, range) }

private sealed interface EndpointOutcome {
    data class Resolved(val endpoint: SelectionEndpoint) : EndpointOutcome
    data object MissingBlock : EndpointOutcome
    data object Unconfirmed : EndpointOutcome
}

private fun resolveEndpoint(
    oldDocument: SelectionDocument,
    newDocument: SelectionDocument,
    endpoint: SelectionEndpoint,
): EndpointOutcome {
    val oldBlock = oldDocument.block(endpoint.blockKey) ?: return EndpointOutcome.MissingBlock
    if (oldBlock.messageId != endpoint.messageId) return EndpointOutcome.MissingBlock
    val newBlock = newDocument.block(endpoint.blockKey) ?: return EndpointOutcome.MissingBlock
    if (newBlock.messageId != endpoint.messageId) return EndpointOutcome.MissingBlock
    val resolved = reconcileBlockEndpoint(oldBlock, newBlock, endpoint) ?: return EndpointOutcome.Unconfirmed
    return EndpointOutcome.Resolved(resolved)
}

private fun reconcileBlockEndpoint(
    oldBlock: SelectionBlock,
    newBlock: SelectionBlock,
    endpoint: SelectionEndpoint,
): SelectionEndpoint? {
    if (oldBlock.kind == SelectionBlockKind.ATOM) {
        if (newBlock.kind != SelectionBlockKind.ATOM) return null
        return SelectionEndpoint(newBlock.messageId, newBlock.key, 0, atomic = true)
    }
    val oldOffset = if (endpoint.atomic) 0 else endpoint.offset.coerceIn(0, oldBlock.text.length)
    val mapped = mapTextOffset(oldBlock.text, oldOffset, newBlock.text) ?: return null
    if (endpoint.atomic || newBlock.kind == SelectionBlockKind.ATOM) {
        return SelectionEndpoint(newBlock.messageId, newBlock.key, 0, atomic = true)
    }
    val snapped = snapOffsetToGrapheme(newBlock.text, mapped, biasAfter = false)
    return SelectionEndpoint(newBlock.messageId, newBlock.key, snapped, atomic = false)
}

private fun mapTextOffset(oldText: String, oldOffset: Int, newText: String): Int? {
    val offset = oldOffset.coerceIn(0, oldText.length)
    if (oldText == newText) return offset
    if (newText.startsWith(oldText)) return offset
    if (oldText.startsWith(newText)) return offset.coerceAtMost(newText.length)
    mapSoftBreakOffset(oldText, offset, newText)?.let { return it }
    val occurrence = newText.indexOf(oldText)
    if (occurrence >= 0) return (occurrence + offset).coerceIn(0, newText.length)
    return mapContextWindowOffset(oldText, offset, newText)
}

private fun mapSoftBreakOffset(oldText: String, oldOffset: Int, newText: String): Int? {
    val mapped = IntArray(oldText.length + 1)
    var oldIndex = 0
    var newIndex = 0
    while (oldIndex < oldText.length) {
        if (isSoftBreakWhitespace(oldText[oldIndex])) {
            if (newIndex >= newText.length || !isSoftBreakWhitespace(newText[newIndex])) return null
            val oldStart = oldIndex
            val newStart = newIndex
            while (oldIndex < oldText.length && isSoftBreakWhitespace(oldText[oldIndex])) oldIndex++
            while (newIndex < newText.length && isSoftBreakWhitespace(newText[newIndex])) newIndex++
            val oldLength = oldIndex - oldStart
            val newLength = newIndex - newStart
            for (step in 1..oldLength) {
                mapped[oldStart + step] = newStart + (step.toLong() * newLength / oldLength).toInt()
            }
            continue
        }
        if (newIndex >= newText.length || newText[newIndex] != oldText[oldIndex]) return null
        oldIndex++
        newIndex++
        mapped[oldIndex] = newIndex
    }
    if (newIndex != newText.length) return null
    return mapped[oldOffset.coerceIn(0, oldText.length)]
}

private fun isSoftBreakWhitespace(char: Char): Boolean = char == ' ' || char == '\n' || char == '\r' || char == '\t'

private fun mapContextWindowOffset(oldText: String, oldOffset: Int, newText: String): Int? {
    if (oldText.length <= CONTEXT_WINDOW_SIZE) return null
    val windowStart = (oldOffset - CONTEXT_WINDOW_SIZE / 2).coerceIn(0, oldText.length - CONTEXT_WINDOW_SIZE)
    val window = oldText.substring(windowStart, windowStart + CONTEXT_WINDOW_SIZE)
    val found = newText.indexOf(window)
    if (found < 0) return null
    return (found + oldOffset - windowStart).coerceIn(0, newText.length)
}

private fun shrinkEnd(
    oldDocument: SelectionDocument,
    newDocument: SelectionDocument,
    oldRange: SelectionRange,
): SelectionEndpoint? {
    val anchorIndex = oldDocument.indexOfKey(oldRange.anchor.blockKey) ?: return null
    val focusIndex = oldDocument.indexOfKey(oldRange.focus.blockKey) ?: return null
    if (anchorIndex >= focusIndex) return null
    for (index in (focusIndex - 1) downTo anchorIndex) {
        val oldBlock = oldDocument.blocks[index]
        val endEndpoint =
            reconcileEndpoint(oldDocument, newDocument, boundaryEndpoint(oldBlock, oldBlock.text.length)) ?: continue
        if (index > anchorIndex) {
            reconcileEndpoint(oldDocument, newDocument, boundaryEndpoint(oldBlock, 0)) ?: continue
        }
        return endEndpoint
    }
    return null
}

private fun shrinkStart(
    oldDocument: SelectionDocument,
    newDocument: SelectionDocument,
    oldRange: SelectionRange,
): SelectionEndpoint? {
    val anchorIndex = oldDocument.indexOfKey(oldRange.anchor.blockKey) ?: return null
    val focusIndex = oldDocument.indexOfKey(oldRange.focus.blockKey) ?: return null
    if (anchorIndex >= focusIndex) return null
    for (index in (anchorIndex + 1)..focusIndex) {
        val oldBlock = oldDocument.blocks[index]
        val startEndpoint = reconcileEndpoint(oldDocument, newDocument, boundaryEndpoint(oldBlock, 0)) ?: continue
        if (index < focusIndex) {
            reconcileEndpoint(oldDocument, newDocument, boundaryEndpoint(oldBlock, oldBlock.text.length)) ?: continue
        }
        return startEndpoint
    }
    return null
}

internal fun boundaryEndpoint(block: SelectionBlock, offset: Int): SelectionEndpoint =
    if (block.kind == SelectionBlockKind.ATOM) {
        SelectionEndpoint(block.messageId, block.key, 0, atomic = true)
    } else {
        SelectionEndpoint(block.messageId, block.key, offset.coerceIn(0, block.text.length), atomic = false)
    }

private fun isMeaningfulRange(document: SelectionDocument, range: SelectionRange): Boolean {
    if (range.anchor.blockKey != range.focus.blockKey) return true
    val block = document.block(range.anchor.blockKey) ?: return false
    if (block.kind == SelectionBlockKind.ATOM || range.anchor.atomic || range.focus.atomic) return true
    return range.anchor.offset != range.focus.offset
}

private const val CONTEXT_WINDOW_SIZE = 24

internal fun thoughtBodyKey(id: String): String = "$id:thought:body"
internal fun toolCommandKey(id: String): String = "$id:tool:command"
internal fun toolOutputKey(id: String): String = "$id:tool:output"
internal fun toolFileKey(id: String, index: Int): String = "$id:tool:file:$index"
internal fun childTextKey(id: String): String = "$id:child:text"
internal fun childPathKey(id: String): String = "$id:child:path"
internal fun chatSessionTitleKey(id: String): String = "$id:chatsession:title"
internal fun systemTitleKey(id: String): String = "$id:system:title"
internal fun systemTextKey(id: String): String = "$id:system:text"
internal fun subagentTitleKey(memberId: String): String = "$memberId:subagent:title"
internal fun completionTitleKey(itemId: String): String = "$itemId:completion:title"
internal fun turnSummaryKey(anchorId: String): String = "$anchorId:turn:summary"
internal fun turnErrorKey(anchorId: String): String = "$anchorId:turn:error"
internal fun turnChangesTitleKey(anchorId: String): String = "$anchorId:turn:changes:title"
internal fun turnChangesErrorKey(anchorId: String): String = "$anchorId:turn:changes:error"
internal fun turnChangesFileKey(anchorId: String, index: Int): String = "$anchorId:turn:changes:file:$index"
internal fun userBodyKey(id: String): String = "$id:user:body"
internal fun userFileKey(id: String, index: Int): String = "$id:user:file:$index"
internal fun userCommandKey(id: String): String = "$id:user:command"
internal fun userAttachKey(id: String, index: Int): String = "$id:user:attach:$index"

internal fun interface PlainTextClipboard {
    fun writePlainText(text: String)
}

internal sealed interface CopyResult {
    data object IgnoredEmpty : CopyResult

    data object Copied : CopyResult

    data object Failed : CopyResult
}

internal fun copySelectionToClipboard(
    document: SelectionDocument,
    range: SelectionRange?,
    codeContributions: Map<String, List<IntRange>> = emptyMap(),
    clipboard: PlainTextClipboard,
): CopyResult {
    val normalized = range?.let { document.normalizeRange(it.anchor, it.focus) } ?: return CopyResult.IgnoredEmpty
    val text = document.serializeSelection(normalized, codeContributions)
    if (text.isEmpty()) return CopyResult.IgnoredEmpty
    return try {
        clipboard.writePlainText(text)
        CopyResult.Copied
    } catch (_: Exception) {
        CopyResult.Failed
    }
}

internal fun SelectionDocument.serializeSelection(
    range: SelectionRange,
    codeContributions: Map<String, List<IntRange>> = emptyMap(),
): String {
    val fragments = selectedFragments(range, codeContributions)
    if (fragments.isEmpty()) return ""
    val emitted = fragments.mapNotNull { fragment ->
        fragmentText(fragment)
            .takeUnless { it.isEmpty() && fragment.block.tableCell == null }
            ?.let { fragment to it }
    }
    if (emitted.none { entry -> entry.second.isNotEmpty() }) return ""

    val joined = buildString {
        emitted.forEachIndexed { index, (fragment, text) ->
            if (index > 0) append(separator(emitted[index - 1].first.block, fragment.block))
            append(text)
        }
    }
    return normalizeNewlines(joined)
}

private fun fragmentText(fragment: SelectedFragment): String {
    val text = fragment.block.text
    val start = fragment.start.coerceIn(0, text.length)
    val end = fragment.end.coerceIn(0, text.length)
    if (start >= end) return ""
    return text.substring(start, end)
}

private fun normalizeNewlines(text: String): String = text.replace("\r\n", "\n").replace('\r', '\n')

private fun separator(previous: SelectionBlock, current: SelectionBlock): String {
    // Only resolver contributions repeat a key; adjacent same-key fragments
    // concatenate without a separator regardless of block kind.
    if (previous.key == current.key) return ""
    if (previous.messageId != current.messageId) return "\n\n"
    if (previous.tableCell != null || current.tableCell != null) {
        val previousCell = previous.tableCell
        val currentCell = current.tableCell
        if (previousCell != null && currentCell != null && previousCell.tableKey == currentCell.tableKey) {
            return if (previousCell.row == currentCell.row) "\t" else "\n"
        }
        return "\n\n"
    }
    return when (current.join) {
        SelectionJoin.INLINE ->
            if (current.inlineGroup != null && current.inlineGroup == previous.inlineGroup) " " else "\n\n"

        SelectionJoin.TABLE_CELL -> "\t"

        SelectionJoin.NEWLINE -> "\n"

        SelectionJoin.BLOCK -> "\n\n"
    }
}

internal class IntelliJPlainTextClipboard : PlainTextClipboard {
    override fun writePlainText(text: String) {
        CopyPasteManager.getInstance().setContents(StringSelection(text))
    }
}
