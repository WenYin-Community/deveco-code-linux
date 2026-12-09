package org.deveco.code.session.ui.messages

import org.deveco.code.session.model.SessionLinkTarget
import org.deveco.code.session.model.parseSessionLink
import org.jetbrains.jewel.markdown.InlineMarkdown
import org.jetbrains.jewel.markdown.MarkdownBlock
import org.jetbrains.jewel.markdown.processing.MarkdownProcessor
import org.junit.Assert.assertEquals
import org.junit.Test

class FileReferenceLinksTest {

    @Test
    fun `links relative file references with line suffixes`() {
        assertEquals(
            "See [`src/Main.kt:42`](<src/Main.kt:42>) and [`docs/Guide.md#L7-L12`](<docs/Guide.md#L7-L12>).",
            linkifyFileReferences("See `src/Main.kt:42` and `docs/Guide.md#L7-L12`."),
        )
    }

    @Test
    fun `links absolute and Windows file references`() {
        assertEquals(
            "Open [`/tmp/Main.kt#L9`](</tmp/Main.kt#L9>) or [`C:\\repo\\Main.kt:3`](<C:%5Crepo%5CMain.kt:3>).",
            linkifyFileReferences("Open `/tmp/Main.kt#L9` or `C:\\repo\\Main.kt:3`."),
        )
    }

    @Test
    fun `keeps plain inline code and URLs unchanged`() {
        val markdown = "Use `val answer = 42`, `example.com`, `README.md`, or `https://example.com/Main.kt`."

        assertEquals(markdown, linkifyFileReferences(markdown))
    }

    @Test
    fun `does not rewrite existing links or task list brackets`() {
        assertEquals(
            "Read [`src/Main.kt:42`](https://example.com) then [`src/Other.kt`](<src/Other.kt>).",
            linkifyFileReferences("Read [`src/Main.kt:42`](https://example.com) then `src/Other.kt`."),
        )
        assertEquals(
            "- [ ] Inspect [`src/Main.kt`](<src/Main.kt>)",
            linkifyFileReferences("- [ ] Inspect `src/Main.kt`"),
        )
    }

    @Test
    fun `keeps fenced and indented code unchanged`() {
        val markdown = """
            ```text
            `src/Fenced.kt:12`
            ```
                `src/Indented.kt:8`
        """.trimIndent()

        assertEquals(markdown, linkifyFileReferences(markdown))
    }

    @Test
    fun `preserves longer inline code delimiters`() {
        assertEquals(
            "A ``src/File `name`.kt`` reference stays plain.",
            linkifyFileReferences("A ``src/File `name`.kt`` reference stays plain."),
        )
    }

    @Test
    fun `linkified references parse as markdown links around code spans`() {
        val blocks = MarkdownProcessor().processMarkdownDocument(
            linkifyFileReferences("Open `src/Main.kt:42`."),
        )
        val link = (blocks.single() as MarkdownBlock.Paragraph)
            .inlineContent
            .filterIsInstance<InlineMarkdown.Link>()
            .single()

        assertEquals("src/Main.kt:42", link.destination)
        assertEquals(listOf(InlineMarkdown.Code("src/Main.kt:42")), link.inlineContent)
    }

    @Test
    fun `linkified windows paths survive markdown parsing and link classification`() {
        val blocks = MarkdownProcessor().processMarkdownDocument(
            linkifyFileReferences("Open `D:\\repo\\entry\\Main.ets:42`."),
        )
        val link = (blocks.single() as MarkdownBlock.Paragraph)
            .inlineContent
            .filterIsInstance<InlineMarkdown.Link>()
            .single()

        assertEquals(
            SessionLinkTarget.File("D:\\repo\\entry\\Main.ets", 42, 42),
            parseSessionLink(link.destination),
        )
    }

    @Test
    fun `linkified relative backslash paths survive markdown parsing and link classification`() {
        val blocks = MarkdownProcessor().processMarkdownDocument(
            linkifyFileReferences("See `entry\\src\\main\\ets\\model\\GomokuEngine.ets`."),
        )
        val link = (blocks.single() as MarkdownBlock.Paragraph)
            .inlineContent
            .filterIsInstance<InlineMarkdown.Link>()
            .single()

        assertEquals(
            SessionLinkTarget.File("entry\\src\\main\\ets\\model\\GomokuEngine.ets"),
            parseSessionLink(link.destination),
        )
    }
}
