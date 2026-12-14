package org.deveco.code.session.ui.markdown

/**
 * Compose-oriented port of the markdown-it 14.1.0 block, inline, and core
 * pipelines. Parsing is kept separate from rendering so the conversation UI
 * can map the resulting tokens to styled Compose text instead of HTML.
 */
internal object MarkdownDocumentParser {
    fun parse(source: String, options: MarkdownOptions = MarkdownOptions()): List<MarkdownBlockNode> =
        parse(source, options, includeFootnotes = true)

    private fun parse(source: String, options: MarkdownOptions, includeFootnotes: Boolean): List<MarkdownBlockNode> {
        val abbreviationSource = MarkdownAbbreviation.extract(source)
        val footnoteSource = MarkdownFootnote.extract(abbreviationSource.markdown)
        val result = MarkdownBlockParser().parse(footnoteSource.markdown, options)
        val footnoteLabels = footnoteSource.definitions.keys
        result.tokens.forEachIndexed { index, token ->
            if (token.type == "inline") {
                token.children = MarkdownInlineParser(
                    token.content,
                    result.references,
                    options,
                    footnoteLabels,
                    index,
                ).parse()
            }
        }
        runMarkdownCoreRules(result.tokens, options, abbreviationSource.definitions)
        val footnoteReferences = MarkdownFootnote.numberReferences(result.tokens, footnoteSource.definitions)
        val blocks = buildMarkdownDocument(result.tokens, options)
        if (!includeFootnotes || footnoteReferences.isEmpty()) return blocks

        val items = footnoteReferences.values.map { reference ->
            MarkdownFootnoteItem(
                reference.label,
                reference.number,
                parse(reference.content.orEmpty(), options, includeFootnotes = false),
            )
        }
        return blocks + MarkdownBlockNode.FootnoteSection(items)
    }
}
