package org.deveco.code.session.ui

import androidx.compose.runtime.State
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import org.deveco.code.DevEcoTheme
import org.deveco.code.session.model.SessionLinkTarget
import org.deveco.code.session.model.parseSessionLink
import kotlin.math.max
import kotlin.math.min

internal const val CHIP_ANNOTATION_TAG = "devecoChip"
internal const val CHIP_KIND_CODE = "code"
internal const val CHIP_KIND_LINK = "link"
internal const val CHIP_KIND_FILE = "file"
internal const val CHIP_TARGET_TAG = "devecoChipTarget"
internal const val CHIP_ICON_TAG = "devecoChipIcon"

private val PREVIEWABLE_EXTENSIONS =
    setOf("html", "htm", "xhtml", "svg", "png", "jpg", "jpeg", "gif", "webp", "pdf")

/**
 * Returns the link target for local files the built-in browser can preview, or
 * null when the destination is a normal page/file link that should keep its
 * default rendering and click behaviour.
 */
internal fun previewFileTarget(destination: String): String? {
    val value = localFileTarget(destination) ?: return null
    val name = previewFileName(value)
    val extension = name.substringAfterLast('.', "").lowercase()
    if (name.isBlank() || extension !in PREVIEWABLE_EXTENSIONS) return null
    return value
}

/**
 * Returns the target for any local file reference, whether or not the built-in
 * browser can preview it. Drives the file chip UI; the click behaviour is
 * decided separately by [previewFileTarget].
 */
internal fun localFileTarget(destination: String): String? {
    val target = parseSessionLink(destination) as? SessionLinkTarget.File ?: return null
    if (!target.path.contains('/') && !target.path.contains('\\')) return null
    val name = target.path.substringAfterLast('/').substringAfterLast('\\')
    val extension = name.substringAfterLast('.', "")
    if (name.isBlank() || extension.isEmpty() || extension.length > 12) return null
    if (!extension.all { it.isLetterOrDigit() }) return null
    return destination.trim().removeSurrounding("<", ">")
}

internal fun previewFileName(target: String): String {
    val path = target.removePrefix("file://")
    val decoded = runCatching { java.net.URLDecoder.decode(path, Charsets.UTF_8) }.getOrDefault(path)
    return decoded.substringAfterLast('/').substringAfterLast('\\').ifBlank { decoded }
}

internal fun localFileDisplayName(destination: String): String {
    val path = (parseSessionLink(destination) as? SessionLinkTarget.File)?.path ?: destination
    return path.substringAfterLast('/').substringAfterLast('\\').ifBlank { path }
}

internal fun Modifier.drawInlineChips(paragraphLayout: State<TextLayoutResult?>): Modifier = drawBehind {
    val layout = paragraphLayout.value ?: return@drawBehind
    val text = layout.layoutInput.text
    val chips = text.getStringAnnotations(CHIP_ANNOTATION_TAG, 0, text.length)
    if (chips.isEmpty()) return@drawBehind
    val horizontalPadding = 5.dp.toPx()
    val verticalPadding = 2.dp.toPx()
    val lineInset = 2.dp.toPx()
    val minOuterGap = 1.dp.toPx()
    val cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx())
    for (chip in chips) {
        val start = chip.start.coerceIn(0, text.length)
        val end = chip.end.coerceIn(0, text.length)
        if (start >= end) continue
        val firstLine = layout.getLineForOffset(start)
        val lastLine = layout.getLineForOffset(end - 1)
        for (line in firstLine..lastLine) {
            val fragmentStart = start.coerceAtLeast(layout.getLineStart(line))
            val fragmentEnd = end.coerceAtMost(layout.getLineEnd(line))
            if (fragmentStart >= fragmentEnd) continue
            val firstBox = layout.getBoundingBox(fragmentStart)
            val lastBox = layout.getBoundingBox(fragmentEnd - 1)
            val lineTop = layout.getLineTop(line)
            val lineBottom = layout.getLineBottom(line)
            val inset = min(lineInset, (lineBottom - lineTop) / 4f)
            val top = (firstBox.top - verticalPadding)
                .coerceIn(lineTop + inset, lineBottom - inset)
            val bottom = (lastBox.bottom + verticalPadding)
                .coerceIn(lineTop + inset, lineBottom - inset)
            if (bottom <= top) continue
            val chipRect = Rect(
                left = chipLeft(layout, text, line, fragmentStart, firstBox.left - horizontalPadding, minOuterGap),
                top = top,
                right = chipRight(layout, text, line, fragmentEnd, lastBox.right + horizontalPadding, minOuterGap),
                bottom = bottom,
            )
            drawRoundRect(
                color = when (chip.item) {
                    CHIP_KIND_CODE -> DevEcoTheme.inlineCodeBg
                    CHIP_KIND_FILE, CHIP_KIND_LINK -> DevEcoTheme.linkChipBg
                    else -> DevEcoTheme.inlineCodeBg
                },
                topLeft = Offset(chipRect.left, chipRect.top),
                size = Size(chipRect.width, chipRect.height),
                cornerRadius = cornerRadius,
            )
            if (chip.item == CHIP_KIND_FILE && line == firstLine) {
                text.getStringAnnotations(CHIP_ICON_TAG, start, end).firstOrNull()?.let { slot ->
                    drawFileGlyph(layout, slot, DevEcoTheme.linkAccent)
                }
            }
        }
    }
}

private fun DrawScope.drawFileGlyph(layout: TextLayoutResult, slot: AnnotatedString.Range<String>, color: Color) {
    if (slot.start >= slot.end) return
    val first = layout.getBoundingBox(slot.start)
    val last = layout.getBoundingBox(slot.end - 1)
    val slotWidth = last.right - first.left
    if (slotWidth <= 0f) return
    val height = min(slotWidth - 2.dp.toPx(), 11.dp.toPx()).coerceAtLeast(7.dp.toPx())
    val width = height * 0.82f
    val left = first.left + (slotWidth - width) / 2f
    val top = (first.top + first.bottom) / 2f - height / 2f
    val stroke = 1.dp.toPx()
    drawRoundRect(
        color = color,
        topLeft = Offset(left, top),
        size = Size(width, height),
        cornerRadius = CornerRadius(1.5.dp.toPx()),
        style = Stroke(width = stroke),
    )
    val lineLeft = left + width * 0.2f
    val lineRight = left + width * 0.8f
    drawLine(color, Offset(lineLeft, top + height * 0.4f), Offset(lineRight, top + height * 0.4f), strokeWidth = stroke)
    drawLine(
        color,
        Offset(lineLeft, top + height * 0.64f),
        Offset(lineRight, top + height * 0.64f),
        strokeWidth = stroke,
    )
}

private fun chipLeft(
    layout: TextLayoutResult,
    text: AnnotatedString,
    line: Int,
    fragmentStart: Int,
    desiredLeft: Float,
    minOuterGap: Float,
): Float {
    val neighbour = previousInkOffset(layout, text, line, fragmentStart) ?: return desiredLeft
    val limit = layout.getBoundingBox(neighbour).right + minOuterGap
    return max(desiredLeft, limit).coerceAtMost(layout.getBoundingBox(fragmentStart).left)
}

private fun chipRight(
    layout: TextLayoutResult,
    text: AnnotatedString,
    line: Int,
    fragmentEnd: Int,
    desiredRight: Float,
    minOuterGap: Float,
): Float {
    val neighbour = nextInkOffset(layout, text, line, fragmentEnd) ?: return desiredRight
    val limit = layout.getBoundingBox(neighbour).left - minOuterGap
    return min(desiredRight, limit).coerceAtLeast(layout.getBoundingBox(fragmentEnd - 1).right)
}

private fun previousInkOffset(layout: TextLayoutResult, text: AnnotatedString, line: Int, from: Int): Int? {
    var index = from - 1
    while (index >= 0 && layout.getLineForOffset(index) == line && text[index].isWhitespace()) index--
    if (index < 0 || layout.getLineForOffset(index) != line) return null
    return index
}

private fun nextInkOffset(layout: TextLayoutResult, text: AnnotatedString, line: Int, from: Int): Int? {
    var index = from
    while (index < text.length && layout.getLineForOffset(index) == line && text[index].isWhitespace()) index++
    if (index >= text.length || layout.getLineForOffset(index) != line) return null
    return index
}
