package org.deveco.code.session.ui.messages

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import com.intellij.openapi.project.Project
import org.deveco.code.session.model.findMarkdownFenceEnd
import org.deveco.code.session.model.parseMarkdownFenceOpening
import org.deveco.code.session.ui.LocalMarkdownProject
import org.deveco.code.session.ui.markdown.MarkdownBlockNode
import org.deveco.code.session.ui.markdown.MarkdownDocumentParser
import org.deveco.code.session.ui.markdown.MarkdownDocumentView
import org.deveco.code.session.ui.markdown.MarkdownOptions
import org.deveco.code.session.ui.openMarkdownLink

private val BACKTICK_RUN = Regex("`+")
private val MARKDOWN_FENCE_LANGUAGES = setOf("markdown", "md")

internal data class MarkdownBlock(
    val type: Type,
    val content: String,
    val language: String? = null,
    val fileNameHint: String? = null,
) {
    enum class Type { CODE, TEXT }
}

internal fun parseMarkdownBlocks(text: String): List<MarkdownBlock> {
    val blocks = mutableListOf<MarkdownBlock>()
    var lastIndex = 0
    var index = 0

    while (index < text.length) {
        val lineEnd = text.indexOf('\n', index).let { if (it < 0) text.length else it }
        val opening = parseMarkdownFenceOpening(text.substring(index, lineEnd).trimEnd('\r'))
        if (opening == null) {
            index = if (lineEnd < text.length) lineEnd + 1 else text.length
            continue
        }

        val contentStart = if (lineEnd < text.length) lineEnd + 1 else text.length
        val fenceEnd = findMarkdownFenceEnd(text, contentStart, opening) ?: break

        if (index > lastIndex) {
            val textBefore = text.substring(lastIndex, index)
            if (textBefore.isNotEmpty()) blocks.add(MarkdownBlock(MarkdownBlock.Type.TEXT, textBefore))
        }
        blocks.add(
            MarkdownBlock(
                type = MarkdownBlock.Type.CODE,
                content = text.substring(contentStart, fenceEnd.contentEnd).trimEnd(),
                language = fenceLanguageToken(opening.info),
                fileNameHint = fenceFileHint(opening.info),
            ),
        )

        val nextIndex = if (fenceEnd.closeLineEnd < text.length) fenceEnd.closeLineEnd + 1 else text.length
        lastIndex = nextIndex
        index = nextIndex
    }

    if (lastIndex < text.length) {
        val remainingText = text.substring(lastIndex)
        if (remainingText.isNotEmpty()) blocks.add(MarkdownBlock(MarkdownBlock.Type.TEXT, remainingText))
    }

    return blocks
}

internal fun unwrapMarkdownDocumentFence(
    text: String,
    allowUnclosed: Boolean = false,
): String {
    val firstLineEnd = text.indexOf('\n').let { if (it < 0) text.length else it }
    val opening = parseMarkdownFenceOpening(text.substring(0, firstLineEnd).trimEnd('\r')) ?: return text
    if (fenceLanguageToken(opening.info)?.lowercase() !in MARKDOWN_FENCE_LANGUAGES) return text

    val contentStart = if (firstLineEnd < text.length) firstLineEnd + 1 else text.length
    val fenceEnd = findMarkdownFenceEnd(text, contentStart, opening)
        ?: return if (allowUnclosed) text.substring(contentStart) else text
    val content = text.substring(contentStart, fenceEnd.contentEnd).trimEnd('\r', '\n')
    val trailing = text.substring(fenceEnd.closeLineEnd).trim()
    return if (trailing.isEmpty()) content else "$content\n\n$trailing"
}

/** Parses exactly the markdown the message view paints, so find keys share its blocks. */
internal fun parseMarkdownDocumentBlocks(text: String, streaming: Boolean = false): List<MarkdownBlockNode> =
    MarkdownDocumentParser.parse(
        unwrapMarkdownDocumentFence(text, allowUnclosed = streaming),
        MarkdownOptions(breaks = streaming),
    )

@Composable
internal fun MarkdownWithCodeBlocks(
    text: String,
    modifier: Modifier = Modifier,
    selectable: Boolean = false,
    streaming: Boolean = false,
    onUrlClick: ((String) -> Unit)? = null,
    project: Project? = null,
    onLinkClick: ((String) -> Boolean)? = null,
    onOpenExternal: ((String) -> Unit)? = null,
) {
    val blocks = remember(text, streaming) {
        parseMarkdownDocumentBlocks(text, streaming)
    }
    val effectiveProject = project ?: LocalMarkdownProject.current
    val effectiveOnUrlClick: (String) -> Unit = remember(
        onUrlClick,
        effectiveProject,
        onLinkClick,
        onOpenExternal,
    ) {
        { url: String ->
            when {
                onUrlClick != null -> onUrlClick(url)
                onLinkClick?.invoke(url) == true -> Unit
                effectiveProject != null -> openMarkdownLink(effectiveProject, url, onOpenExternal)
                onOpenExternal != null -> onOpenExternal(url)
                else -> Unit
            }
        }
    }

    MarkdownDocumentView(
        blocks = blocks,
        onUrlClick = effectiveOnUrlClick,
        modifier = modifier,
        project = effectiveProject,
        selectableCode = selectable,
    )
}

internal fun markdownCodeFence(content: String, language: String?): String {
    val longestRun = BACKTICK_RUN.findAll(content).maxOfOrNull { it.value.length } ?: 0
    val fence = "`".repeat(maxOf(3, longestRun + 1))
    return "$fence${normalizeFenceLanguage(language)}\n$content\n$fence"
}
