package org.deveco.code.session.ui.markdown

internal fun tableToMarkdown(table: MarkdownBlockNode.Table): String {
    val columnCount = maxOf(
        table.header.size,
        table.alignments.size,
        table.rows.maxOfOrNull { it.size } ?: 0,
    )
    val header = List(columnCount) { table.header.getOrNull(it).orEmpty().toMarkdownCell() }
    val delimiter = List(columnCount) { table.alignments.getOrNull(it).toMarkdownDelimiter() }
    return buildString {
        appendMarkdownRow(header)
        appendMarkdownRow(delimiter)
        table.rows.forEach { row ->
            appendMarkdownRow(List(columnCount) { row.getOrNull(it).orEmpty().toMarkdownCell() })
        }
    }.trimEnd()
}

private fun StringBuilder.appendMarkdownRow(cells: List<String>) {
    append("| ")
    append(cells.joinToString(" | "))
    append(" |\n")
}

private fun String?.toMarkdownDelimiter(): String = when (this) {
    "left" -> ":---"
    "center" -> ":---:"
    "right" -> "---:"
    else -> "---"
}

private fun List<MarkdownInlineNode>.toMarkdownCell(): String = joinToString("") { it.toMarkdown() }

private fun MarkdownInlineNode.toMarkdown(): String = when (this) {
    is MarkdownInlineNode.Text -> escapeTableCell(text)
    is MarkdownInlineNode.Code -> markdownCodeSpan(content)
    is MarkdownInlineNode.Math -> "\$$content\$"
    is MarkdownInlineNode.Emphasis -> "*${children.toMarkdownCell()}*"
    is MarkdownInlineNode.Strong -> "**${children.toMarkdownCell()}**"
    is MarkdownInlineNode.Strikethrough -> "~~${children.toMarkdownCell()}~~"
    is MarkdownInlineNode.Highlight -> "==${children.toMarkdownCell()}=="
    is MarkdownInlineNode.Subscript -> "~${children.toMarkdownCell()}~"
    is MarkdownInlineNode.Superscript -> "^${children.toMarkdownCell()}^"
    is MarkdownInlineNode.Inserted -> "++${children.toMarkdownCell()}++"
    is MarkdownInlineNode.Abbreviation -> children.toMarkdownCell()
    is MarkdownInlineNode.FootnoteRef -> "[^${escapeTableCell(label)}]"
    is MarkdownInlineNode.Link -> "[${children.toMarkdownCell()}](${escapeLink(destination)})"
    is MarkdownInlineNode.Image -> "![${alt.toMarkdownCell()}](${escapeLink(source)})"
    MarkdownInlineNode.SoftBreak -> " "
    MarkdownInlineNode.HardBreak -> "<br>"
    is MarkdownInlineNode.Html -> content
}

private fun markdownCodeSpan(content: String): String {
    val longestRun = "`+".toRegex().findAll(content).maxOfOrNull { it.value.length } ?: 0
    val fence = "`".repeat(longestRun + 1)
    val pad = content.startsWith('`') || content.endsWith('`') || content.startsWith(' ') || content.endsWith(' ')
    return if (pad) "$fence $content $fence" else "$fence$content$fence"
}

private fun escapeTableCell(text: String): String = text.replace("\\", "\\\\").replace("|", "\\|").replace("\n", "<br>")

private fun escapeLink(value: String): String = value.replace("\\", "\\\\").replace(")", "\\)").replace(" ", "%20")
