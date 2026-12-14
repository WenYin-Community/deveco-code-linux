package org.deveco.code.session.ui.markdown

private val TASK_MARKER = Regex("^\\[([ xX])][ \\t]+")
private val ALERT_MARKER = Regex("^\\[!(NOTE|TIP|IMPORTANT|WARNING|CAUTION)]")

internal fun buildMarkdownDocument(
    tokens: List<MarkdownToken>,
    options: MarkdownOptions = MarkdownOptions(),
): List<MarkdownBlockNode> {
    val root = mutableListOf<TokenNode>()
    val stack = ArrayDeque<MutableList<TokenNode>>()
    var current = root

    tokens.forEach { token ->
        if (token.nesting > 0 && token.type != "inline") {
            val node = TokenNode(token)
            current.add(node)
            stack.addLast(current)
            current = node.children
            return@forEach
        }
        if (token.nesting < 0 && token.type != "inline") {
            current = stack.removeLast()
            return@forEach
        }
        current.add(TokenNode(token))
    }

    return mapBlocks(root, options)
}

private class TokenNode(val token: MarkdownToken) {
    val children: MutableList<TokenNode> = mutableListOf()
}

private fun mapBlocks(nodes: List<TokenNode>, options: MarkdownOptions): List<MarkdownBlockNode> =
    nodes.mapNotNull { node ->
        when (node.token.type) {
            "paragraph_open" -> {
                val inline = node.children.firstOrNull { it.token.type == "inline" }
                    ?: return@mapNotNull null
                MarkdownBlockNode.Paragraph(buildInlines(inline.token.children.orEmpty(), options), node.token.hidden)
            }

            "heading_open" -> {
                val inline = node.children.firstOrNull { it.token.type == "inline" }
                    ?: return@mapNotNull null
                MarkdownBlockNode.Heading(
                    node.token.tag.removePrefix("h").toIntOrNull() ?: 1,
                    buildInlines(inline.token.children.orEmpty(), options),
                )
            }

            "blockquote_open" -> mapBlockQuote(mapBlocks(node.children, options))

            "bullet_list_open" -> MarkdownBlockNode.BulletList(
                mapListItems(node.children, options),
                node.children.hasHiddenParagraph(),
            )

            "ordered_list_open" -> MarkdownBlockNode.OrderedList(
                node.token.attrs["start"]?.toIntOrNull() ?: 1,
                mapListItems(node.children, options),
                node.children.hasHiddenParagraph(),
            )

            "fence" -> MarkdownBlockNode.CodeBlock(node.token.content, node.token.info, fenced = true)

            "code_block" -> MarkdownBlockNode.CodeBlock(node.token.content, "", fenced = false)

            "math_block" -> MarkdownBlockNode.MathBlock(node.token.content)

            "hr" -> MarkdownBlockNode.ThematicBreak

            "html_block" -> parseDetails(node.token.content, options) ?: MarkdownBlockNode.HtmlBlock(node.token.content)

            "table_open" -> mapTable(node.children, options)

            "dl_open" -> mapDefinitionList(node.children, options)

            else -> null
        }
    }

private fun List<TokenNode>.hasHiddenParagraph(): Boolean = any { node ->
    (node.token.type == "paragraph_open" && node.token.hidden) || node.children.hasHiddenParagraph()
}

private fun mapBlockQuote(children: List<MarkdownBlockNode>): MarkdownBlockNode.BlockQuote {
    val first = children.firstOrNull() as? MarkdownBlockNode.Paragraph
        ?: return MarkdownBlockNode.BlockQuote(children)
    val leading =
        first.inlines.firstOrNull() as? MarkdownInlineNode.Text ?: return MarkdownBlockNode.BlockQuote(children)
    val match = ALERT_MARKER.find(leading.text) ?: return MarkdownBlockNode.BlockQuote(children)
    val alert = MarkdownAlertType.entries.firstOrNull { it.name == match.groupValues[1] }
        ?: return MarkdownBlockNode.BlockQuote(children)
    val stripped = stripPrefix(first.inlines, match.value.length).first.trimLeadingWhitespace()
    val updated = if (stripped.isEmpty()) {
        children.drop(1)
    } else {
        listOf(MarkdownBlockNode.Paragraph(stripped, first.hidden)) + children.drop(1)
    }
    return MarkdownBlockNode.BlockQuote(updated, alert)
}

private fun mapListItems(nodes: List<TokenNode>, options: MarkdownOptions): List<MarkdownListItem> =
    nodes.mapNotNull { node ->
        if (node.token.type != "list_item_open") return@mapNotNull null
        val children = mapBlocks(node.children, options).toMutableList()
        val firstParagraph = children.firstOrNull() as? MarkdownBlockNode.Paragraph
        val leading = firstParagraph?.inlines?.firstOrNull() as? MarkdownInlineNode.Text
        val match = leading?.let { text -> TASK_MARKER.find(text.text) }
        if (firstParagraph != null && match != null) {
            val stripped = stripPrefix(firstParagraph.inlines, match.value.length).first.trimLeadingWhitespace()
            val task = match.groupValues[1].isNotBlank()
            children[0] = MarkdownBlockNode.Paragraph(stripped, firstParagraph.hidden)
            return@mapNotNull MarkdownListItem(children, task)
        }
        MarkdownListItem(children)
    }

private fun mapTable(nodes: List<TokenNode>, options: MarkdownOptions): MarkdownBlockNode.Table {
    val header = mutableListOf<List<MarkdownInlineNode>>()
    val rows = mutableListOf<List<List<MarkdownInlineNode>>>()
    val alignments = mutableListOf<String>()

    nodes.forEach { section ->
        when (section.token.type) {
            "thead_open" -> section.children.forEach { row ->
                if (row.token.type != "tr_open") return@forEach
                row.children.forEach { cell ->
                    if (cell.token.type != "th_open") return@forEach
                    alignments.add(tableAlignment(cell.token))
                    header.add(
                        buildInlines(
                            cell.children.firstOrNull { it.token.type == "inline" }?.token?.children.orEmpty(),
                            options,
                        ),
                    )
                }
            }

            "tbody_open" -> section.children.forEach { row ->
                if (row.token.type != "tr_open") return@forEach
                rows.add(
                    row.children.mapNotNull { cell ->
                        if (cell.token.type != "td_open") return@mapNotNull null
                        buildInlines(
                            cell.children.firstOrNull { it.token.type == "inline" }?.token?.children.orEmpty(),
                            options,
                        )
                    },
                )
            }
        }
    }
    return MarkdownBlockNode.Table(header, alignments, rows)
}

private fun mapDefinitionList(nodes: List<TokenNode>, options: MarkdownOptions): MarkdownBlockNode.DefinitionList {
    val items = mutableListOf<MarkdownDefinitionItem>()
    nodes.forEach { node ->
        when (node.token.type) {
            "dt_open" -> {
                val inline = node.children.firstOrNull { it.token.type == "inline" }?.token
                val term = buildInlines(inline?.children.orEmpty(), options)
                items.add(MarkdownDefinitionItem(term, emptyList()))
            }

            "dd_open" -> {
                val item = items.lastOrNull() ?: return@forEach
                val definition = mapBlocks(node.children, options)
                items[items.lastIndex] = item.copy(definitions = item.definitions + listOf(definition))
            }
        }
    }
    return MarkdownBlockNode.DefinitionList(items)
}

private val DETAILS_BLOCK = Regex("""(?is)^\s*<details([^>]*)>(.*)</details>\s*$""")
private val DETAILS_SUMMARY = Regex("""(?is)<summary[^>]*>(.*?)</summary>""")
private val DETAILS_OPEN = Regex("""(^|\s)open(\s|=|$)""", RegexOption.IGNORE_CASE)
private val HTML_TAG = Regex("""<[^>]*>""")

private fun parseDetails(content: String, options: MarkdownOptions): MarkdownBlockNode.Details? {
    val details = DETAILS_BLOCK.matchEntire(content) ?: return null
    val inner = details.groupValues[2]
    val summaryMatch = DETAILS_SUMMARY.find(inner)
    val summary = summaryMatch?.groupValues?.get(1).orEmpty().replace(HTML_TAG, "").trim()
    val body = if (summaryMatch == null) inner else inner.removeRange(summaryMatch.range)
    val summaryInlines = if (summary.isEmpty()) {
        emptyList()
    } else {
        buildInlines(MarkdownInlineParser(summary, emptyMap(), options).parse(), options)
    }
    return MarkdownBlockNode.Details(
        summaryInlines,
        MarkdownDocumentParser.parse(body.trim(), options),
        DETAILS_OPEN.containsMatchIn(details.groupValues[1]),
    )
}

private fun tableAlignment(token: MarkdownToken): String =
    token.attrs["align"] ?: token.attrs["style"]?.removePrefix("text-align:").orEmpty()

private sealed interface InlineOpen {
    data object Emphasis : InlineOpen

    data object Strong : InlineOpen

    data object Strikethrough : InlineOpen

    data object Highlight : InlineOpen

    data object Subscript : InlineOpen

    data object Superscript : InlineOpen

    data object Inserted : InlineOpen

    data class Abbreviation(val title: String) : InlineOpen

    data object HtmlCode : InlineOpen

    data class Link(val destination: String, val title: String?) : InlineOpen
}

internal fun buildInlines(
    tokens: List<MarkdownToken>,
    options: MarkdownOptions = MarkdownOptions(),
): List<MarkdownInlineNode> {
    val root = mutableListOf<MarkdownInlineNode>()
    val lists = ArrayDeque<MutableList<MarkdownInlineNode>>()
    val opens = ArrayDeque<InlineOpen>()
    val htmlTags = ArrayDeque<String>()
    var current = root

    tokens.forEach { token ->
        when (token.type) {
            "text", "text_special", "emoji" -> appendText(current, token.content)

            "code_inline" -> current.add(MarkdownInlineNode.Code(token.content))

            "math_inline" -> current.add(MarkdownInlineNode.Math(token.content))

            "footnote_ref" -> current.add(
                MarkdownInlineNode.FootnoteRef(
                    token.attrs["label"].orEmpty(),
                    token.meta["footnoteNumber"] as? Int ?: 1,
                    token.meta["footnoteSubId"] as? Int ?: 0,
                ),
            )

            "softbreak" -> current.add(
                if (options.breaks) MarkdownInlineNode.HardBreak else MarkdownInlineNode.SoftBreak,
            )

            "hardbreak" -> current.add(MarkdownInlineNode.HardBreak)

            "html_inline" -> {
                val html = parseInlineHtml(token.content)
                if (html == null) {
                    current.add(MarkdownInlineNode.Html(token.content))
                    return@forEach
                }
                if (html.closing) {
                    if (htmlTags.lastOrNull() != html.tag) return@forEach
                    val children = current
                    current = lists.removeLast()
                    htmlTags.removeLast()
                    current.add(closeInline(opens.removeLast(), children))
                    return@forEach
                }

                when (html.tag) {
                    "br" -> current.add(MarkdownInlineNode.HardBreak)

                    "img" -> current.add(
                        MarkdownInlineNode.Image(
                            html.attributes["src"].orEmpty(),
                            html.attributes["title"],
                            listOf(MarkdownInlineNode.Text(html.attributes["alt"].orEmpty())),
                        ),
                    )

                    "a", "em", "i", "strong", "b", "s", "del", "strike", "code" -> {
                        if (html.selfClosing) return@forEach
                        lists.addLast(current)
                        current = mutableListOf()
                        opens.addLast(
                            when (html.tag) {
                                "a" -> InlineOpen.Link(
                                    html.attributes["href"].orEmpty(),
                                    html.attributes["title"],
                                )

                                "em", "i" -> InlineOpen.Emphasis

                                "strong", "b" -> InlineOpen.Strong

                                "code" -> InlineOpen.HtmlCode

                                else -> InlineOpen.Strikethrough
                            },
                        )
                        htmlTags.addLast(html.tag)
                    }
                }
            }

            "em_open", "strong_open", "s_open", "mark_open", "sub_open", "sup_open", "ins_open", "abbr_open",
            "link_open",
            -> {
                lists.addLast(current)
                current = mutableListOf()
                opens.addLast(
                    when (token.type) {
                        "em_open" -> InlineOpen.Emphasis

                        "strong_open" -> InlineOpen.Strong

                        "s_open" -> InlineOpen.Strikethrough

                        "mark_open" -> InlineOpen.Highlight

                        "sub_open" -> InlineOpen.Subscript

                        "sup_open" -> InlineOpen.Superscript

                        "ins_open" -> InlineOpen.Inserted

                        "abbr_open" -> InlineOpen.Abbreviation(token.attrs["title"].orEmpty())

                        else -> InlineOpen.Link(
                            token.attrs["href"].orEmpty(),
                            token.attrs["title"],
                        )
                    },
                )
            }

            "image" -> {
                current.add(
                    MarkdownInlineNode.Image(
                        token.attrs["src"].orEmpty(),
                        token.attrs["title"],
                        buildInlines(token.children.orEmpty(), options),
                    ),
                )
            }

            "em_close", "strong_close", "s_close", "mark_close", "sub_close", "sup_close", "ins_close", "abbr_close",
            "link_close",
            -> {
                val children = current
                current = lists.removeLast()
                current.add(closeInline(opens.removeLast(), children))
            }
        }
    }
    while (lists.isNotEmpty()) {
        val children = current
        current = lists.removeLast()
        current.add(closeInline(opens.removeLast(), children))
    }
    return root
}

private fun closeInline(open: InlineOpen, children: List<MarkdownInlineNode>): MarkdownInlineNode = when (open) {
    InlineOpen.Emphasis -> MarkdownInlineNode.Emphasis(children)
    InlineOpen.Strong -> MarkdownInlineNode.Strong(children)
    InlineOpen.Strikethrough -> MarkdownInlineNode.Strikethrough(children)
    InlineOpen.Highlight -> MarkdownInlineNode.Highlight(children)
    InlineOpen.Subscript -> MarkdownInlineNode.Subscript(children)
    InlineOpen.Superscript -> MarkdownInlineNode.Superscript(children)
    InlineOpen.Inserted -> MarkdownInlineNode.Inserted(children)
    is InlineOpen.Abbreviation -> MarkdownInlineNode.Abbreviation(open.title, children)
    InlineOpen.HtmlCode -> MarkdownInlineNode.Code(plainText(children))
    is InlineOpen.Link -> MarkdownInlineNode.Link(open.destination, open.title, children)
}

private fun appendText(nodes: MutableList<MarkdownInlineNode>, text: String) {
    if (text.isEmpty()) return
    val last = nodes.lastOrNull()
    if (last is MarkdownInlineNode.Text) {
        nodes[nodes.lastIndex] = MarkdownInlineNode.Text(last.text + text)
        return
    }
    nodes.add(MarkdownInlineNode.Text(text))
}

private fun stripPrefix(nodes: List<MarkdownInlineNode>, length: Int): Pair<List<MarkdownInlineNode>, Boolean> {
    var remaining = length
    val output = mutableListOf<MarkdownInlineNode>()
    var stripped = false
    nodes.forEach { node ->
        if (remaining > 0) {
            if (node is MarkdownInlineNode.Text) {
                val drop = minOf(remaining, node.text.length)
                remaining -= drop
                stripped = true
                if (drop < node.text.length) output.add(MarkdownInlineNode.Text(node.text.substring(drop)))
                return@forEach
            }
            if (node is MarkdownInlineNode.Code) {
                remaining = 0
                stripped = true
                return@forEach
            }
        }
        output.add(node)
    }
    return output to stripped
}

private fun List<MarkdownInlineNode>.trimLeadingWhitespace(): List<MarkdownInlineNode> {
    val start = indexOfFirst { it !is MarkdownInlineNode.SoftBreak && it !is MarkdownInlineNode.HardBreak }
    if (start < 0) return emptyList()
    val withoutBreaks = if (start == 0) this else drop(start)
    val first = withoutBreaks.firstOrNull() as? MarkdownInlineNode.Text ?: return withoutBreaks
    val trimmed = first.text.trimStart()
    return when {
        trimmed.isEmpty() -> withoutBreaks.drop(1)
        trimmed == first.text -> withoutBreaks
        else -> listOf(MarkdownInlineNode.Text(trimmed)) + withoutBreaks.drop(1)
    }
}

private data class InlineHtmlTag(
    val tag: String,
    val closing: Boolean,
    val selfClosing: Boolean,
    val attributes: Map<String, String>,
)

private const val INLINE_HTML_ATTR_NAME = "[a-zA-Z_:][a-zA-Z0-9:._-]*"
private const val INLINE_HTML_ATTR_VALUE = """[^"'=<>`\x00-\x20]+|'[^']*'|"[^"]*""""
private val INLINE_HTML_TAG = Regex(
    """^<\s*(/?)\s*([A-Za-z][A-Za-z0-9-]*)""" +
        """((?:\s+$INLINE_HTML_ATTR_NAME(?:\s*=\s*(?:$INLINE_HTML_ATTR_VALUE))?)*)\s*(/?)>$""",
)
private val INLINE_HTML_ATTRIBUTE = Regex(
    """([A-Za-z_:][A-Za-z0-9:._-]*)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>`]+))""",
)

private fun parseInlineHtml(content: String): InlineHtmlTag? {
    val match = INLINE_HTML_TAG.matchEntire(content.trim()) ?: return null
    val tag = match.groupValues[2].lowercase()
    val closing = match.groupValues[1] == "/"
    val selfClosing = match.groupValues[4] == "/"
    val attributes = INLINE_HTML_ATTRIBUTE.findAll(match.groupValues[3]).associate { attribute ->
        val value = attribute.groupValues[2]
            .ifEmpty { attribute.groupValues[3] }
            .ifEmpty { attribute.groupValues[4] }
        attribute.groupValues[1].lowercase() to unescapeMarkdown(value)
    }
    return InlineHtmlTag(tag, closing, selfClosing, attributes)
}
