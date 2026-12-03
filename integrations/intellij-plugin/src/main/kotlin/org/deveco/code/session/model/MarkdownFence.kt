package org.deveco.code.session.model

internal data class MarkdownFenceOpening(val fence: String, val info: String)

private data class MarkdownFenceLine(val content: String, val indentation: Int)

/**
 * Generated Markdown sometimes escapes nested fences with zero-width
 * characters so the outer document stays intact. Those characters must not
 * prevent the inner fence from being parsed.
 */
private fun parseMarkdownFenceLine(line: String): MarkdownFenceLine {
    var cursor = 0
    var indentation = 0
    while (cursor < line.length) {
        when (line[cursor]) {
            ' ', '\t' -> {
                indentation++
                cursor++
            }
            '\u200B', '\uFEFF' -> cursor++
            else -> break
        }
    }
    return MarkdownFenceLine(line.substring(cursor), indentation)
}

internal fun parseMarkdownFenceOpening(line: String): MarkdownFenceOpening? {
    val fenceLine = parseMarkdownFenceLine(line)
    if (fenceLine.indentation > 3) return null
    val marker = fenceLine.content.firstOrNull() ?: return null
    if (marker != '`' && marker != '~') return null

    val runLength = fenceLine.content.takeWhile { it == marker }.length
    if (runLength < 3) return null
    val info = fenceLine.content.substring(runLength)
    if (marker == '`' && info.contains('`')) return null

    return MarkdownFenceOpening(fenceLine.content.substring(0, runLength), info)
}

internal fun isMarkdownClosingFence(line: String, openingFence: String): Boolean {
    val fenceLine = parseMarkdownFenceLine(line)
    if (fenceLine.indentation > 3) return false
    val trimmed = fenceLine.content.trim()
    if (trimmed.isEmpty() || trimmed[0] != openingFence[0]) return false
    val run = trimmed.takeWhile { it == openingFence[0] }.length
    return run >= openingFence.length && trimmed.drop(run).isBlank()
}

internal data class MarkdownFenceEnd(val contentEnd: Int, val closeLineEnd: Int)

/**
 * Finds the closing fence for a fenced block without treating a nested fenced
 * block as the end of the outer block. Generated Markdown often wraps a full
 * document in a `markdown` fence and includes `ts`/`kotlin` fences inside it.
 */
internal fun findMarkdownFenceEnd(
    text: String,
    contentStart: Int,
    opening: MarkdownFenceOpening,
): MarkdownFenceEnd? {
    var nestedFence: String? = null
    var cursor = contentStart
    while (cursor < text.length) {
        val closeEnd = text.indexOf('\n', cursor).let { if (it < 0) text.length else it }
        val line = text.substring(cursor, closeEnd).trimEnd('\r')
        val activeNested = nestedFence
        when {
            activeNested != null && isMarkdownClosingFence(line, activeNested) -> nestedFence = null
            activeNested != null -> Unit
            isMarkdownClosingFence(line, opening.fence) -> return MarkdownFenceEnd(cursor, closeEnd)
            else -> {
                val nestedOpening = parseMarkdownFenceOpening(line)
                if (nestedOpening != null &&
                    nestedOpening.info.isNotBlank() &&
                    nestedOpening.fence[0] == opening.fence[0] &&
                    nestedOpening.fence.length >= opening.fence.length
                ) {
                    nestedFence = nestedOpening.fence
                }
            }
        }
        cursor = if (closeEnd < text.length) closeEnd + 1 else text.length
    }
    return null
}
