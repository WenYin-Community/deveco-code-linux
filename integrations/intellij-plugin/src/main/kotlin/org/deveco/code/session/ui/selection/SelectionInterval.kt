package org.deveco.code.session.ui.selection

import java.text.BreakIterator

internal class CodeTextIndex(val text: String) {
    private val lineStarts: IntArray
    private val lineEnds: IntArray
    val lineCount: Int get() = lineStarts.size
    init {
        val breaks = text.indices.filter { text[it] == '\n' }
        lineStarts = (listOf(0) + breaks.map { it + 1 }).toIntArray()
        lineEnds = (breaks + text.length).toIntArray()
    }
    fun lineStart(line: Int): Int = lineStarts[clampLine(line)]
    fun lineEnd(line: Int): Int = lineEnds[clampLine(line)]
    fun offset(line: Int, column: Int): Int {
        val clampedLine = clampLine(line)
        val start = lineStarts[clampedLine]
        return start + column.coerceIn(0, lineEnds[clampedLine] - start)
    }
    fun lineOf(offset: Int): Int =
        lineStarts.binarySearch(offset.coerceIn(0, text.length)).let { if (it >= 0) it else -it - 2 }
    fun columnOf(offset: Int): Int = offset.coerceIn(0, text.length).let { it - lineStarts[lineOf(it)] }
    fun rowEnd(line: Int): Int {
        val clamped = clampLine(line)
        val end = lineEnds[clamped]
        val crlf = end > lineStarts[clamped] && end < text.length && text[end] == '\n' && text[end - 1] == '\r'
        return if (crlf) end - 1 else end
    }
    internal fun lineLength(line: Int): Int = lineEnds[clampLine(line)] - lineStarts[clampLine(line)]
    internal fun clampLine(line: Int): Int = line.coerceIn(0, lineStarts.lastIndex)
}
internal class CodeTextMemo {
    private class Entry(val text: String, var index: CodeTextIndex? = null, var boundaries: List<Int>? = null)
    private val entries = mutableMapOf<String, Entry>()
    fun index(blockKey: String, text: String): CodeTextIndex {
        val entry = entries[blockKey]
        if (entry != null && entry.text === text) return entry.index ?: CodeTextIndex(text).also { entry.index = it }
        return CodeTextIndex(text).also { entries[blockKey] = Entry(text, index = it) }
    }
    fun snap(blockKey: String, text: String, offset: Int, biasAfter: Boolean): Int {
        val entry = entries[blockKey]?.takeIf { it.text === text } ?: Entry(text).also { entries[blockKey] = it }
        val boundaries = entry.boundaries ?: graphemeBoundaries(text).also { entry.boundaries = it }
        return snapOffsetToGrapheme(text, offset, biasAfter, boundaries)
    }
    fun retain(predicate: (String) -> Boolean) {
        entries.keys.retainAll(predicate)
    }
    fun clear() {
        entries.clear()
    }
}
internal fun mergeRanges(ranges: List<IntRange>): List<IntRange> {
    val merged = mutableListOf<IntRange>()
    for (range in ranges) {
        val last = merged.lastOrNull()
        if (last != null && range.first <= last.last) {
            merged[merged.lastIndex] = last.first..maxOf(last.last, range.last)
        } else {
            merged += range
        }
    }
    return merged
}

internal fun rowExpandedRange(text: String, from: Int, to: Int): IntRange? =
    rowExpandedRange(CodeTextIndex(text), from, to)

internal fun rowExpandedRange(index: CodeTextIndex, from: Int, to: Int): IntRange? {
    val length = index.text.length
    val start = from.coerceIn(0, length)
    val end = to.coerceIn(0, length)
    if (start >= end) return null
    val rowStart = index.lineStart(index.lineOf(start))
    val lastRow = index.lineOf((end - 1).coerceAtLeast(0))
    val rowEnd = index.rowEnd(lastRow)
    return if (rowStart < rowEnd) rowStart..rowEnd else null
}

internal fun snapTextRangeToAtoms(block: SelectionBlock, from: Int, to: Int): IntRange? {
    val length = block.text.length
    val low = from.coerceIn(0, length)
    val high = to.coerceIn(0, length)
    var start = minOf(low, high)
    var end = maxOf(low, high)
    if (start == end) return null
    block.textMap.atoms.sortedBy { it.copyStart }.forEach { atom ->
        val atomStart = atom.copyStart.coerceIn(0, length)
        val atomEnd = atom.copyEnd.coerceIn(0, length)
        if (atomStart >= atomEnd) return@forEach
        if (start < atomEnd && end > atomStart) {
            start = minOf(start, atomStart)
            end = maxOf(end, atomEnd)
        }
    }
    return if (start < end) start..end else null
}

internal fun snapOffsetToGrapheme(text: String, offset: Int, biasAfter: Boolean): Int =
    snapOffsetToGrapheme(text, offset, biasAfter, graphemeBoundaries(text))

/** Cached-boundaries overload for hot paths; [boundaries] must be [graphemeBoundaries] of [text]. */
internal fun snapOffsetToGrapheme(text: String, offset: Int, biasAfter: Boolean, boundaries: List<Int>): Int {
    val clamped = offset.coerceIn(0, text.length)
    if (text.isEmpty()) return 0
    val found = boundaries.binarySearch(clamped)
    if (found >= 0) return clamped
    val insertion = -found - 1
    val lower = boundaries.getOrElse(insertion - 1) { 0 }
    val upper = boundaries.getOrElse(insertion) { text.length }
    val distanceToLower = clamped - lower
    val distanceToUpper = upper - clamped
    return when {
        distanceToLower < distanceToUpper -> lower
        distanceToUpper < distanceToLower -> upper
        biasAfter -> upper
        else -> lower
    }
}

// Strictly-inside inline atom offsets pick the nearest grapheme boundary inside the atom
// (ties prefer the lower boundary for left bias and the upper for right bias).
internal fun snapSelectionOffset(
    document: SelectionDocument,
    block: SelectionBlock,
    documentIndex: Int,
    rawOffset: Int,
    biasAfter: Boolean,
    dragAnchor: SelectionEndpoint?,
): Int {
    val text = block.text
    val length = text.length
    val clamped = rawOffset.coerceIn(0, length)
    val containingAtom = block.textMap.atoms.sortedBy { it.copyStart }.firstOrNull { atom ->
        val start = atom.copyStart.coerceIn(0, length)
        val end = atom.copyEnd.coerceIn(0, length)
        start < end && clamped > start && clamped < end
    } ?: return snapOffsetToGrapheme(text, clamped, biasAfter)
    val start = containingAtom.copyStart.coerceIn(0, length)
    val end = containingAtom.copyEnd.coerceIn(0, length)
    val interiorBoundaries = graphemeBoundaries(text).filter { boundary -> boundary > start && boundary < end }
    if (interiorBoundaries.isNotEmpty()) {
        val resolved = snapOffsetToGrapheme(text, clamped, biasAfter)
        return interiorBoundaries.minWithOrNull(
            compareBy<Int> { if (it >= resolved) it - resolved else resolved - it }
                .thenBy { if (biasAfter) -it else it },
        ) ?: resolved
    }
    return atomFallbackBoundary(document, documentIndex, dragAnchor, start, end, biasAfter)
}

/** Atom boundary without an inside grapheme: earlier anchors pick end, later start, inside end; bias otherwise. */
private fun atomFallbackBoundary(
    document: SelectionDocument,
    documentIndex: Int,
    dragAnchor: SelectionEndpoint?,
    start: Int,
    end: Int,
    biasAfter: Boolean,
): Int {
    val biasedBoundary = if (biasAfter) end else start
    val anchor = dragAnchor ?: return biasedBoundary
    val anchorIndex = document.indexOfKey(anchor.blockKey) ?: return biasedBoundary
    return when {
        anchorIndex < documentIndex -> end
        anchorIndex > documentIndex -> start
        anchor.offset <= start -> end
        anchor.offset >= end -> start
        else -> end
    }
}

internal fun graphemeBoundaries(text: String): List<Int> {
    val iterator = BreakIterator.getCharacterInstance()
    iterator.setText(text)
    val boundaries = mutableListOf<Int>()
    var boundary = iterator.first()
    while (boundary != BreakIterator.DONE) {
        if (isGraphemeBoundary(text, boundary)) boundaries += boundary
        boundary = iterator.next()
    }
    if (boundaries.isEmpty() || boundaries.first() != 0) boundaries.add(0, 0)
    if (boundaries.last() != text.length) boundaries += text.length
    return boundaries
}

private fun isGraphemeBoundary(text: String, index: Int): Boolean {
    if (index <= 0 || index >= text.length) return true
    if (Character.isHighSurrogate(text[index - 1]) && Character.isLowSurrogate(text[index])) return false
    val before = text.codePointBefore(index)
    val after = text.codePointAt(index)
    if (before == '\r'.code && after == '\n'.code) return false
    if (before == ZWJ || after == ZWJ || before == ZWNJ || after == ZWNJ) return false
    if (isExtendingCodePoint(after)) return false
    return true
}

private fun isExtendingCodePoint(codePoint: Int): Boolean {
    if (codePoint in 0xFE00..0xFE0F || codePoint in 0xE0100..0xE01EF) return true
    if (codePoint in 0x1F3FB..0x1F3FF || codePoint in 0xE0020..0xE007F) return true
    return when (Character.getType(codePoint)) {
        Character.NON_SPACING_MARK.toInt(), Character.COMBINING_SPACING_MARK.toInt(),
        Character.ENCLOSING_MARK.toInt(),
        -> true

        else -> false
    }
}

private const val ZWJ = 0x200D
private const val ZWNJ = 0x200C

internal class SelectionIntervalResolver {
    private class Cap(val text: String, val length: Int)
    private val caps = mutableMapOf<String, Cap>()

    fun clear() {
        caps.clear()
    }

    fun retain(predicate: (String) -> Boolean) {
        caps.keys.retainAll(predicate)
    }

    fun resolve(
        document: SelectionDocument,
        range: SelectionRange?,
        interaction: Boolean = false,
    ): Map<String, List<IntRange>> {
        if (range == null) {
            caps.clear()
            return emptyMap()
        }
        val normalized = document.normalizeRange(range.anchor, range.focus)
        if (normalized == null) {
            caps.clear()
            return emptyMap()
        }
        val startIndex = document.indexOfKey(normalized.anchor.blockKey)
        val endIndex = document.indexOfKey(normalized.focus.blockKey)
        if (startIndex == null || endIndex == null) {
            caps.clear()
            return emptyMap()
        }
        val result = linkedMapOf<String, List<IntRange>>()
        for (index in startIndex..endIndex) {
            val block = document.blocks[index]
            val previous = caps[block.key]
            val cap = when {
                interaction || previous == null -> block.text.length
                block.text.startsWith(previous.text) -> previous.length.coerceAtMost(block.text.length)
                else -> block.text.length
            }
            caps[block.key] = Cap(block.text, cap)
            result[block.key] = contribution(block, index, startIndex, endIndex, normalized, cap)
        }
        caps.keys.retainAll(result.keys)
        return result
    }

    private fun contribution(
        block: SelectionBlock,
        index: Int,
        startIndex: Int,
        endIndex: Int,
        normalized: SelectionRange,
        cap: Int,
    ): List<IntRange> {
        val length = block.text.length
        val start = index == startIndex
        val end = index == endIndex
        val atomic = block.kind == SelectionBlockKind.ATOM ||
            (start && normalized.anchor.atomic) ||
            (end && normalized.focus.atomic)
        if (atomic) return listOf(0..length)
        val from = if (start) normalized.anchor.offset.coerceIn(0, length) else 0
        val to = if (end) normalized.focus.offset.coerceIn(0, length) else minOf(length, cap.coerceIn(0, length))
        if (block.kind == SelectionBlockKind.CODE) {
            return if (from < to) listOf(from..to) else emptyList()
        }
        if (block.granularity == SelectionGranularity.ROW) {
            val expanded = rowExpandedRange(block.text, from, to)
            return if (expanded != null) listOf(expanded) else emptyList()
        }
        return plainSelectionRanges(block, from, to)
    }
}
