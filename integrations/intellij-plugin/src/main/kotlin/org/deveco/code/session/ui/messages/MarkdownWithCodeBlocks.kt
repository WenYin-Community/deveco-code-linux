package org.deveco.code.session.ui.messages

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import org.deveco.code.DevEcoTheme
import org.jetbrains.jewel.markdown.Markdown
import org.jetbrains.jewel.markdown.extensions.LocalMarkdownBlockRenderer
import kotlin.math.max

internal val LocalFencedCodeSoftWrap = compositionLocalOf { false }

internal sealed interface MarkdownSegment {
    data class Text(val text: String) : MarkdownSegment

    data class Code(
        val code: String,
        val language: String?,
        val fileName: String?,
        val title: String?,
    ) : MarkdownSegment {
        val label: String?
            get() = title?.takeIf { it.isNotBlank() }
                ?: fileName?.takeIf { it.isNotBlank() }
                ?: language?.takeIf { it.isNotBlank() }
    }
}

private data class FenceOpen(val char: Char, val length: Int, val info: String)

private data class SourceLine(val start: Int, val nextStart: Int, val text: String)

private val FENCE_OPEN = Regex("""^ {0,3}(`{3,}|~{3,})(.*)$""")
private val FENCE_CLOSE = Regex("""^ {0,3}(`{3,}|~{3,})[ \t]*$""")
private val TITLE_META = Regex("""(?:^|\s)title=(?:"([^"]*)"|'([^']*)'|(\S+))""")
private val TASK_ITEM =
    Regex("""^([ \t]*(?:>[ \t]*)*(?:[-+*]|\d+[.)])[ \t]+)\[([ xX])\]([ \t]+)(.*)$""")

/**
 * Splits Markdown into ordinary text and closed fenced-code blocks. Only a
 * fence line carrying the same character with at least the opening length can
 * close a block, so a shorter fence inside a longer one stays literal.
 */
internal fun parseMarkdownSegments(text: String): List<MarkdownSegment> {
    if (text.isEmpty()) return emptyList()
    val lines = sourceLines(text)
    val result = mutableListOf<MarkdownSegment>()
    var textStart = 0
    var lineIndex = 0

    while (lineIndex < lines.size) {
        val open = parseFenceOpen(lines[lineIndex].text)
        if (open == null) {
            lineIndex++
            continue
        }

        var closeIndex = -1
        for (candidate in (lineIndex + 1) until lines.size) {
            if (isFenceClose(lines[candidate].text, open)) {
                closeIndex = candidate
                break
            }
        }
        if (closeIndex < 0) {
            // An unclosed fence is left to Jewel, which can still render it as a
            // code block while streaming.
            lineIndex++
            continue
        }

        if (lines[lineIndex].start > textStart) {
            result += MarkdownSegment.Text(text.substring(textStart, lines[lineIndex].start))
        }
        val codeStart = lines[lineIndex].nextStart
        val codeEnd = lines[closeIndex].start
        val rawCode = if (codeStart <= codeEnd) text.substring(codeStart, codeEnd) else ""
        val code = rawCode.removeSuffix("\n").removeSuffix("\r")
        val metadata = parseFenceInfo(open.info)
        result += MarkdownSegment.Code(
            code = code,
            language = metadata.first,
            fileName = metadata.second,
            title = metadata.third,
        )
        textStart = lines[closeIndex].nextStart
        lineIndex = closeIndex + 1
    }

    if (textStart < text.length) {
        result += MarkdownSegment.Text(text.substring(textStart))
    }
    return result
}

internal fun lastCodeBlock(text: String): String? =
    parseMarkdownSegments(text).filterIsInstance<MarkdownSegment.Code>().lastOrNull()?.code

/**
 * GFM task-list markers are converted to checkbox glyphs before Jewel parses
 * the text. Fenced code is skipped so a literal `- [ ]` remains unchanged.
 * Inline code is untouched because only a line-leading list marker matches.
 */
internal fun preprocessTaskLists(markdown: String): String {
    if (!markdown.contains("[ ]") && !markdown.contains("[x]") && !markdown.contains("[X]")) return markdown
    var fence: FenceOpen? = null
    return markdown.split('\n').joinToString("\n") { line ->
        val normalized = line.removeSuffix("\r")
        val current = fence
        if (current != null) {
            if (isFenceClose(normalized, current)) fence = null
            line
        } else {
            val opened = parseFenceOpen(normalized)
            if (opened != null) {
                fence = opened
                line
            } else {
                TASK_ITEM.replace(line) { match ->
                    val box = if (match.groupValues[2].equals("x", ignoreCase = true)) "☑" else "☐"
                    match.groupValues[1] + box + match.groupValues[3] + match.groupValues[4]
                }
            }
        }
    }
}

private fun sourceLines(text: String): List<SourceLine> {
    val result = mutableListOf<SourceLine>()
    var start = 0
    while (start < text.length) {
        val newline = text.indexOf('\n', start)
        val contentEnd = if (newline < 0) text.length else newline
        val nextStart = if (newline < 0) text.length else newline + 1
        var lineEnd = contentEnd
        if (lineEnd > start && text[lineEnd - 1] == '\r') lineEnd--
        result += SourceLine(
            start = start,
            nextStart = nextStart,
            text = text.substring(start, lineEnd),
        )
        start = nextStart
    }
    return result
}

private fun parseFenceOpen(line: String): FenceOpen? {
    val match = FENCE_OPEN.matchEntire(line) ?: return null
    val marker = match.groupValues[1]
    val info = match.groupValues[2].trim()
    if (marker.first() == '`' && info.contains('`')) return null
    return FenceOpen(marker.first(), marker.length, info)
}

private fun isFenceClose(line: String, open: FenceOpen): Boolean {
    val match = FENCE_CLOSE.matchEntire(line) ?: return false
    val marker = match.groupValues[1]
    return marker.first() == open.char && marker.length >= open.length
}

private fun parseFenceInfo(raw: String): Triple<String?, String?, String?> {
    val titleMatch = TITLE_META.find(raw)
    val title = titleMatch?.groupValues
        ?.drop(1)
        ?.firstOrNull { it.isNotBlank() }
    val withoutTitle = if (titleMatch != null) raw.removeRange(titleMatch.range).trim() else raw
    val first = withoutTitle.substringBefore(' ').substringBefore('\t').takeIf { it.isNotBlank() }
        ?: return Triple(null, null, title)

    val colon = first.indexOf(':')
    if (colon > 0 && colon < first.lastIndex) {
        val language = first.substring(0, colon)
        return Triple(language, first.substring(colon + 1), title)
    }
    if (first.contains('.') && first.substringBeforeLast('.').isNotBlank()) {
        val extension = first.substringAfterLast('.')
        return Triple(extension, first, title)
    }
    return Triple(first, null, title)
}

private fun fenceFor(code: String): String {
    var longest = 0
    var current = 0
    for (char in code) {
        if (char == '`') {
            current++
            longest = max(longest, current)
        } else {
            current = 0
        }
    }
    return "`".repeat(max(3, longest + 1))
}

@Composable
internal fun MarkdownWithCodeBlocks(
    text: String,
    modifier: Modifier = Modifier,
    selectable: Boolean = false,
    onUrlClick: (String) -> Unit = {},
) {
    val segments = remember(text) { parseMarkdownSegments(text) }
    if (segments.none { it is MarkdownSegment.Code }) {
        Markdown(
            preprocessTaskLists(text),
            modifier,
            onUrlClick = onUrlClick,
            blockRenderer = LocalMarkdownBlockRenderer.current,
        )
        return
    }

    Column(modifier = modifier) {
        segments.forEach { segment ->
            when (segment) {
                is MarkdownSegment.Code -> {
                    if (selectable) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 8.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .border(3.dp, DevEcoTheme.codeBlockBorder, RoundedCornerShape(8.dp))
                                .background(DevEcoTheme.codeBlockBg)
                                // Keep content off the 3dp stroke, which draws beneath it.
                                .padding(3.dp),
                        ) {
                            Markdown(
                                fencedMarkdown(segment),
                                Modifier.fillMaxWidth(),
                                onUrlClick = onUrlClick,
                                blockRenderer = LocalMarkdownBlockRenderer.current,
                            )
                        }
                    } else {
                        val lineCount = segment.code.lines().size
                        val needsExpand = lineCount > DEFAULT_VISIBLE_LINES
                        var isExpanded by remember(segment.code) { mutableStateOf(false) }
                        var softWrap by remember(segment.code) { mutableStateOf(false) }

                        CodeBlockWrapper(
                            code = segment.code,
                            label = segment.label,
                            isExpanded = isExpanded,
                            onExpandToggle = { isExpanded = !isExpanded },
                            needsExpand = needsExpand,
                            softWrap = softWrap,
                            onSoftWrapToggle = { softWrap = !softWrap },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 8.dp),
                        ) {
                            CompositionLocalProvider(LocalFencedCodeSoftWrap provides softWrap) {
                                Markdown(
                                    fencedMarkdown(segment),
                                    Modifier.fillMaxWidth(),
                                    onUrlClick = onUrlClick,
                                    blockRenderer = LocalMarkdownBlockRenderer.current,
                                )
                            }
                        }
                    }
                }

                is MarkdownSegment.Text -> {
                    Markdown(
                        preprocessTaskLists(segment.text),
                        Modifier.fillMaxWidth(),
                        onUrlClick = onUrlClick,
                        blockRenderer = LocalMarkdownBlockRenderer.current,
                    )
                }
            }
        }
    }
}

private fun fencedMarkdown(block: MarkdownSegment.Code): String {
    val fence = fenceFor(block.code)
    val language = normalizeFenceLanguage(block.language)
    return "$fence$language\n${block.code}\n$fence"
}
