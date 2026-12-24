package org.deveco.code.session.panel

/** Random-access line view used to copy only the bounded tail of a platform buffer. */
internal interface TerminalTextLineView {
    val length: Int
    val wrapped: Boolean

    fun charAt(index: Int): Char
}

private data class TerminalTailFragment(val text: String, val wrapped: Boolean)

/** JediTerm stores a U+E000 filler cell after every double-width character; it is not text. */
internal fun stripTerminalWideCharFillers(text: String): String =
    if (text.indexOf('\uE000') < 0) text else text.replace("\uE000", "")

internal fun projectTerminalSelection(text: String, maxChars: Int, maxLines: Int): CapturedTerminalOutput {
    require(maxChars > 0)
    require(maxLines > 0)

    val lines = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
    val keptLines = lines.take(maxLines)
    val projected = buildString(minOf(text.length, maxChars)) {
        var remaining = maxChars
        for ((index, line) in keptLines.withIndex()) {
            val separator = if (index == 0) 0 else 1
            if (remaining < separator) break
            if (separator > 0) {
                append('\n')
                remaining--
            }
            val available = minOf(line.length, remaining)
            var taken = available
            if (taken > 0 && taken < line.length &&
                line[taken - 1].isHighSurrogate() &&
                line[taken].isLowSurrogate()
            ) {
                taken--
            }
            append(line, 0, taken)
            remaining -= taken
            if (taken < line.length) break
        }
    }
    return CapturedTerminalOutput(
        projected,
        truncated = projected.length < text.replace("\r\n", "\n").replace('\r', '\n').length ||
            keptLines.size < lines.size,
    )
}

internal fun projectTerminalTail(
    lines: List<TerminalTextLineView>,
    maxChars: Int,
    maxLines: Int,
    hasEarlierLines: Boolean = false,
): CapturedTerminalOutput {
    require(maxChars > 0)
    require(maxLines > 0)

    var end = lines.lastIndex
    while (end >= 0 && trailingTextLength(lines[end]) == 0) end--
    if (end < 0) return CapturedTerminalOutput("", hasEarlierLines)

    val fragments = ArrayList<TerminalTailFragment>(minOf(end + 1, maxLines))
    var cursor = end
    var remaining = maxChars
    var truncated = hasEarlierLines

    while (cursor >= 0 && fragments.size < maxLines && remaining > 0) {
        val line = lines[cursor]
        val length = trailingTextLength(line)
        val separator = if (fragments.isEmpty() || line.wrapped) 0 else 1
        val available = remaining - separator
        if (available <= 0) {
            truncated = true
            break
        }
        var taken = minOf(length, available)
        var start = length - taken
        // Never cut between a high and low surrogate: drop the orphaned low surrogate
        // instead of emitting a broken emoji.
        val cutInsidePair = start > 0 && taken > 0 &&
            line.charAt(start).isLowSurrogate() &&
            line.charAt(start - 1).isHighSurrogate()
        if (cutInsidePair) {
            start++
            taken--
        }
        if (taken <= 0) {
            truncated = true
            break
        }
        val text = buildString(taken) {
            for (index in start until length) append(line.charAt(index))
        }
        if (separator > 0) remaining--
        remaining -= taken
        fragments += TerminalTailFragment(text, line.wrapped)
        if (taken < length) truncated = true
        cursor--
    }
    if (cursor >= 0) truncated = true

    val text = buildString((maxChars - remaining).coerceAtLeast(0)) {
        for (index in fragments.lastIndex downTo 0) {
            val fragment = fragments[index]
            append(fragment.text)
            if (index > 0 && !fragment.wrapped) append('\n')
        }
    }
    return CapturedTerminalOutput(text, truncated)
}

private fun trailingTextLength(line: TerminalTextLineView): Int {
    var end = line.length
    while (end > 0 && line.charAt(end - 1).isWhitespace()) end--
    return end
}
