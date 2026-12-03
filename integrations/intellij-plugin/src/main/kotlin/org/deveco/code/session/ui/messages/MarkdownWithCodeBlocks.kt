package org.deveco.code.session.ui.messages

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.intellij.openapi.project.Project
import org.deveco.code.DevEcoTheme
import org.deveco.code.session.model.findMarkdownFenceEnd
import org.deveco.code.session.model.parseMarkdownFenceOpening
import org.deveco.code.session.ui.LocalMarkdownRenderStyles
import org.deveco.code.session.ui.LocalMarkdownProject
import org.deveco.code.session.ui.openMarkdownLink
import org.jetbrains.jewel.markdown.Markdown
import org.jetbrains.jewel.markdown.extensions.LocalMarkdownBlockRenderer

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
    val displayText = remember(text, streaming) {
        unwrapMarkdownDocumentFence(text, allowUnclosed = streaming)
    }
    val blocks = remember(displayText) { parseMarkdownBlocks(displayText) }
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

    if (blocks.none { it.type == MarkdownBlock.Type.CODE }) {
        // No code blocks, let Jewel render the entire markdown directly
        // This preserves table formatting and inline code styling
        Markdown(
            markdown = remember(displayText) { prepareMarkdownForRendering(displayText) },
            modifier = modifier,
            onUrlClick = effectiveOnUrlClick,
            blockRenderer = LocalMarkdownBlockRenderer.current,
        )
        return
    }

    val renderStyles = LocalMarkdownRenderStyles.current
    Column(modifier = modifier) {
        blocks.forEach { block: MarkdownBlock ->
            when (block.type) {
                MarkdownBlock.Type.CODE -> {
                    // Reconstruct markdown code block for Jewel to render with syntax highlighting
                    val markdownCode = markdownCodeFence(block.content, block.language)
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
                                markdown = markdownCode,
                                modifier = Modifier.fillMaxWidth(),
                                onUrlClick = effectiveOnUrlClick,
                                blockRenderer = LocalMarkdownBlockRenderer.current,
                            )
                        }
                        return@forEach
                    }
                    val lineCount = block.content.lines().size
                    val needsExpand = lineCount > 5
                    var isExpanded by remember { mutableStateOf(false) }

                    CodeBlockWrapper(
                        code = block.content,
                        language = block.language,
                        fileNameHint = block.fileNameHint,
                        isExpanded = isExpanded,
                        onExpandToggle = { isExpanded = !isExpanded },
                        needsExpand = needsExpand,
                        project = effectiveProject,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp),
                    ) { wrapped ->
                        if (wrapped) {
                            Markdown(
                                markdown = markdownCode,
                                modifier = Modifier.fillMaxWidth(),
                                onUrlClick = effectiveOnUrlClick,
                                markdownStyling = renderStyles.wrappedStyling,
                                processor = renderStyles.processor,
                                blockRenderer = renderStyles.wrappedBlockRenderer,
                            )
                        } else {
                            Markdown(
                                markdown = markdownCode,
                                modifier = Modifier.fillMaxWidth(),
                                onUrlClick = effectiveOnUrlClick,
                                blockRenderer = LocalMarkdownBlockRenderer.current,
                            )
                        }
                    }
                }
                MarkdownBlock.Type.TEXT -> {
                    Markdown(
                        markdown = remember(block.content) { prepareMarkdownForRendering(block.content) },
                        modifier = Modifier.fillMaxWidth(),
                        onUrlClick = effectiveOnUrlClick,
                        blockRenderer = LocalMarkdownBlockRenderer.current,
                    )
                }
            }
        }
    }
}

internal fun markdownCodeFence(content: String, language: String?): String {
    val longestRun = BACKTICK_RUN.findAll(content).maxOfOrNull { it.value.length } ?: 0
    val fence = "`".repeat(maxOf(3, longestRun + 1))
    return "$fence${normalizeFenceLanguage(language)}\n$content\n$fence"
}
