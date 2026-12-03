package org.deveco.code.session.model

import org.deveco.code.session.model.conversation.ConversationItem

internal data class MarkdownCodeBlock(val language: String?, val content: String)

/**
 * Returns the final fenced code block from the latest assistant reply that
 * contains one, matching Codex's "Copy last code block" command.
 */
internal fun latestAssistantCodeBlock(messages: List<ConversationItem>): MarkdownCodeBlock? =
    messages.asReversed()
        .filterIsInstance<ConversationItem.Assistant.Text>()
        .mapNotNull { markdownCodeBlocks(it.text).lastOrNull() }
        .firstOrNull()

internal fun markdownCodeBlocks(text: String): List<MarkdownCodeBlock> {
    val blocks = mutableListOf<MarkdownCodeBlock>()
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
        blocks.add(
            MarkdownCodeBlock(
                language = fenceLanguageToken(opening.info),
                content = text.substring(contentStart, fenceEnd.contentEnd).trimEnd(),
            ),
        )
        index = if (fenceEnd.closeLineEnd < text.length) fenceEnd.closeLineEnd + 1 else text.length
    }
    return blocks
}

private fun fenceLanguageToken(info: String): String? = info.trim()
    .substringBefore(' ')
    .substringBefore('\t')
    .takeIf { token ->
        token.isNotEmpty() &&
            !token.contains('=') &&
            !token.contains('/') &&
            !token.contains('\\') &&
            !token.contains('.')
    }
