package org.deveco.code.session.ui.markdown

internal enum class MarkdownAlertType {
    NOTE,
    TIP,
    IMPORTANT,
    WARNING,
    CAUTION,
}

internal sealed interface MarkdownInlineNode {
    data class Text(val text: String) : MarkdownInlineNode

    data class Code(val content: String) : MarkdownInlineNode

    data class Math(val content: String) : MarkdownInlineNode

    data class Emphasis(val children: List<MarkdownInlineNode>) : MarkdownInlineNode

    data class Strong(val children: List<MarkdownInlineNode>) : MarkdownInlineNode

    data class Strikethrough(val children: List<MarkdownInlineNode>) : MarkdownInlineNode

    data class Highlight(val children: List<MarkdownInlineNode>) : MarkdownInlineNode

    data class Subscript(val children: List<MarkdownInlineNode>) : MarkdownInlineNode

    data class Superscript(val children: List<MarkdownInlineNode>) : MarkdownInlineNode

    data class Inserted(val children: List<MarkdownInlineNode>) : MarkdownInlineNode

    data class Abbreviation(val title: String, val children: List<MarkdownInlineNode>) : MarkdownInlineNode

    data class FootnoteRef(val label: String, val number: Int, val subId: Int = 0) : MarkdownInlineNode

    data class Link(val destination: String, val title: String?, val children: List<MarkdownInlineNode>) :
        MarkdownInlineNode

    data class Image(val source: String, val title: String?, val alt: List<MarkdownInlineNode>) : MarkdownInlineNode

    data object SoftBreak : MarkdownInlineNode

    data object HardBreak : MarkdownInlineNode

    data class Html(val content: String) : MarkdownInlineNode
}

internal sealed interface MarkdownBlockNode {
    data class Paragraph(val inlines: List<MarkdownInlineNode>, val hidden: Boolean = false) : MarkdownBlockNode

    data class Heading(val level: Int, val inlines: List<MarkdownInlineNode>) : MarkdownBlockNode

    data class CodeBlock(val content: String, val info: String, val fenced: Boolean) : MarkdownBlockNode

    data class MathBlock(val content: String) : MarkdownBlockNode

    data class BlockQuote(val children: List<MarkdownBlockNode>, val alert: MarkdownAlertType? = null) :
        MarkdownBlockNode

    data class BulletList(val items: List<MarkdownListItem>, val tight: Boolean) : MarkdownBlockNode

    data class OrderedList(val start: Int, val items: List<MarkdownListItem>, val tight: Boolean) : MarkdownBlockNode

    data class Table(
        val header: List<List<MarkdownInlineNode>>,
        val alignments: List<String>,
        val rows: List<List<List<MarkdownInlineNode>>>,
    ) : MarkdownBlockNode

    data class DefinitionList(val items: List<MarkdownDefinitionItem>) : MarkdownBlockNode

    data class Details(
        val summary: List<MarkdownInlineNode>,
        val children: List<MarkdownBlockNode>,
        val initiallyOpen: Boolean,
    ) : MarkdownBlockNode

    data class FootnoteSection(val items: List<MarkdownFootnoteItem>) : MarkdownBlockNode

    data class HtmlBlock(val content: String) : MarkdownBlockNode

    data object ThematicBreak : MarkdownBlockNode
}

internal data class MarkdownListItem(val children: List<MarkdownBlockNode>, val task: Boolean? = null)

internal data class MarkdownDefinitionItem(
    val term: List<MarkdownInlineNode>,
    val definitions: List<List<MarkdownBlockNode>>,
)

internal data class MarkdownFootnoteItem(val label: String, val number: Int, val children: List<MarkdownBlockNode>)

internal fun plainText(nodes: List<MarkdownInlineNode>): String = buildString {
    nodes.forEach { node ->
        when (node) {
            is MarkdownInlineNode.Text -> append(node.text)

            is MarkdownInlineNode.Code -> append(node.content)

            is MarkdownInlineNode.Math -> append(node.content)

            is MarkdownInlineNode.Emphasis -> append(plainText(node.children))

            is MarkdownInlineNode.Strong -> append(plainText(node.children))

            is MarkdownInlineNode.Strikethrough -> append(plainText(node.children))

            is MarkdownInlineNode.Highlight -> append(plainText(node.children))

            is MarkdownInlineNode.Subscript -> append(plainText(node.children))

            is MarkdownInlineNode.Superscript -> append(plainText(node.children))

            is MarkdownInlineNode.Inserted -> append(plainText(node.children))

            is MarkdownInlineNode.Abbreviation -> append(plainText(node.children))

            is MarkdownInlineNode.FootnoteRef -> {
                append(node.number)
                if (node.subId > 0) append(":${node.subId}")
            }

            is MarkdownInlineNode.Link -> append(plainText(node.children))

            is MarkdownInlineNode.Image -> append(plainText(node.alt))

            MarkdownInlineNode.SoftBreak -> append(' ')

            MarkdownInlineNode.HardBreak -> append('\n')

            is MarkdownInlineNode.Html -> append(node.content)
        }
    }
}
