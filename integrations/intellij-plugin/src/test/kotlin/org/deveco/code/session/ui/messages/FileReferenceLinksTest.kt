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

    @Test
    fun `linkifies grep file headers and line rows`() {
        val output = """
            Found 2 matches

            D:\repo\entry\A.ets:
              Line 10: val x = 1
              Line 34: val y = 2

            D:\repo\entry\B.ets:
              Line 5: hello
        """.trimIndent()

        assertEquals(
            """
            Found 2 matches

            [`D:\repo\entry\A.ets`](<D:%5Crepo%5Centry%5CA.ets>):
              [Line 10](<D:%5Crepo%5Centry%5CA.ets:10>): val x = 1
              [Line 34](<D:%5Crepo%5Centry%5CA.ets:34>): val y = 2

            [`D:\repo\entry\B.ets`](<D:%5Crepo%5Centry%5CB.ets>):
              [Line 5](<D:%5Crepo%5Centry%5CB.ets:5>): hello
            """.trimIndent(),
            linkifyGrepReferences(output),
        )
    }

    @Test
    fun `linkified grep rows parse as file targets with their lines`() {
        // The header and its indented Line rows are one paragraph (lazy
        // continuation), so the links share it in document order.
        val blocks = MarkdownProcessor().processMarkdownDocument(
            linkifyGrepReferences("D:\\repo\\entry\\A.ets:\n  Line 10: val x = 1"),
        )
        val links = (blocks.single() as MarkdownBlock.Paragraph).inlineContent
            .filterIsInstance<InlineMarkdown.Link>()

        assertEquals(2, links.size)
        assertEquals(
            SessionLinkTarget.File("D:\\repo\\entry\\A.ets"),
            parseSessionLink(links[0].destination),
        )
        assertEquals(
            SessionLinkTarget.File("D:\\repo\\entry\\A.ets", 10, 10),
            parseSessionLink(links[1].destination),
        )
    }

    @Test
    fun `keeps non file grep rows and line rows without a header unchanged`() {
        val output = "Found 0 matches\nNo files found\n  Line 10: not under any file header"

        assertEquals(output, linkifyGrepReferences(output))
    }

    @Test
    fun `keeps fenced code in grep output unchanged`() {
        val markdown = "```text\nD:\\repo\\A.ets:\n  Line 1: inside a fence\n```"

        assertEquals(markdown, linkifyGrepReferences(markdown))
    }

    @Test
    fun `a header that fails the path check resets the group`() {
        val output = """
            D:\repo\A.ets:
              Line 10: val x = 1
            D:\my dir\B.ets:
              Line 20: val y = 2
        """.trimIndent()

        // The spaced B.ets header reads as a file path but fails the safety
        // checks: its rows must stay plain, not mis-link to the previous A.ets.
        assertEquals(
            """
            [`D:\repo\A.ets`](<D:%5Crepo%5CA.ets>):
              [Line 10](<D:%5Crepo%5CA.ets:10>): val x = 1
            D:\my dir\B.ets:
              Line 20: val y = 2
            """.trimIndent(),
            linkifyGrepReferences(output),
        )
    }

    @Test
    fun `extension less grep headers linkify with their match rows`() {
        val output = "D:\\repo\\Makefile:\n  Line 3: all: build"

        assertEquals(
            "[`D:\\repo\\Makefile`](<D:%5Crepo%5CMakefile>):\n  [Line 3](<D:%5Crepo%5CMakefile:3>): all: build",
            linkifyGrepReferences(output),
        )
    }

    @Test
    fun `extension less grep links classify as file targets`() {
        val blocks = MarkdownProcessor().processMarkdownDocument(
            linkifyGrepReferences("D:\\repo\\Makefile:\n  Line 3: all: build"),
        )
        val links = (blocks.single() as MarkdownBlock.Paragraph).inlineContent
            .filterIsInstance<InlineMarkdown.Link>()

        assertEquals(2, links.size)
        assertEquals(SessionLinkTarget.File("D:\\repo\\Makefile"), parseSessionLink(links[0].destination))
        assertEquals(SessionLinkTarget.File("D:\\repo\\Makefile", 3, 3), parseSessionLink(links[1].destination))
    }
}
