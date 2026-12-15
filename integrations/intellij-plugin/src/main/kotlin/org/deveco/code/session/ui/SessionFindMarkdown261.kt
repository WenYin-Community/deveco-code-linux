package org.deveco.code.session.ui

import androidx.compose.runtime.State
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import org.deveco.code.DevEcoTheme
import org.deveco.code.session.model.SessionLinkTarget
import org.deveco.code.session.model.parseSessionLink
import org.deveco.code.session.model.sessionFindRunKeyForMarkdown

/**
 * Paints the find hits of one laid-out markdown text run behind it.
 *
 * Jewel caches a block's rendered inline text on (inline content, inline
 * styling, enabled), so a span added for a query would stay stale after the
 * query changes. Drawing from the layout instead keeps the rendered text
 * untouched: only this layer re-reads the query and repaints.
 *
 * Every occurrence is painted on its own; [activeOrdinal] selects the single
 * occurrence that gets the stronger color, so one paragraph can hold several
 * weak hits and at most one strong one.
 */
internal fun Modifier.drawFindHighlights(
    paragraphLayout: State<TextLayoutResult?>,
    state: SessionFindState?,
    itemId: String?,
): Modifier = drawBehind {
    val layout = paragraphLayout.value ?: return@drawBehind
    val find = state?.takeIf { it.visible && it.query.isNotBlank() } ?: return@drawBehind
    val text = layout.layoutInput.text
    val ranges = findHighlightRanges(text.text, find.query)
    if (ranges.isEmpty()) return@drawBehind
    val runKey = sessionFindRunKeyForMarkdown(text.text)
    val weak = DevEcoTheme.searchHighlight
    val strong = DevEcoTheme.searchHighlightActive
    val corner = CornerRadius(2.dp.toPx(), 2.dp.toPx())
    ranges.forEachIndexed { ordinal, range ->
        val color: Color = if (find.isCurrentHit(itemId, runKey, ordinal)) strong else weak
        paintHit(layout, text.length, range, color, corner)
    }
}

/**
 * The glyphs a file chip paints: a leading icon slot plus the file name, while
 * the source label keeps the whole path. A non-file link paints its label.
 */
internal fun sessionFindMarkdownLinkText(label: String, destination: String): String {
    val path = (parseSessionLink(destination) as? SessionLinkTarget.File)?.path ?: return label
    if (!path.contains('/') && !path.contains('\\')) return label
    return path.substringAfterLast('/').substringAfterLast('\\').ifBlank { label }
}

private fun DrawScope.paintHit(
    layout: TextLayoutResult,
    textLength: Int,
    range: IntRange,
    color: Color,
    corner: CornerRadius,
) {
    val start = range.first.coerceIn(0, textLength)
    val end = (range.last + 1).coerceIn(0, textLength)
    if (start >= end) return
    val firstLine = layout.getLineForOffset(start)
    val lastLine = layout.getLineForOffset(end - 1)
    for (line in firstLine..lastLine) {
        val fragmentStart = start.coerceAtLeast(layout.getLineStart(line))
        val fragmentEnd = end.coerceAtMost(layout.getLineEnd(line))
        if (fragmentStart >= fragmentEnd) continue
        val firstBox = layout.getBoundingBox(fragmentStart)
        val lastBox = layout.getBoundingBox(fragmentEnd - 1)
        drawRoundRect(
            color = color,
            topLeft = Offset(firstBox.left, firstBox.top),
            size = Size(lastBox.right - firstBox.left, firstBox.bottom - firstBox.top),
            cornerRadius = corner,
        )
    }
}
