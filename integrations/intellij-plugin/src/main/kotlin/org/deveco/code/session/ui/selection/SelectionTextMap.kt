package org.deveco.code.session.ui.selection

internal enum class InlineAtomKind {
    OBJECT_CHIP,
    INLINE_MATH,
}

internal data class InlineAtomRange(val copyStart: Int, val copyEnd: Int, val kind: InlineAtomKind)

/** Painted-to-copy boundary map; [IntRange] is half-open (first start, last exclusive end). */
internal interface SelectionTextMap {
    val renderedLength: Int
    val atoms: List<InlineAtomRange>

    fun copyOffsetForRenderedOffset(offset: Int): Int

    fun copyRangeForRenderedRange(start: Int, end: Int): IntRange

    fun renderedRangeForCopyRange(start: Int, end: Int): IntRange?

    companion object {
        fun identity(length: Int): SelectionTextMap = proportional(length, length)

        /** Unequal spans map any non-empty range on either side to the full opposing span. */
        fun proportional(renderedLength: Int, copyLength: Int): SelectionTextMap {
            val rendered = renderedLength.coerceAtLeast(0)
            val copy = copyLength.coerceAtLeast(0)
            return PiecewiseSelectionTextMap(rendered, copy, listOf(SelectionTextSegment(0, rendered, 0, copy)))
        }
    }
}

internal data class SelectionTextSegment(
    val renderedStart: Int,
    val renderedEnd: Int,
    val copyStart: Int,
    val copyEnd: Int,
    val atomKind: InlineAtomKind? = null,
)

internal fun selectionTextMap(
    renderedLength: Int,
    copyLength: Int,
    segments: List<SelectionTextSegment>,
): SelectionTextMap = PiecewiseSelectionTextMap(renderedLength, copyLength, segments)

/** Keeps painted trailing whitespace offsets while mapping them to the trimmed copy end. */
internal fun trimEndTextMap(rawText: String, trimmedText: String = rawText.trimEnd()): SelectionTextMap {
    if (rawText.length == trimmedText.length) return SelectionTextMap.identity(trimmedText.length)
    return selectionTextMap(
        rawText.length,
        trimmedText.length,
        listOf(
            SelectionTextSegment(0, trimmedText.length, 0, trimmedText.length),
            SelectionTextSegment(trimmedText.length, rawText.length, trimmedText.length, trimmedText.length),
        ),
    )
}

private class PiecewiseSelectionTextMap(
    override val renderedLength: Int,
    private val copyLength: Int,
    private val segments: List<SelectionTextSegment>,
) : SelectionTextMap {
    override val atoms: List<InlineAtomRange> = segments.mapNotNull { segment ->
        val kind = segment.atomKind ?: return@mapNotNull null
        if (segment.copyEnd <= segment.copyStart) return@mapNotNull null
        InlineAtomRange(segment.copyStart, segment.copyEnd, kind)
    }

    override fun copyOffsetForRenderedOffset(offset: Int): Int {
        val position = offset.coerceIn(0, renderedLength)
        if (segments.isEmpty()) return 0
        for (segment in segments) {
            if (position < segment.renderedStart) return segment.copyStart
            if (position < segment.renderedEnd) return mapRenderedBoundary(segment, position)
        }
        return segments.last().copyEnd
    }

    override fun copyRangeForRenderedRange(start: Int, end: Int): IntRange {
        val low = minOf(start, end).coerceIn(0, renderedLength)
        val high = maxOf(start, end).coerceIn(0, renderedLength)
        if (low == high) {
            val boundary = copyOffsetForRenderedOffset(low)
            return boundary..boundary
        }
        var copyLow = Int.MAX_VALUE
        var copyHigh = Int.MIN_VALUE
        for (segment in segments) {
            if (segment.renderedEnd <= low || segment.renderedStart >= high) continue
            val renderedSpan = segment.renderedEnd - segment.renderedStart
            val copySpan = segment.copyEnd - segment.copyStart
            if (renderedSpan <= 0 || copySpan <= 0) continue
            if (segment.atomKind != null || renderedSpan != copySpan) {
                copyLow = minOf(copyLow, segment.copyStart)
                copyHigh = maxOf(copyHigh, segment.copyEnd)
            } else {
                val overlapStart = maxOf(low, segment.renderedStart)
                val overlapEnd = minOf(high, segment.renderedEnd)
                copyLow = minOf(copyLow, segment.copyStart + overlapStart - segment.renderedStart)
                copyHigh = maxOf(copyHigh, segment.copyStart + overlapEnd - segment.renderedStart)
            }
        }
        if (copyLow > copyHigh) {
            val boundary = copyOffsetForRenderedOffset(low)
            return boundary..boundary
        }
        return copyLow..copyHigh
    }

    override fun renderedRangeForCopyRange(start: Int, end: Int): IntRange? {
        val low = minOf(start, end).coerceIn(0, copyLength)
        val high = maxOf(start, end).coerceIn(0, copyLength)
        if (low == high) return null
        var renderedLow = Int.MAX_VALUE
        var renderedHigh = Int.MIN_VALUE
        for (segment in segments) {
            if (segment.copyEnd <= low || segment.copyStart >= high) continue
            val renderedSpan = segment.renderedEnd - segment.renderedStart
            val copySpan = segment.copyEnd - segment.copyStart
            if (renderedSpan <= 0 || copySpan <= 0) continue
            if (segment.atomKind != null || renderedSpan != copySpan) {
                renderedLow = minOf(renderedLow, segment.renderedStart)
                renderedHigh = maxOf(renderedHigh, segment.renderedEnd)
            } else {
                val overlapStart = maxOf(low, segment.copyStart)
                val overlapEnd = minOf(high, segment.copyEnd)
                renderedLow = minOf(renderedLow, segment.renderedStart + overlapStart - segment.copyStart)
                renderedHigh = maxOf(renderedHigh, segment.renderedStart + overlapEnd - segment.copyStart)
            }
        }
        if (renderedLow > renderedHigh) return null
        return renderedLow..renderedHigh
    }

    private fun mapRenderedBoundary(segment: SelectionTextSegment, position: Int): Int {
        if (position <= segment.renderedStart) return segment.copyStart
        if (position >= segment.renderedEnd) return segment.copyEnd
        val renderedSpan = segment.renderedEnd - segment.renderedStart
        val copySpan = segment.copyEnd - segment.copyStart
        if (copySpan <= 0 || renderedSpan <= 0) return segment.copyStart
        if (renderedSpan == copySpan) return segment.copyStart + position - segment.renderedStart
        val scaled = (position - segment.renderedStart).toLong() * copySpan / renderedSpan
        return (segment.copyStart + scaled.toInt()).coerceIn(segment.copyStart, segment.copyEnd)
    }
}

/** Maps painted `"$ " + command` to the bare command; selecting only the `"$ "` prefix yields empty copy. */
internal fun bashCommandTextMap(commandLength: Int): SelectionTextMap {
    val length = commandLength.coerceAtLeast(0)
    return selectionTextMap(
        length + 2,
        length,
        listOf(SelectionTextSegment(0, 2, 0, 0), SelectionTextSegment(2, length + 2, 0, length)),
    )
}

internal data class ChatSessionTitleParts(val action: String, val title: String?, val status: String?) {
    val rendered: String
    val titleStart: Int
    val titleEnd: Int

    init {
        val builder = StringBuilder(action)
        var start = -1
        var end = -1
        if (title != null) {
            builder.append(" · ")
            start = builder.length
            builder.append(title)
            end = builder.length
        }
        if (status != null) builder.append(" · ").append(status)
        rendered = builder.toString()
        titleStart = start
        titleEnd = end
    }
}

internal fun chatSessionTitleParts(action: String, title: String?, status: String?): ChatSessionTitleParts =
    ChatSessionTitleParts(action, title?.takeIf { it.isNotBlank() }, status?.takeIf { it.isNotBlank() })

/** Maps painted title line to title text; action/separators/status are zero-width decoration. */
internal fun chatSessionTitleTextMap(parts: ChatSessionTitleParts): SelectionTextMap {
    val renderedLength = parts.rendered.length
    if (parts.title == null || parts.titleStart < 0 || parts.titleEnd <= parts.titleStart) {
        return selectionTextMap(
            renderedLength,
            0,
            listOf(SelectionTextSegment(0, renderedLength, 0, 0)),
        )
    }
    val copyLength = parts.titleEnd - parts.titleStart
    val segments = buildList {
        if (parts.titleStart > 0) add(SelectionTextSegment(0, parts.titleStart, 0, 0))
        add(SelectionTextSegment(parts.titleStart, parts.titleEnd, 0, copyLength))
        if (parts.titleEnd < renderedLength) {
            add(SelectionTextSegment(parts.titleEnd, renderedLength, copyLength, copyLength))
        }
    }
    return selectionTextMap(renderedLength, copyLength, segments)
}

/** Maps middle-ellipsized rendered path to full path; `…` is an atom covering the omitted middle. */
internal fun middleEllipsisTextMap(rendered: String, full: String): SelectionTextMap {
    if (rendered == full) return SelectionTextMap.identity(full.length)
    val ellipsis = rendered.indexOf('…')
    if (ellipsis < 0) return SelectionTextMap.proportional(rendered.length, full.length)
    val prefix = rendered.substring(0, ellipsis)
    val suffix = rendered.substring(ellipsis + 1)
    if (!full.startsWith(prefix) || !full.endsWith(suffix) || prefix.length + suffix.length > full.length) {
        return SelectionTextMap.proportional(rendered.length, full.length)
    }
    val omittedStart = prefix.length
    val omittedEnd = full.length - suffix.length
    val segments = buildList {
        if (prefix.isNotEmpty()) add(SelectionTextSegment(0, ellipsis, 0, omittedStart))
        add(SelectionTextSegment(ellipsis, ellipsis + 1, omittedStart, omittedEnd))
        if (suffix.isNotEmpty()) add(SelectionTextSegment(ellipsis + 1, rendered.length, omittedEnd, full.length))
    }
    return selectionTextMap(rendered.length, full.length, segments)
}
