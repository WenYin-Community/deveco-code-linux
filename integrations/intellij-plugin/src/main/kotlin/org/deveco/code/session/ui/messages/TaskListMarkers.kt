package org.deveco.code.session.ui.messages

import org.deveco.code.session.model.isMarkdownClosingFence
import org.deveco.code.session.model.parseMarkdownFenceOpening

private val TASK_MARKER = Regex(
    """^((?: {0,3}>[ \t]?)* {0,3}(?:[-+*]|\d{1,9}[.)])[ \t]+)\[([ xX])](?=[ \t]|$)""",
)

/**
 * Renders GitHub task-list markers as checkbox glyphs so progress lists stay
 * scannable without changing completed state or mutating fenced code.
 */
internal fun renderTaskListMarkers(markdown: String): String {
    if (!markdown.contains("[ ]") && !markdown.contains("[x]") && !markdown.contains("[X]")) return markdown

    var fence: String? = null
    return markdown.lineSequence().joinToString("\n") { line ->
        val activeFence = fence
        if (activeFence != null) {
            if (isMarkdownClosingFence(line, activeFence)) fence = null
            return@joinToString line
        }

        parseMarkdownFenceOpening(line)?.let { opening ->
            fence = opening.fence
            return@joinToString line
        }

        TASK_MARKER.replace(line) { match ->
            val marker = if (match.groupValues[2].isBlank()) "\u2610" else "\u2611"
            "${match.groupValues[1]}$marker"
        }
    }
}

internal fun prepareMarkdownForRendering(markdown: String): String =
    renderTaskListMarkers(linkifyFileReferences(separateMarkdownTables(markdown)))
