package org.deveco.code.session.ui.markdown

import org.deveco.code.session.model.sessionFindRunKeyForMarkdown
import org.deveco.code.session.ui.CHIP_KIND_CODE
import org.deveco.code.session.ui.CHIP_KIND_FILE
import org.deveco.code.session.ui.CHIP_KIND_LINK
import org.deveco.code.session.ui.localFileDisplayName
import org.deveco.code.session.ui.localFileTarget
import org.deveco.code.session.ui.selection.InlineAtomKind
import org.deveco.code.session.ui.selection.SelectionBlock
import org.deveco.code.session.ui.selection.SelectionBuildOptions
import org.deveco.code.session.ui.selection.SelectionJoin
import org.deveco.code.session.ui.selection.SelectionTextMap
import org.deveco.code.session.ui.selection.SelectionTextSegment
import org.deveco.code.session.ui.selection.TableCellPos
import org.deveco.code.session.ui.selection.selectionTextMap
import java.util.IdentityHashMap

/** Structural keys for one parsed Markdown message; empty inline lists share a singleton, so renderers must use [cellKeyOf]/[summaryKeyOf]. */
internal class MarkdownSelectionKeys(
    blocks: List<MarkdownBlockNode>,
    private val messageId: String,
    private val detailsScope: String?,
) {
    private val inlineKeys = IdentityHashMap<List<MarkdownInlineNode>, String>()
    private val nodeKeys = IdentityHashMap<MarkdownBlockNode, String>()
    private val tableKeys = IdentityHashMap<MarkdownBlockNode.Table, String>()
    private val detailsKeys = IdentityHashMap<MarkdownBlockNode.Details, String>()
    private val alertKeys = IdentityHashMap<MarkdownBlockNode.BlockQuote, String>()
    private val listMarkerKeys = IdentityHashMap<MarkdownBlockNode, List<String>>()
    private val definitionTermKeys = IdentityHashMap<MarkdownBlockNode.DefinitionList, List<String>>()
    private val footnoteLabelKeys = IdentityHashMap<MarkdownBlockNode.FootnoteSection, List<String>>()

    init {
        visitBlocks(blocks, "")
    }
    fun keyOf(inlines: List<MarkdownInlineNode>): String = (if (inlines.isNotEmpty()) inlineKeys[inlines] else null)
        ?: "$messageId:md:${sessionFindRunKeyForMarkdown(plainText(inlines, display = true))}"
    fun blockKeyOf(block: MarkdownBlockNode): String = nodeKeys[block] ?: when (block) {
        is MarkdownBlockNode.Table -> tableKeyOf(block)
        is MarkdownBlockNode.Details -> summaryKeyOf(block)
        else -> "$messageId:md:${block.hashCode()}"
    }
    fun summaryKeyOf(details: MarkdownBlockNode.Details): String =
        nodeKeys[details] ?: "$messageId:md:${details.hashCode()}"
    fun tableKeyOf(table: MarkdownBlockNode.Table): String =
        tableKeys[table] ?: "$messageId:md:table:${sessionFindRunKeyForMarkdown(tableToMarkdown(table))}"
    fun detailsKeyOf(details: MarkdownBlockNode.Details): String = detailsKeys[details] ?: run {
        val scope = detailsScope?.let { "$it|" }.orEmpty()
        "details:$scope" + sessionFindRunKeyForMarkdown(plainText(details.summary, display = true))
    }
    fun cellKeyOf(table: MarkdownBlockNode.Table, row: Int, column: Int): String = "${tableKeyOf(table)}:$row:$column"
    internal fun markerKeyOf(list: MarkdownBlockNode, itemIndex: Int): String =
        listMarkerKeys[list]?.getOrNull(itemIndex) ?: "$messageId:md:list.marker.$itemIndex"
    internal fun alertKeyOf(block: MarkdownBlockNode.BlockQuote): String =
        alertKeys[block] ?: "$messageId:md:blockquote.alert"
    internal fun definitionTermKeyOf(list: MarkdownBlockNode.DefinitionList, itemIndex: Int): String =
        definitionTermKeys[list]?.getOrNull(itemIndex) ?: "$messageId:md:definition.term.$itemIndex"
    internal fun footnoteLabelKeyOf(section: MarkdownBlockNode.FootnoteSection, itemIndex: Int): String =
        footnoteLabelKeys[section]?.getOrNull(itemIndex) ?: "$messageId:md:footnote.label.$itemIndex"
    private fun mdKey(path: String): String = "$messageId:md:$path"
    private fun visitBlocks(blocks: List<MarkdownBlockNode>, path: String) {
        blocks.forEachIndexed { index, block ->
            val blockPath = if (path.isEmpty()) index.toString() else "$path.$index"
            when (block) {
                is MarkdownBlockNode.Paragraph -> recordInlineBlock(block, blockPath, block.inlines)

                is MarkdownBlockNode.Heading -> recordInlineBlock(block, blockPath, block.inlines)

                is MarkdownBlockNode.CodeBlock, is MarkdownBlockNode.MathBlock, is MarkdownBlockNode.HtmlBlock ->
                    nodeKeys[block] = mdKey(blockPath)

                is MarkdownBlockNode.BlockQuote -> {
                    nodeKeys[block] = mdKey(blockPath)
                    alertKeys[block] = mdKey("$blockPath.alert")
                    visitBlocks(block.children, blockPath)
                }

                is MarkdownBlockNode.BulletList -> visitList(block, block.items, blockPath)

                is MarkdownBlockNode.OrderedList -> visitList(block, block.items, blockPath)

                is MarkdownBlockNode.Table -> {
                    val tableKey = "$messageId:md:table:$blockPath"
                    tableKeys[block] = tableKey
                    nodeKeys[block] = tableKey
                    block.header.forEachIndexed { column, inlines -> recordInlineKey(inlines, "$tableKey:0:$column") }
                    block.rows.forEachIndexed { rowIndex, row ->
                        row.forEachIndexed { column, inlines ->
                            recordInlineKey(inlines, "$tableKey:${rowIndex + 1}:$column")
                        }
                    }
                }

                is MarkdownBlockNode.DefinitionList -> {
                    nodeKeys[block] = mdKey(blockPath)
                    definitionTermKeys[block] = block.items.mapIndexed { itemIndex, item ->
                        val termKey = mdKey("$blockPath.dt$itemIndex")
                        recordInlineKey(item.term, termKey)
                        item.definitions.forEachIndexed { definitionIndex, definition ->
                            visitBlocks(definition, "$blockPath.d$definitionIndex")
                        }
                        termKey
                    }
                }

                is MarkdownBlockNode.Details -> {
                    detailsKeys[block] = (detailsScope?.let { "$it|" }.orEmpty()) + blockPath
                    val summaryKey = mdKey(blockPath)
                    nodeKeys[block] = summaryKey
                    recordInlineKey(block.summary, summaryKey)
                    visitBlocks(block.children, blockPath)
                }

                is MarkdownBlockNode.FootnoteSection -> {
                    nodeKeys[block] = mdKey(blockPath)
                    footnoteLabelKeys[block] = block.items.indices.map { mdKey("$blockPath.f$it.label") }
                    block.items.forEachIndexed { i, item -> visitBlocks(item.children, "$blockPath.f$i") }
                }

                MarkdownBlockNode.ThematicBreak -> nodeKeys[block] = mdKey(blockPath)
            }
        }
    }
    private fun recordInlineBlock(block: MarkdownBlockNode, path: String, inlines: List<MarkdownInlineNode>) {
        val blockKey = mdKey(path)
        nodeKeys[block] = blockKey
        recordInlineKey(inlines, blockKey)
    }
    private fun recordInlineKey(inlines: List<MarkdownInlineNode>, blockKey: String) {
        if (inlines.isNotEmpty()) inlineKeys[inlines] = blockKey
    }
    private fun visitList(list: MarkdownBlockNode, items: List<MarkdownListItem>, blockPath: String) {
        nodeKeys[list] = mdKey(blockPath)
        listMarkerKeys[list] = items.indices.map { itemIndex -> mdKey("$blockPath.i$itemIndex.marker") }
        items.forEachIndexed { itemIndex, item -> visitBlocks(item.children, "$blockPath.i$itemIndex") }
    }
}
internal const val CHIP_GAP_TEXT = " "
internal const val CHIP_HUG_GAP_TEXT = "\u2009"
internal const val CHIP_ICON_SLOT_TEXT = " "
private const val LEFT_HUG_NEIGHBOURS = "([{\"'（《「『【、。，,；;：:！!？?…"
private const val RIGHT_HUG_NEIGHBOURS = ")]}\"'）》」』】、。，,；;：:！!？?…%"
internal enum class ChipGap { NORMAL, HUG }
internal data class ChipSequenceLayout(val startTrim: IntArray, val endTrim: IntArray, val gaps: List<ChipGap?>)
internal fun layoutChipSequence(renderedParts: List<String>, chipKinds: List<String?>): ChipSequenceLayout {
    val trimmed = renderedParts.toMutableList()
    val gaps = arrayOfNulls<ChipGap>(renderedParts.size)
    val startTrim = IntArray(renderedParts.size)
    val endTrim = IntArray(renderedParts.size)
    for (index in 0 until renderedParts.lastIndex) {
        val leftChip = chipKinds[index] != null
        val rightChip = chipKinds[index + 1] != null
        if (!leftChip && !rightChip) continue
        if (rightChip) {
            when (val neighbour = trimmed[index].lastOrNull()) {
                null, '\n' -> Unit

                in LEFT_HUG_NEIGHBOURS -> gaps[index] = ChipGap.HUG

                ' ', '\t' -> {
                    val removed = trimmed[index].takeLastWhile { it == ' ' || it == '\t' }.length
                    trimmed[index] = trimmed[index].substring(0, trimmed[index].length - removed)
                    endTrim[index] += removed
                    gaps[index] = ChipGap.NORMAL
                }

                else -> gaps[index] = ChipGap.NORMAL
            }
        }
        if (leftChip) {
            when (val neighbour = trimmed[index + 1].firstOrNull()) {
                null, '\n' -> Unit

                in RIGHT_HUG_NEIGHBOURS -> gaps[index] = ChipGap.HUG

                ' ', '\t' -> {
                    val removed = trimmed[index + 1].takeWhile { it == ' ' || it == '\t' }.length
                    trimmed[index + 1] = trimmed[index + 1].substring(removed)
                    startTrim[index + 1] += removed
                    gaps[index] = ChipGap.NORMAL
                }

                else -> gaps[index] = ChipGap.NORMAL
            }
        }
    }
    return ChipSequenceLayout(startTrim, endTrim, gaps.toList())
}
internal data class MarkdownInlineSelection(val copyText: String, val map: SelectionTextMap)
internal fun buildMarkdownInlineSelection(
    inlines: List<MarkdownInlineNode>,
    chips: Boolean,
    mathRenderFailed: (String) -> Boolean = { false },
): MarkdownInlineSelection {
    val pieces = buildSequencePieces(inlines, chips, mathRenderFailed)
    val segments = mutableListOf<SelectionTextSegment>()
    var renderedOffset = 0
    var copyOffset = 0
    pieces.forEach { piece ->
        val renderedEnd = renderedOffset + piece.rendered.length
        val copyEnd = copyOffset + piece.copy.length
        segments += SelectionTextSegment(renderedOffset, renderedEnd, copyOffset, copyEnd, piece.atomKind)
        renderedOffset = renderedEnd
        copyOffset = copyEnd
    }
    val copyText = buildString { pieces.forEach { append(it.copy) } }
    return MarkdownInlineSelection(copyText, selectionTextMap(renderedOffset, copyOffset, segments))
}
internal fun chipKind(node: MarkdownInlineNode): String? = when (node) {
    is MarkdownInlineNode.Code -> if (localFileTarget(node.content) != null) CHIP_KIND_FILE else CHIP_KIND_CODE
    is MarkdownInlineNode.Link -> if (localFileTarget(node.destination) != null) CHIP_KIND_FILE else CHIP_KIND_LINK
    else -> null
}
private data class InlinePiece(val rendered: String, val copy: String, val atomKind: InlineAtomKind? = null)
private data class BuiltPart(val pieces: List<InlinePiece>, val kind: String?) {
    val renderedText: String = buildString { pieces.forEach { append(it.rendered) } }
}
private data class TrimmedPieces(val kept: List<InlinePiece>, val removedCopy: String)
private data class TrimmedPart(val pieces: List<InlinePiece>, val removedPrefix: String, val removedSuffix: String)
private fun buildSequencePieces(
    nodes: List<MarkdownInlineNode>,
    chips: Boolean,
    mathRenderFailed: (String) -> Boolean,
): List<InlinePiece> {
    if (nodes.isEmpty()) return emptyList()
    val parts = nodes.map { node ->
        BuiltPart(buildNodePieces(node, chips, mathRenderFailed), if (chips) chipKind(node) else null)
    }
    val layout = layoutChipSequence(parts.map { it.renderedText }, parts.map { it.kind })
    val trimmedParts = parts.mapIndexed { index, part ->
        val trimmedFront = trimFront(part.pieces, layout.startTrim[index])
        val trimmedBack = trimBack(trimmedFront.kept, layout.endTrim[index])
        TrimmedPart(trimmedBack.kept, trimmedFront.removedCopy, trimmedBack.removedCopy)
    }
    val pieces = mutableListOf<InlinePiece>()
    trimmedParts.forEachIndexed { index, part ->
        pieces.addAll(part.pieces)
        if (index < trimmedParts.lastIndex) {
            val gapCopy = part.removedSuffix + trimmedParts[index + 1].removedPrefix
            layout.gaps[index]?.let { gap ->
                pieces.add(InlinePiece(if (gap == ChipGap.HUG) CHIP_HUG_GAP_TEXT else CHIP_GAP_TEXT, gapCopy))
            }
        }
    }
    return pieces.filterNot { it.rendered.isEmpty() && it.copy.isEmpty() }
}
private fun buildNodePieces(
    node: MarkdownInlineNode,
    chips: Boolean,
    mathRenderFailed: (String) -> Boolean,
): List<InlinePiece> = when (node) {
    is MarkdownInlineNode.Text -> plain(node.text)
    is MarkdownInlineNode.Code -> buildCodePieces(node, chips)
    is MarkdownInlineNode.Math -> buildMathPieces(node, mathRenderFailed)
    is MarkdownInlineNode.Emphasis -> buildSequencePieces(node.children, chips, mathRenderFailed)
    is MarkdownInlineNode.Strong -> buildSequencePieces(node.children, chips, mathRenderFailed)
    is MarkdownInlineNode.Strikethrough -> buildSequencePieces(node.children, chips, mathRenderFailed)
    is MarkdownInlineNode.Highlight -> buildSequencePieces(node.children, chips, mathRenderFailed)
    is MarkdownInlineNode.Subscript -> buildSequencePieces(node.children, chips, mathRenderFailed)
    is MarkdownInlineNode.Superscript -> buildSequencePieces(node.children, chips, mathRenderFailed)
    is MarkdownInlineNode.Inserted -> buildSequencePieces(node.children, chips, mathRenderFailed)
    is MarkdownInlineNode.Abbreviation -> buildSequencePieces(node.children, chips, mathRenderFailed)
    is MarkdownInlineNode.FootnoteRef -> plain(footnoteText(node))
    is MarkdownInlineNode.Link -> buildLinkPieces(node, chips, mathRenderFailed)
    is MarkdownInlineNode.Image -> plain(plainText(node.alt).ifBlank { node.source })
    MarkdownInlineNode.SoftBreak -> plain(" ")
    MarkdownInlineNode.HardBreak -> plain("\n")
    is MarkdownInlineNode.Html -> emptyList()
}
private fun buildCodePieces(node: MarkdownInlineNode.Code, chips: Boolean): List<InlinePiece> =
    if (!chips || localFileTarget(node.content) == null) {
        plain(node.content)
    } else {
        skip(CHIP_ICON_SLOT_TEXT) + atom(node.content, InlineAtomKind.OBJECT_CHIP)
    }
private fun buildMathPieces(node: MarkdownInlineNode.Math, failed: (String) -> Boolean): List<InlinePiece> =
    if (failed(node.content)) {
        plain("\u0024${node.content}\u0024")
    } else {
        atom(INLINE_MATH_PLACEHOLDER_TEXT, InlineAtomKind.INLINE_MATH, copy = node.content)
    }
private fun buildLinkPieces(
    node: MarkdownInlineNode.Link,
    chips: Boolean,
    mathRenderFailed: (String) -> Boolean,
): List<InlinePiece> {
    val target = localFileTarget(node.destination) ?: return buildSequencePieces(node.children, false, mathRenderFailed)
    val label = localFileDisplayName(target)
    return if (!chips) plain(label) else skip(CHIP_ICON_SLOT_TEXT) + atom(label, InlineAtomKind.OBJECT_CHIP)
}
private fun footnoteText(node: MarkdownInlineNode.FootnoteRef): String =
    if (node.subId > 0) "${node.number}:${node.subId}" else node.number.toString()
private fun plain(s: String): List<InlinePiece> = if (s.isEmpty()) emptyList() else listOf(InlinePiece(s, s))
private fun skip(text: String): List<InlinePiece> = if (text.isEmpty()) emptyList() else listOf(InlinePiece(text, ""))
private fun atom(rendered: String, kind: InlineAtomKind, copy: String = rendered): List<InlinePiece> =
    if (rendered.isEmpty() || copy.isEmpty()) emptyList() else listOf(InlinePiece(rendered, copy, kind))
private fun trimFront(pieces: List<InlinePiece>, count: Int): TrimmedPieces {
    if (count <= 0) return TrimmedPieces(pieces, "")
    val kept = mutableListOf<InlinePiece>()
    val removed = StringBuilder()
    var remaining = count
    pieces.forEach { piece ->
        if (remaining <= 0) {
            kept.add(piece)
            return@forEach
        }
        val renderedLength = piece.rendered.length
        if (renderedLength <= remaining) {
            removed.append(piece.copy)
            remaining -= renderedLength
            return@forEach
        }
        val keptRendered = piece.rendered.substring(remaining)
        val removedCopy = piece.copy.substring(0, remaining.coerceAtMost(piece.copy.length))
        val keptCopy = piece.copy.drop(removedCopy.length)
        kept.add(InlinePiece(keptRendered, keptCopy, piece.atomKind))
        removed.append(removedCopy)
        remaining = 0
    }
    return TrimmedPieces(kept, removed.toString())
}
private fun trimBack(pieces: List<InlinePiece>, count: Int): TrimmedPieces {
    if (count <= 0) return TrimmedPieces(pieces, "")
    val keptReversed = mutableListOf<InlinePiece>()
    val removedChunks = mutableListOf<String>()
    var remaining = count
    for (index in pieces.lastIndex downTo 0) {
        val piece = pieces[index]
        if (remaining <= 0) {
            keptReversed.add(piece)
            continue
        }
        val renderedLength = piece.rendered.length
        if (renderedLength <= remaining) {
            removedChunks.add(piece.copy)
            remaining -= renderedLength
            continue
        }
        val keptRendered = piece.rendered.substring(0, renderedLength - remaining)
        val removedLength = remaining.coerceAtMost(piece.copy.length)
        val removedCopy = piece.copy.takeLast(removedLength)
        val keptCopy = piece.copy.dropLast(removedLength)
        keptReversed.add(InlinePiece(keptRendered, keptCopy, piece.atomKind))
        removedChunks.add(removedCopy)
        remaining = 0
    }
    val removed = removedChunks.asReversed().joinToString("")
    return TrimmedPieces(keptReversed.asReversed(), removed)
}
internal fun projectMarkdownBlocks(
    blocks: List<MarkdownBlockNode>,
    messageId: String,
    keys: MarkdownSelectionKeys,
    options: SelectionBuildOptions,
): List<SelectionBlock> = MarkdownSelectionEmitter(messageId, keys, options).emitAll(blocks)
private class MarkdownSelectionEmitter(
    private val messageId: String,
    private val keys: MarkdownSelectionKeys,
    private val options: SelectionBuildOptions,
) {
    private val output = mutableListOf<SelectionBlock>()
    fun emitAll(blocks: List<MarkdownBlockNode>): List<SelectionBlock> =
        output.also { emitBlocks(blocks, 0, SelectionJoin.BLOCK, null, false) }.toList()
    private fun emitBlocks(
        blocks: List<MarkdownBlockNode>,
        depth: Int,
        firstJoin: SelectionJoin,
        firstGroup: String?,
        nested: Boolean,
    ) {
        var emitted = false
        blocks.forEach { block ->
            val join = if (emitted) SelectionJoin.BLOCK else firstJoin
            val before = output.size
            emitBlock(block, depth, join, firstGroup, emitted, nested)
            emitted = emitted || output.size > before
        }
    }
    private fun emitBlock(
        block: MarkdownBlockNode,
        depth: Int,
        join: SelectionJoin,
        firstGroup: String?,
        emitted: Boolean,
        nested: Boolean,
    ) {
        val group = if (join == SelectionJoin.INLINE) firstGroup else null
        val markerJoin = if (nested && (emitted || join == SelectionJoin.INLINE)) SelectionJoin.NEWLINE else join
        when (block) {
            is MarkdownBlockNode.Paragraph -> {
                val key = keys.blockKeyOf(block)
                val image = block.inlines.singleImage()
                if (image != null) {
                    output += SelectionBlock.atom(key, messageId, options.imageText(key, image), join, group)
                } else {
                    emitInline(key, block.inlines, true, join, group)
                }
            }

            is MarkdownBlockNode.Heading -> emitInline(keys.blockKeyOf(block), block.inlines, false, join, group)

            is MarkdownBlockNode.CodeBlock ->
                output += SelectionBlock.code(keys.blockKeyOf(block), messageId, block.content.trimEnd(), join, group)

            is MarkdownBlockNode.MathBlock -> {
                val key = keys.blockKeyOf(block)
                val latex = block.content.trimEnd()
                val text = if (options.blockMathFailed(key, block.content)) "\u0024\u0024$latex\u0024\u0024" else latex
                output += SelectionBlock.atom(key, messageId, text, join, group)
            }

            is MarkdownBlockNode.HtmlBlock -> {
                val text = markdownHtmlBlockText(block.content)
                if (text.isNotEmpty()) {
                    output += SelectionBlock.text(keys.blockKeyOf(block), messageId, text, join, null, group)
                }
            }

            is MarkdownBlockNode.BlockQuote -> {
                val alert = block.alert
                if (alert == null) {
                    emitBlocks(block.children, depth + 1, join, firstGroup, nested)
                } else {
                    val (symbol, title) = alertHeader(alert)
                    output +=
                        SelectionBlock.text(keys.alertKeyOf(block), messageId, "$symbol $title", join, null, group)
                    emitBlocks(block.children, depth + 1, SelectionJoin.BLOCK, null, nested)
                }
            }

            is MarkdownBlockNode.BulletList -> emitList(block, block.items, null, depth, markerJoin)

            is MarkdownBlockNode.OrderedList -> emitList(block, block.items, block.start, depth, markerJoin)

            is MarkdownBlockNode.Table -> emitTable(block)

            is MarkdownBlockNode.DefinitionList -> block.items.forEachIndexed { itemIndex, item ->
                val termJoin = if (itemIndex == 0) join else SelectionJoin.BLOCK
                val termGroup = if (termJoin == SelectionJoin.INLINE) firstGroup else null
                emitInline(keys.definitionTermKeyOf(block, itemIndex), item.term, false, termJoin, termGroup)
                item.definitions.forEach { emitBlocks(it, depth + 1, SelectionJoin.BLOCK, null, nested) }
            }

            is MarkdownBlockNode.Details -> {
                val summaryKey = keys.summaryKeyOf(block)
                if (block.summary.isEmpty()) {
                    output += SelectionBlock.text(summaryKey, messageId, "Details", join, null, group)
                } else {
                    emitInline(summaryKey, block.summary, false, join, group)
                }
                val detailsKey = keys.detailsKeyOf(block)
                if (options.detailsExpanded[detailsKey] ?: block.initiallyOpen) {
                    emitBlocks(block.children, depth + 1, SelectionJoin.BLOCK, null, nested)
                }
            }

            is MarkdownBlockNode.FootnoteSection -> block.items.forEachIndexed { itemIndex, item ->
                val labelKey = keys.footnoteLabelKeyOf(block, itemIndex)
                val labelJoin = if (itemIndex == 0) join else SelectionJoin.BLOCK
                output += SelectionBlock.text(labelKey, messageId, "${item.number}.", labelJoin, null, labelKey)
                emitBlocks(item.children, depth + 1, SelectionJoin.INLINE, labelKey, nested)
            }

            MarkdownBlockNode.ThematicBreak -> Unit
        }
    }
    private fun emitList(
        listBlock: MarkdownBlockNode,
        items: List<MarkdownListItem>,
        start: Int?,
        depth: Int,
        firstJoin: SelectionJoin,
    ) {
        items.forEachIndexed { itemIndex, item ->
            val glyph = when {
                item.task == true -> "\u2611"
                item.task == false -> "\u2610"
                start != null -> "${start + itemIndex}."
                depth % 3 == 1 -> "\u25E6"
                depth % 3 == 2 -> "\u25AA"
                else -> "\u2022"
            }
            val markerKey = keys.markerKeyOf(listBlock, itemIndex)
            val markerText = "  ".repeat(depth.coerceAtLeast(0)) + glyph
            val markerMap = if (glyph.length == markerText.length) {
                SelectionTextMap.identity(markerText.length)
            } else {
                SelectionTextMap.proportional(glyph.length, markerText.length)
            }
            val join = if (itemIndex == 0) firstJoin else SelectionJoin.NEWLINE
            output += SelectionBlock.text(markerKey, messageId, markerText, join, null, markerKey, markerMap)
            emitBlocks(item.children, depth + 1, SelectionJoin.INLINE, markerKey, true)
        }
    }
    private fun emitTable(table: MarkdownBlockNode.Table) {
        val tableKey = keys.tableKeyOf(table)
        val rows = listOf(0 to table.header) + table.rows.mapIndexed { index, row -> (index + 1) to row }
        rows.forEach { (rowNumber, cells) ->
            cells.forEachIndexed { column, inlines ->
                val join = when {
                    column > 0 -> SelectionJoin.TABLE_CELL
                    rowNumber == 0 -> SelectionJoin.BLOCK
                    else -> SelectionJoin.NEWLINE
                }
                val blockKey = keys.cellKeyOf(table, rowNumber, column)
                emitInline(blockKey, inlines, true, join, null, TableCellPos(tableKey, rowNumber, column))
            }
        }
    }
    private fun emitInline(
        blockKey: String,
        inlines: List<MarkdownInlineNode>,
        chips: Boolean,
        join: SelectionJoin,
        inlineGroup: String? = null,
        tableCell: TableCellPos? = null,
    ) {
        val sel = buildMarkdownInlineSelection(inlines, chips, { options.inlineMathFailed(it) })
        output += SelectionBlock.text(blockKey, messageId, sel.copyText, join, tableCell, inlineGroup, sel.map)
    }
    private fun alertHeader(alert: MarkdownAlertType): Pair<String, String> = when (alert) {
        MarkdownAlertType.NOTE -> "i" to "Note"
        MarkdownAlertType.TIP -> "\u2713" to "Tip"
        MarkdownAlertType.IMPORTANT -> "!" to "Important"
        MarkdownAlertType.WARNING -> "!" to "Warning"
        MarkdownAlertType.CAUTION -> "\u2715" to "Caution"
    }
    private fun List<MarkdownInlineNode>.singleImage(): MarkdownInlineNode.Image? = filterNot {
        (it is MarkdownInlineNode.Text && it.text.isBlank()) || it == MarkdownInlineNode.SoftBreak
    }.singleOrNull() as? MarkdownInlineNode.Image
}
