package org.deveco.code.session.ui.markdown

internal data class MarkdownReference(val href: String, val title: String)

internal data class MarkdownParseResult(
    val tokens: MutableList<MarkdownToken>,
    val references: MutableMap<String, MarkdownReference> = mutableMapOf(),
)

internal fun normalizeReference(label: String): String =
    label.trim().replace(Regex("\\s+"), " ").lowercase().uppercase()
