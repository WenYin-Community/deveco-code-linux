package org.deveco.code.session.ui

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextDecoration
import org.jetbrains.jewel.markdown.InlineMarkdown
import org.jetbrains.jewel.markdown.MarkdownBlock
import org.jetbrains.jewel.markdown.rendering.InlinesStyling
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownProcessorExtensionsTest {

    @Test
    fun `links bare URLs and email addresses`() {
        val links = processLinks("Visit https://example.com/docs and dev@example.com.")

        assertEquals(
            listOf("https://example.com/docs", "mailto:dev@example.com"),
            links.map { it.destination },
        )
    }

    @Test
    fun `does not autolink code spans or fenced code`() {
        val links = processLinks(
            """
                Use `https://example.com` literally.

                ```text
                https://example.com
                ```
            """.trimIndent(),
        )

        assertEquals(emptyList<String>(), links.map { it.destination })
    }

    @Test
    fun `parses all GitHub alert types as custom blocks`() {
        listOf("NOTE", "TIP", "IMPORTANT", "WARNING", "CAUTION").forEach { type ->
            val blocks = createSessionMarkdownProcessor()
                .processMarkdownDocument("> [!$type]\n> Review this before continuing.")

            assertEquals(type, 1, blocks.size)
            assertTrue(type, blocks.single() is MarkdownBlock.CustomBlock)
        }
    }

    @Test
    fun `keeps ordinary block quotes`() {
        val block = createSessionMarkdownProcessor()
            .processMarkdownDocument("> A regular quote")
            .single()

        assertTrue(block is MarkdownBlock.BlockQuote)
    }

    @Test
    fun `parses GFM tables as custom blocks`() {
        val block = createSessionMarkdownProcessor()
            .processMarkdownDocument(
                """
                    | Name | Status |
                    | :--- | :----: |
                    | Build | Pass |
                """.trimIndent(),
            )
            .single()

        assertTrue(block is MarkdownBlock.CustomBlock)
    }

    @Test
    fun `keeps text without a delimiter row as ordinary markdown`() {
        val block = createSessionMarkdownProcessor()
            .processMarkdownDocument(
                """
                    | Name | Status |
                    | Build | Pass |
                """.trimIndent(),
            )
            .single()

        assertTrue(block is MarkdownBlock.Paragraph)
    }

    @Test
    fun `renders strikethrough with a line through span`() {
        val rendered = render("Removed ~~old text~~.")

        assertEquals("Removed old text.", rendered.text)
        val strikethrough = rendered.spanStyles.single {
            it.item.textDecoration == TextDecoration.LineThrough
        }
        assertEquals(8, strikethrough.start)
        assertEquals(16, strikethrough.end)
    }

    @Test
    fun `renders nested emphasis inside strikethrough`() {
        val rendered = render("~~**old** text~~")

        assertEquals("old text", rendered.text)
        assertTrue(
            rendered.spanStyles.any {
                it.item.textDecoration == TextDecoration.LineThrough &&
                    it.start == 0 &&
                    it.end == rendered.length
            },
        )
    }

    @Test
    fun `keeps links inside strikethrough`() {
        val rendered = render("~~[old](https://example.com)~~")

        assertEquals("old", rendered.text)
        assertTrue(
            rendered.spanStyles.any {
                it.item.textDecoration == TextDecoration.LineThrough &&
                    it.start == 0 &&
                    it.end == rendered.length
            },
        )
        assertEquals(1, rendered.getLinkAnnotations(0, rendered.length).size)
    }

    @Test
    fun `does not apply strikethrough inside inline code`() {
        val rendered = render("Use `~~literal~~`.")

        assertEquals("Use ~~literal~~.", rendered.text)
        assertTrue(rendered.spanStyles.none { it.item.textDecoration == TextDecoration.LineThrough })
    }

    private fun processLinks(markdown: String): List<InlineMarkdown.Link> = createSessionMarkdownProcessor()
        .processMarkdownDocument(markdown)
        .filterIsInstance<MarkdownBlock.Paragraph>()
        .flatMap { paragraph -> paragraph.inlineContent.filterIsInstance<InlineMarkdown.Link>() }

    private fun render(markdown: String): AnnotatedString {
        val paragraph = createSessionMarkdownProcessor()
            .processMarkdownDocument(markdown)
            .single() as MarkdownBlock.Paragraph
        return createSessionInlineMarkdownRenderer(createSessionStrikethroughRendererExtensions())
            .renderAsAnnotatedString(
                inlineMarkdown = paragraph.inlineContent,
                styling = plainInlinesStyling(),
                enabled = true,
                onUrlClicked = null,
            )
    }

    private fun plainInlinesStyling(): InlinesStyling {
        val constructor = InlinesStyling::class.java.constructors
            .filter { it.parameterTypes.firstOrNull() == TextStyle::class.java }
            .minBy { it.parameterCount }
        return constructor.newInstance(
            *Array(constructor.parameterCount) { index ->
                when {
                    index == 0 -> TextStyle()
                    constructor.parameterTypes[index] == Boolean::class.javaPrimitiveType -> false
                    else -> SpanStyle()
                }
            },
        ) as InlinesStyling
    }
}
