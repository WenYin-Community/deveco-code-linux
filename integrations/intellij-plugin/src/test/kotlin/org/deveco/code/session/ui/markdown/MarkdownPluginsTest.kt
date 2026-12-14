package org.deveco.code.session.ui.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownPluginsTest {
    @Test
    fun `numbers footnotes by first reference and supports repeat refs`() {
        val blocks = MarkdownDocumentParser.parse(
            """
            First [^b], again [^b], then [^a].

            [^a]: Definition A
            [^b]: Definition B
            """.trimIndent(),
        )

        val paragraph = blocks.first() as MarkdownBlockNode.Paragraph
        val refs = paragraph.inlines.filterIsInstance<MarkdownInlineNode.FootnoteRef>()
        assertEquals(listOf(1 to 0, 1 to 1, 2 to 0), refs.map { it.number to it.subId })

        val section = blocks.last() as MarkdownBlockNode.FootnoteSection
        assertEquals(listOf("b", "a"), section.items.map { it.label })
        assertEquals(listOf(1, 2), section.items.map { it.number })
        assertEquals(
            listOf("Definition B", "Definition A"),
            section.items.map { item -> plainText((item.children.single() as MarkdownBlockNode.Paragraph).inlines) },
        )
    }

    @Test
    fun `supports inline footnotes and ignores unreferenced definitions`() {
        val blocks = MarkdownDocumentParser.parse(
            """
            Inline ^[note with *emphasis*] and [^used].

            [^used]: Used
            [^unused]: Unused
            """.trimIndent(),
        )

        val refs = (blocks.first() as MarkdownBlockNode.Paragraph).inlines
            .filterIsInstance<MarkdownInlineNode.FootnoteRef>()
        assertEquals(listOf(1, 2), refs.map { it.number })

        val section = blocks.last() as MarkdownBlockNode.FootnoteSection
        assertEquals(2, section.items.size)
        val inlineParagraph = section.items.first().children.single() as MarkdownBlockNode.Paragraph
        assertEquals("note with emphasis", plainText(inlineParagraph.inlines))
        assertTrue(inlineParagraph.inlines.any { it is MarkdownInlineNode.Emphasis })
        assertEquals("used", section.items[1].label)
    }

    @Test
    fun `keeps inline footnotes in separate paragraphs distinct`() {
        val blocks = MarkdownDocumentParser.parse("First ^[one].\n\nSecond ^[two].\n")
        val section = blocks.last() as MarkdownBlockNode.FootnoteSection
        assertEquals(2, section.items.size)
        assertEquals(
            listOf("one", "two"),
            section.items.map { item ->
                plainText((item.children.single() as MarkdownBlockNode.Paragraph).inlines).trimEnd('.')
            },
        )
    }

    @Test
    fun `parses upstream definition list structure`() {
        val blocks = MarkdownDocumentParser.parse(
            """
            Term one
            : Definition one
              continued

            Term two
            : Definition two
            """.trimIndent(),
        )

        val list = blocks.single() as MarkdownBlockNode.DefinitionList
        assertEquals(2, list.items.size)
        assertEquals("Term one", plainText(list.items[0].term))
        assertEquals("Term two", plainText(list.items[1].term))
        assertEquals(1, list.items[0].definitions.size)
        assertEquals(1, list.items[1].definitions.size)
        assertEquals(
            "Definition one continued",
            plainText((list.items[0].definitions.single().single() as MarkdownBlockNode.Paragraph).inlines),
        )
    }

    @Test
    fun `parses mark sub sup and ins with upstream delimiter rules`() {
        val inlines = (
            MarkdownDocumentParser.parse("==mark== ++ins++ H~2~O x^2^ H~a b~O\n")
                .single() as MarkdownBlockNode.Paragraph
            ).inlines

        assertTrue(inlines[0] is MarkdownInlineNode.Highlight)
        assertTrue(inlines[2] is MarkdownInlineNode.Inserted)
        assertTrue(inlines.drop(4).any { it is MarkdownInlineNode.Subscript })
        assertTrue(inlines.any { it is MarkdownInlineNode.Superscript })
        assertTrue(plainText(inlines).contains("H~a b~O"))

        val odd = (
            MarkdownDocumentParser.parse("===x=== and +++y+++\n")
                .single() as MarkdownBlockNode.Paragraph
            ).inlines
        assertTrue(odd[0] is MarkdownInlineNode.Text)
        assertTrue(odd[1] is MarkdownInlineNode.Highlight)
        assertTrue(odd.any { it is MarkdownInlineNode.Inserted })
        assertEquals("=x= and +y+", plainText(odd))
    }

    @Test
    fun `parses abbreviations with titles and leaves code spans untouched`() {
        val inlines = (
            MarkdownDocumentParser.parse(
                """
                *[HTML]: HyperText Markup Language

                HTML, `HTML`, and [HTML](/docs).
                """.trimIndent(),
            ).single() as MarkdownBlockNode.Paragraph
            ).inlines

        val abbreviation = inlines.first() as MarkdownInlineNode.Abbreviation
        assertEquals("HyperText Markup Language", abbreviation.title)
        assertEquals("HTML", plainText(abbreviation.children))
        assertTrue(inlines.any { it is MarkdownInlineNode.Code && it.content == "HTML" })
        assertTrue(
            inlines.filterIsInstance<MarkdownInlineNode.Link>()
                .any { it.children.single() is MarkdownInlineNode.Abbreviation },
        )
        assertEquals("HTML, HTML, and HTML.", plainText(inlines))
    }

    @Test
    fun `parses details blocks with markdown body across blank lines`() {
        val details = MarkdownDocumentParser.parse(
            """
            <details>
            <summary>Click to expand</summary>

            Body with **strong** text.
            </details>
            """.trimIndent(),
        ).single() as MarkdownBlockNode.Details

        assertEquals("Click to expand", plainText(details.summary))
        val body = details.children.single() as MarkdownBlockNode.Paragraph
        assertEquals("Body with strong text.", plainText(body.inlines))
        assertTrue(body.inlines.any { it is MarkdownInlineNode.Strong })
    }
}
