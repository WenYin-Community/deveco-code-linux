package org.deveco.code.session.ui.messages

import org.deveco.code.session.model.isMarkdownClosingFence
import org.deveco.code.session.model.parseMarkdownFenceOpening

private val TABLE_DELIMITER_CELL = Regex(""":?-{3,}:?""")

/**
 * GFM tables cannot interrupt a paragraph. Models often emit a table directly
 * under a heading or sentence without the required blank line, which makes the
 * whole table render as literal pipe-separated text.
 */
internal fun separateMarkdownTables(markdown: String): String {
    if (!markdown.contains('|')) return markdown

    val lines = markdown.split('\n')
    val output = mutableListOf<String>()
    var fence: String? = null
    var inTable = false
    var index = 0

    while (index < lines.size) {
        val line = lines[index]
        val activeFence = fence
        if (activeFence != null) {
            output.add(line)
            if (isMarkdownClosingFence(line, activeFence)) fence = null
            index++
            continue
        }
        val opening = parseMarkdownFenceOpening(line)
        if (opening != null) {
            fence = opening.fence
            output.add(line)
            index++
            continue
        }

        if (inTable) {
            if (line.isBlank() || isTableRow(line)) {
                output.add(line)
                if (line.isBlank()) inTable = false
                index++
                continue
            }
            output.add("")
            inTable = false
            continue
        }

        val delimiter = lines.getOrNull(index + 1)
        if (delimiter != null && isTableDelimiter(delimiter) && isTableHeader(line)) {
            if (output.isNotEmpty() && output.last().isNotBlank()) output.add("")
            output.add(line)
            output.add(delimiter)
            inTable = true
            index += 2
            continue
        }

        output.add(line)
        index++
    }

    return output.joinToString("\n")
}

private fun isTableHeader(line: String): Boolean = line.isNotBlank() && line.contains('|')

private fun isTableDelimiter(line: String): Boolean {
    val cells = line.trim().removePrefix("|").removeSuffix("|")
    if (!cells.contains('|')) return false
    return cells.split('|').all { cell -> TABLE_DELIMITER_CELL.matches(cell.trim()) }
}

private fun isTableRow(line: String): Boolean = line.isNotBlank() && line.contains('|')
