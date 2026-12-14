package org.deveco.code.session.ui.markdown

internal data class MarkdownOptions(
    val html: Boolean = true,
    val linkify: Boolean = true,
    val typographer: Boolean = false,
    val breaks: Boolean = false,
    val xhtmlOut: Boolean = false,
    val langPrefix: String = "language-",
    val quotes: String = "\u201C\u201D\u2018\u2019",
    val maxNesting: Int = 100,
)
