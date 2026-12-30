package org.deveco.code.session.ui.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownMarkdownItCompatibilityTest {
    @Test
    fun `matches markdown-it linkify edge cases`() {
        assertNoLink("\\https://example.com")
        assertNoLink("http:/example.com/")

        val escaped = parseParagraph("https:\\//aa.org https://bb.org")
        assertEquals("https://aa.org https://bb.org", plainText(escaped))
        assertEquals(listOf("https://bb.org"), links(escaped).map { it.destination })

        val linkInLink = parseParagraph("</a>[https://example.com](https://example.com)")
        assertEquals(
            listOf("https://example.com", "https://example.com"),
            links(linkInLink).map { it.destination },
        )

        val nestedBrackets = parseParagraph("i.org[x[x][xx: htt://a.b://a")
        assertEquals(listOf("http://i.org"), links(nestedBrackets).map { it.destination })
        assertEquals("i.org[x[x][xx: htt://a.b://a", plainText(nestedBrackets))

        val emphasis = parseParagraph("**http://example.com/foobar**")
        val link = flatten(emphasis).filterIsInstance<MarkdownInlineNode.Link>().single()
        assertEquals("http://example.com/foobar", link.destination)
        assertEquals("http://example.com/foobar", plainText(link.children))
    }

    @Test
    fun `matches markdown-it fuzzy links and emails`() {
        val fuzzy = parseParagraph("www.example.org test@example.com google.com")
        assertEquals(
            listOf("http://www.example.org", "mailto:test@example.com", "http://google.com"),
            links(fuzzy).map { it.destination },
        )

        val angleAutolink = parseParagraph("<https://foo.bar/baz bim>")
        assertEquals(listOf("https://foo.bar/baz"), links(angleAutolink).map { it.destination })
        assertEquals("<https://foo.bar/baz bim>", plainText(angleAutolink))
    }

    @Test
    fun `matches markdown-it punycode normalization`() {
        val cases = listOf(
            "<http://xn--γ.com/>" to ("http://xn--xn---emd.com/" to "http://xn--γ.com/"),
            "test xn--n3h.net foo" to ("http://xn--n3h.net" to "☃.net"),
            "test http://☃.net/ foo" to ("http://xn--n3h.net/" to "http://☃.net/"),
            "test //xn--n3h.net/ foo" to ("//xn--n3h.net/" to "//☃.net/"),
            "test xn--n3h@xn--n3h.net foo" to ("mailto:xn--n3h@xn--n3h.net" to "xn--n3h@☃.net"),
        )
        cases.forEach { (source, expected) ->
            val link = links(parseParagraph(source)).single()
            assertEquals(expected.first, link.destination)
            assertEquals(expected.second, plainText(link.children))
        }

        val longHost = List(140) { "a" }.joinToString(".")
        val longLink = links(parseParagraph("[long](<http://$longHost/>)")).single()
        assertEquals("http:///", longLink.destination)
    }

    @Test
    fun `matches markdown-it reference definitions across lines`() {
        val blocks = MarkdownDocumentParser.parse("[foo]:\n/url\n\n[foo]\n")
        val link = (blocks.single() as MarkdownBlockNode.Paragraph).inlines.single() as MarkdownInlineNode.Link
        assertEquals("/url", link.destination)
        assertEquals("foo", plainText(link.children))

        val titled = MarkdownDocumentParser.parse(
            "[Foo bar]:\n<my url>\n'title'\n\n[Foo bar]\n",
        ).single() as MarkdownBlockNode.Paragraph
        val titledLink = titled.inlines.single() as MarkdownInlineNode.Link
        assertEquals("my%20url", titledLink.destination)
        assertEquals("title", titledLink.title)
    }

    @Test
    fun `keeps markdown-it image token shape`() {
        val result = MarkdownBlockParser().parse(
            "![foo *bar*]\n\n[foo *bar*]: train.jpg \"train & tracks\"\n",
            MarkdownOptions(),
        )
        val inline = result.tokens.first { it.type == "inline" }
        inline.children = MarkdownInlineParser(inline.content, result.references, MarkdownOptions()).parse()
        val image = inline.children!!.single { it.type == "image" }
        assertEquals("", image.attrs["alt"])
        assertEquals("train.jpg", image.attrs["src"])
        assertEquals("train & tracks", image.attrs["title"])
        assertEquals("foo *bar*", image.content)
        assertEquals(listOf("text", "em_open", "text", "em_close"), image.children!!.map { it.type })

        val rendered = MarkdownDocumentParser.parse("![foo *bar*](/url)\n")
            .single() as MarkdownBlockNode.Paragraph
        val node = rendered.inlines.single() as MarkdownInlineNode.Image
        assertEquals("foo bar", plainText(node.alt))
    }

    @Test
    fun `matches markdown-it table token attributes`() {
        val result = MarkdownBlockParser().parse(
            "| a | b |\n| :- | -: |\n| 1 | 2 |\n",
            MarkdownOptions(),
        )
        val cells = result.tokens.filter { it.type == "th_open" || it.type == "td_open" }
        assertEquals(listOf("text-align:left", "text-align:right"), cells.take(2).map { it.attrs["style"] })
        assertEquals(listOf("text-align:left", "text-align:right"), cells.drop(2).map { it.attrs["style"] })

        val table = MarkdownDocumentParser.parse(
            "| a | b |\n| :-: | -: |\n| 1 | 2 |\n",
        ).single() as MarkdownBlockNode.Table
        assertEquals(listOf("center", "right"), table.alignments)
    }

    @Test
    fun `expands markdown-it emoji shortcodes outside code and autolinks`() {
        assertEquals(1903, MarkdownEmoji.shortcodeCount)

        val inlines = parseParagraph(
            ":smile: :rocket: `:smile:` https://example.com/:rocket: [docs :rocket:](/docs) :unknown_emoji:",
        )

        assertEquals(
            "\uD83D\uDE04 \uD83D\uDE80 :smile: https://example.com/:rocket: docs \uD83D\uDE80 :unknown_emoji:",
            plainText(inlines),
        )

        val shortcuts = parseParagraph(":) http://example.com :/ ok")
        assertEquals("\uD83D\uDE03 http://example.com \uD83D\uDE15 ok", plainText(shortcuts))
    }

    @Test
    fun `matches markdown-it paragraph interruption rules`() {
        val blocks = MarkdownDocumentParser.parse("foo\n1.\n")
        assertEquals(1, blocks.size)
        assertEquals("foo 1.", plainText((blocks.single() as MarkdownBlockNode.Paragraph).inlines))

        val list = MarkdownDocumentParser.parse("foo\n1. bar\n")
        assertEquals(2, list.size)
        assertEquals(1, (list[1] as MarkdownBlockNode.OrderedList).start)
    }

    @Test
    fun `rejects markdown-it blocked link protocols`() {
        val source = """
            [xss link](javascript:alert(1))

            [xss link](JAVASCRIPT:alert(1))

            [xss link](vbscript:alert(1))

            [xss link](data:text/html;base64,PHNjcmlwdD4=)
        """.trimIndent()
        val blocks = MarkdownDocumentParser.parse(source).filterIsInstance<MarkdownBlockNode.Paragraph>()
        assertEquals(4, blocks.size)
        blocks.forEach { assertTrue(links(it.inlines).isEmpty()) }

        val image = MarkdownDocumentParser.parse("![ok](data:image/png;base64,AAAA)\n")
            .single() as MarkdownBlockNode.Paragraph
        assertEquals("data:image/png;base64,AAAA", (image.inlines.single() as MarkdownInlineNode.Image).source)

        val normal = parseParagraph("[normal](/javascript:link)")
        assertEquals(listOf("/javascript:link"), links(normal).map { it.destination })
    }

    @Test
    fun `renders local file links and profiler links`() {
        val fileLink = parseParagraph("[main](file:///C:/project/Main.ets#L10)")
        assertEquals(listOf("file:///C:/project/Main.ets#L10"), links(fileLink).map { it.destination })

        val profilerLink = parseParagraph("[jump](deveco-studio://profiler?{\"type\":\"UNIT_RANGE_JUMP\"})")
        assertEquals(
            listOf("deveco-studio://profiler?%7B%22type%22:%22UNIT_RANGE_JUMP%22%7D"),
            links(profilerLink).map { it.destination },
        )
        val encodedProfilerLink = parseParagraph(
            "[jump](deveco-studio://profiler?%7B%22type%22%3A%22UNIT_RANGE_JUMP%22%7D)",
        )
        assertEquals(
            listOf("deveco-studio://profiler?%7B%22type%22%3A%22UNIT_RANGE_JUMP%22%7D"),
            links(encodedProfilerLink).map { it.destination },
        )

        val fileImage = parseParagraph("![pic](file:///C:/project/pic.png)")
        assertTrue(flatten(fileImage).none { it is MarkdownInlineNode.Image })
    }

    private fun assertNoLink(source: String) {
        val inlines = parseParagraph(source)
        assertTrue("expected no links in $source", links(inlines).isEmpty())
        assertTrue(plainText(inlines).isNotEmpty())
    }

    private fun parseParagraph(source: String): List<MarkdownInlineNode> =
        (MarkdownDocumentParser.parse("$source\n").single() as MarkdownBlockNode.Paragraph).inlines

    private fun links(nodes: List<MarkdownInlineNode>): List<MarkdownInlineNode.Link> =
        flatten(nodes).filterIsInstance<MarkdownInlineNode.Link>()

    private fun flatten(nodes: List<MarkdownInlineNode>): List<MarkdownInlineNode> = nodes.flatMap { node ->
        when (node) {
            is MarkdownInlineNode.Emphasis -> listOf(node) + flatten(node.children)
            is MarkdownInlineNode.Strong -> listOf(node) + flatten(node.children)
            is MarkdownInlineNode.Strikethrough -> listOf(node) + flatten(node.children)
            is MarkdownInlineNode.Link -> listOf(node) + flatten(node.children)
            is MarkdownInlineNode.Image -> listOf(node) + flatten(node.alt)
            else -> listOf(node)
        }
    }
}
