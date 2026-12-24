package org.deveco.code.session.ui.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownDocumentParserTest {
    @Test
    fun `parses headings fences indented code and thematic breaks`() {
        val blocks = MarkdownDocumentParser.parse(
            """
            # Heading

            Setext
            ------

            ```kotlin title=Example.kt
            val value = 1
            ```

                indented
                code

            ***
            """.trimIndent(),
        )

        assertEquals(1, (blocks[0] as MarkdownBlockNode.Heading).level)
        assertEquals("Heading", plainText((blocks[0] as MarkdownBlockNode.Heading).inlines))
        assertEquals(2, (blocks[1] as MarkdownBlockNode.Heading).level)
        assertEquals("kotlin title=Example.kt", (blocks[2] as MarkdownBlockNode.CodeBlock).info)
        assertEquals("val value = 1\n", (blocks[2] as MarkdownBlockNode.CodeBlock).content)
        assertEquals("indented\ncode\n", (blocks[3] as MarkdownBlockNode.CodeBlock).content)
        assertFalse((blocks[3] as MarkdownBlockNode.CodeBlock).fenced)
        assertEquals(MarkdownBlockNode.ThematicBreak, blocks[4])
    }

    @Test
    fun `parses tight nested and loose lists`() {
        val tightBlocks = MarkdownDocumentParser.parse(
            """
            - a
              - b
            - c
            """.trimIndent(),
        )
        val tight = tightBlocks.single() as MarkdownBlockNode.BulletList
        assertTrue(tight.tight)
        assertEquals(2, tight.items.size)
        assertEquals("a", plainText((tight.items[0].children[0] as MarkdownBlockNode.Paragraph).inlines))
        val nested = tight.items[0].children[1] as MarkdownBlockNode.BulletList
        assertTrue(nested.tight)
        assertEquals("b", plainText((nested.items[0].children[0] as MarkdownBlockNode.Paragraph).inlines))

        val loose = MarkdownDocumentParser.parse("- a\n\n- b\n").single() as MarkdownBlockNode.BulletList
        assertFalse(loose.tight)
        assertEquals(2, loose.items.size)
    }

    @Test
    fun `parses ordered list start and task markers`() {
        val ordered = MarkdownDocumentParser.parse("3. three\n4. four\n").single() as MarkdownBlockNode.OrderedList
        assertEquals(3, ordered.start)
        assertEquals(2, ordered.items.size)

        val zeroBased = MarkdownDocumentParser.parse("0. first\n1. second\n")
            .single() as MarkdownBlockNode.OrderedList
        assertEquals(0, zeroBased.start)
        assertEquals(2, zeroBased.items.size)

        val tasks = MarkdownDocumentParser.parse("- [x] done\n- [ ] open\n").single() as MarkdownBlockNode.BulletList
        assertEquals(true, tasks.items[0].task)
        assertEquals(false, tasks.items[1].task)
        assertEquals("done", plainText((tasks.items[0].children.single() as MarkdownBlockNode.Paragraph).inlines))
    }

    @Test
    fun `parses tables with alignment escaped pipes and inline content`() {
        val table = MarkdownDocumentParser.parse(
            """
            | Name | Value |
            | :--- | ---: |
            | a \| b | `x` |
            """.trimIndent(),
        ).single() as MarkdownBlockNode.Table

        assertEquals(listOf("left", "right"), table.alignments)
        assertEquals("Name", plainText(table.header[0]))
        assertEquals("a | b", plainText(table.rows[0][0]))
        assertEquals("x", (table.rows[0][1].single() as MarkdownInlineNode.Code).content)
    }

    @Test
    fun `resolves reference links and images`() {
        val blocks = MarkdownDocumentParser.parse(
            """
            [foo]: <https://example.com/a b> 'Title'

            [foo] and ![foo]
            """.trimIndent(),
        )
        val inlines = (blocks.single() as MarkdownBlockNode.Paragraph).inlines

        val link = inlines[0] as MarkdownInlineNode.Link
        assertEquals("https://example.com/a%20b", link.destination)
        assertEquals("Title", link.title)
        assertEquals("foo", plainText(link.children))

        val image = inlines[2] as MarkdownInlineNode.Image
        assertEquals("https://example.com/a%20b", image.source)
        assertEquals("Title", image.title)
        assertEquals("foo", plainText(image.alt))
    }

    @Test
    fun `handles emphasis strikethrough code entities and hard breaks`() {
        val inlines = MarkdownDocumentParser.parse(
            "***both*** ~~gone~~ `code` &#1; &#x1F600; &amp;\nnext  \nline\n",
        ).single().let { (it as MarkdownBlockNode.Paragraph).inlines }

        assertTrue(inlines[0] is MarkdownInlineNode.Emphasis)
        assertTrue((inlines[0] as MarkdownInlineNode.Emphasis).children.single() is MarkdownInlineNode.Strong)
        assertTrue(inlines[2] is MarkdownInlineNode.Strikethrough)
        assertEquals("code", (inlines[4] as MarkdownInlineNode.Code).content)
        assertEquals("both gone code \uFFFD \uD83D\uDE00 & next\nline", plainText(inlines))
        assertTrue(inlines.any { it == MarkdownInlineNode.HardBreak })
        assertTrue(inlines.any { it == MarkdownInlineNode.SoftBreak })
    }

    @Test
    fun `parses autolinks linkify and safe image data links`() {
        val blocks = MarkdownDocumentParser.parse(
            "<https://example.com> <a@b.com> https://x.test/a_(b). www.example.com a@b.com\n",
        )
        val links = flattenInlines((blocks.single() as MarkdownBlockNode.Paragraph).inlines)
            .filterIsInstance<MarkdownInlineNode.Link>()

        assertEquals(
            listOf(
                "https://example.com",
                "mailto:a@b.com",
                "https://x.test/a_(b)",
                "http://www.example.com",
                "mailto:a@b.com",
            ),
            links.map { it.destination },
        )

        val unsafe = MarkdownDocumentParser.parse("[bad](javascript:alert(1))\n")
            .single() as MarkdownBlockNode.Paragraph
        assertTrue(unsafe.inlines.none { it is MarkdownInlineNode.Link })

        val image = MarkdownDocumentParser.parse("![ok](data:image/png;base64,AAAA)\n")
            .single() as MarkdownBlockNode.Paragraph
        assertEquals("data:image/png;base64,AAAA", (image.inlines.single() as MarkdownInlineNode.Image).source)

        val escapedSpace = MarkdownDocumentParser.parse("[a](foo\\ )\n")
            .single() as MarkdownBlockNode.Paragraph
        assertTrue(escapedSpace.inlines.none { it is MarkdownInlineNode.Link })
    }

    @Test
    fun `normalizes link urls like markdown-it mdurl and punycode`() {
        val inlines = MarkdownDocumentParser.parse(
            """
            [space](<https://example.com/a b>) [unicode](https://例え.テスト/中文)
            <https://例え.テスト> [entity](<foo&#1;bar>)
            """.trimIndent(),
        ).single().let { (it as MarkdownBlockNode.Paragraph).inlines }
        val links = inlines.filterIsInstance<MarkdownInlineNode.Link>()

        assertEquals("https://example.com/a%20b", links[0].destination)
        assertEquals("https://xn--r8jz45g.xn--zckzah/%E4%B8%AD%E6%96%87", links[1].destination)
        assertEquals("https://xn--r8jz45g.xn--zckzah", links[2].destination)
        assertEquals("https://例え.テスト", plainText(links[2].children))
        assertEquals("foo&#1;bar", links[3].destination)
    }

    @Test
    fun `parses inline html alert blocks and malformed input without crashing`() {
        val htmlTokens = MarkdownInlineParser("<b>bold</b> <a href=\"x\">link</a><br>next").parse()
        assertTrue(
            "tokens=${htmlTokens.map { "${it.type}:${it.content}" }}",
            htmlTokens.isNotEmpty(),
        )
        val html = MarkdownDocumentParser.parse("<b>bold</b> <a href=\"x\">link</a><br>next\n")
            .single() as MarkdownBlockNode.Paragraph
        assertTrue("html=$html", html.inlines.isNotEmpty())
        assertTrue("inlines=$html", html.inlines[0] is MarkdownInlineNode.Strong)
        assertTrue("inlines=$html", html.inlines[2] is MarkdownInlineNode.Link)
        assertEquals("next", plainText(html.inlines.drop(4)))

        val quote = MarkdownDocumentParser.parse("> [!WARNING]\n> Careful\n").single()
            as MarkdownBlockNode.BlockQuote
        assertEquals(MarkdownAlertType.WARNING, quote.alert)
        assertEquals("Careful", plainText((quote.children.single() as MarkdownBlockNode.Paragraph).inlines))

        val codeQuote = MarkdownDocumentParser.parse("> `[!NOTE]` text\n").single()
            as MarkdownBlockNode.BlockQuote
        assertNull(codeQuote.alert)
        val codeTask = MarkdownDocumentParser.parse("- `[x]` done\n").single()
            as MarkdownBlockNode.BulletList
        assertNull(codeTask.items.single().task)

        val malformed = MarkdownDocumentParser.parse(
            "![x](bad\n- \n[foo]: <broken\n```\nunclosed\n",
        )
        assertNotNull(malformed)
        assertNull(MarkdownDocumentParser.parse("").firstOrNull())
    }

    @Test
    fun `applies typographer replacements and smart quotes outside code`() {
        val inlines = MarkdownDocumentParser.parse(
            "\"double\" 'single' don't (c) (tm) (r) +- ... ?????? !!!! ,, -- --- `(c) \"x\"`\n",
            MarkdownOptions(typographer = true),
        ).single().let { (it as MarkdownBlockNode.Paragraph).inlines }

        assertEquals(
            "\u201Cdouble\u201D \u2018single\u2019 don\u2019t \u00A9 \u2122 \u00AE \u00B1 \u2026 ??? !!! , \u2013 \u2014 " +
                "(c) \"x\"",
            plainText(inlines),
        )
        assertEquals("(c) \"x\"", (inlines.last() as MarkdownInlineNode.Code).content)
    }

    @Test
    fun `maps soft breaks according to the breaks option`() {
        val soft = MarkdownDocumentParser.parse("a\nb\n").single() as MarkdownBlockNode.Paragraph
        assertTrue(soft.inlines[1] is MarkdownInlineNode.SoftBreak)
        assertEquals("a b", plainText(soft.inlines))

        val hard = MarkdownDocumentParser.parse("a\nb\n", MarkdownOptions(breaks = true))
            .single() as MarkdownBlockNode.Paragraph
        assertTrue(hard.inlines[1] is MarkdownInlineNode.HardBreak)
        assertTrue(hard.inlines.none { it is MarkdownInlineNode.SoftBreak })
        assertEquals("a\nb", plainText(hard.inlines))
    }

    @Test
    fun `parses all seven html block sequences`() {
        val blocks = MarkdownDocumentParser.parse(
            """
            <script>

            x
            </script>

            <!-- comment

            continues -->

            <?php
            x ?>

            <!DOCTYPE html>

            <![CDATA[
            x
            ]]>

            <div>
            block
            </div>

            <custom>
            inline
            </custom>
            """.trimIndent(),
        )
        val html = blocks.filterIsInstance<MarkdownBlockNode.HtmlBlock>()

        assertEquals(7, html.size)
        assertTrue(html[0].content.contains("x\n</script>"))
        assertTrue(html[1].content.contains("continues -->"))
        assertTrue(html[2].content.contains("x ?>"))
        assertTrue(html[3].content.contains("<!DOCTYPE html>"))
        assertTrue(html[4].content.contains("x\n]]>"))
        assertTrue(html[5].content.contains("block\n</div>"))
        assertTrue(html[6].content.contains("inline\n</custom>"))

        val closingOnly = MarkdownDocumentParser.parse("</custom>\n")
        assertEquals(1, closingOnly.filterIsInstance<MarkdownBlockNode.HtmlBlock>().size)
    }

    @Test
    fun `resolves multiline and duplicate references and rejects garbage`() {
        val multiline = MarkdownDocumentParser.parse(
            """
            [foo
             bar]: <https://example.com/a b> 'Title'

            [foo bar]
            """.trimIndent(),
        ).single() as MarkdownBlockNode.Paragraph
        val link = multiline.inlines.single() as MarkdownInlineNode.Link
        assertEquals("https://example.com/a%20b", link.destination)
        assertEquals("Title", link.title)

        val duplicate = MarkdownDocumentParser.parse(
            "[a]: https://one.test\n[a]: https://two.test\n\n[a]\n",
        ).single() as MarkdownBlockNode.Paragraph
        assertEquals("https://one.test", (duplicate.inlines.single() as MarkdownInlineNode.Link).destination)

        val garbage = MarkdownDocumentParser.parse(
            "[baz]: https://example.com \"title\" garbage\n\n[baz]\n",
        )
        assertTrue((garbage.last() as MarkdownBlockNode.Paragraph).inlines.none { it is MarkdownInlineNode.Link })
    }

    @Test
    fun `parses tables directly after paragraphs and completes missing cells`() {
        val blocks = MarkdownDocumentParser.parse(
            """
            paragraph
            | a | b |
            |---|---|
            | 1 |
            | 1 | 2 | 3 |
            """.trimIndent(),
        )
        assertEquals("paragraph", plainText((blocks[0] as MarkdownBlockNode.Paragraph).inlines))

        val table = blocks[1] as MarkdownBlockNode.Table
        assertEquals(2, table.rows.size)
        assertEquals(listOf("1", ""), table.rows[0].map(::plainText))
        assertEquals(listOf("1", "2"), table.rows[1].map(::plainText))
    }

    @Test
    fun `honors list interruption rules and setext headings`() {
        val interrupted = MarkdownDocumentParser.parse("foo\n2. bar\n").single() as MarkdownBlockNode.Paragraph
        assertEquals("foo 2. bar", plainText(interrupted.inlines))

        val ordered = MarkdownDocumentParser.parse("foo\n1. bar\n")
        assertEquals(2, ordered.size)
        assertEquals(1, (ordered[1] as MarkdownBlockNode.OrderedList).start)

        val setext = MarkdownDocumentParser.parse("foo\nbar\n===\n").single() as MarkdownBlockNode.Heading
        assertEquals(1, setext.level)
        assertEquals("foo bar", plainText(setext.inlines))
    }

    @Test
    fun `uses the full fence length and allows backticks in tilde info`() {
        val blocks = MarkdownDocumentParser.parse(
            """
            ````
            a
            ```
            b
            `````

            ~~~ kotlin `inline`
            code
            ~~~
            """.trimIndent(),
        )
        val longFence = blocks[0] as MarkdownBlockNode.CodeBlock
        assertEquals("a\n```\nb\n", longFence.content)
        assertEquals(true, longFence.fenced)

        val tildeFence = blocks[1] as MarkdownBlockNode.CodeBlock
        assertEquals(" kotlin `inline`", tildeFence.info)
        assertEquals("code\n", tildeFence.content)
    }

    @Test
    fun `keeps content from unclosed and mismatched inline html`() {
        val unclosed = MarkdownDocumentParser.parse("<b>bold <a href=\"x\">link\n")
            .single() as MarkdownBlockNode.Paragraph
        assertTrue(unclosed.inlines[0] is MarkdownInlineNode.Strong)
        assertEquals("bold link", plainText(unclosed.inlines))

        val quotedAngle = MarkdownDocumentParser.parse("<a title=\"a > b\">x</a>\n")
            .single() as MarkdownBlockNode.Paragraph
        val link = quotedAngle.inlines.single() as MarkdownInlineNode.Link
        assertEquals("a > b", link.title)
        assertEquals("x", plainText(link.children))

        val mismatched = MarkdownDocumentParser.parse("<b>bold</i> after\n")
            .single() as MarkdownBlockNode.Paragraph
        assertEquals("bold after", plainText(mismatched.inlines))
    }

    @Test
    fun `does not linkify code or link labels`() {
        val inlines = MarkdownDocumentParser.parse(
            "[`https://inside.test`](https://target.test) and `https://code.test`\n",
        ).single().let { (it as MarkdownBlockNode.Paragraph).inlines }
        val links = flattenInlines(inlines).filterIsInstance<MarkdownInlineNode.Link>()

        assertEquals(listOf("https://target.test"), links.map { it.destination })
        assertEquals(
            listOf("https://inside.test", "https://code.test"),
            flattenInlines(inlines).filterIsInstance<MarkdownInlineNode.Code>().map { it.content },
        )
    }

    @Test
    fun `matches linkify tlds ports and trailing punctuation`() {
        val text = "foo.kt foo.dev foo.com www.foo.dev www.foo.com user@host a@b.com foo.com:8080 and www.foo.com."
        val inlines = MarkdownDocumentParser.parse("$text\n")
            .single().let { (it as MarkdownBlockNode.Paragraph).inlines }
        val links = flattenInlines(inlines).filterIsInstance<MarkdownInlineNode.Link>()

        assertEquals(
            listOf(
                "http://foo.com",
                "http://www.foo.com",
                "mailto:a@b.com",
                "http://foo.com:8080",
                "http://www.foo.com",
            ),
            links.map { it.destination },
        )
        assertEquals(text, plainText(inlines))
    }

    @Test
    fun `does not linkify bare file names while explicit urls and file links remain`() {
        val fileNames = "已删除 verify-concurrent-d.md。README.MD foo.sh foo.py foo.rs archive.zip foo.md:12 foo.md#L12"
        val fileNameInlines = MarkdownDocumentParser.parse("$fileNames\n")
            .single().let { (it as MarkdownBlockNode.Paragraph).inlines }

        assertTrue(flattenInlines(fileNameInlines).none { it is MarkdownInlineNode.Link })
        assertEquals(fileNames, plainText(fileNameInlines))

        val urls = "https://example.md http://foo.sh www.example.md example.com example.org foo.io"
        val urlInlines = MarkdownDocumentParser.parse("$urls\n")
            .single().let { (it as MarkdownBlockNode.Paragraph).inlines }
        assertEquals(
            listOf(
                "https://example.md",
                "http://foo.sh",
                "http://www.example.md",
                "http://example.com",
                "http://example.org",
                "http://foo.io",
            ),
            flattenInlines(urlInlines).filterIsInstance<MarkdownInlineNode.Link>().map { it.destination },
        )

        val explicitFile = MarkdownDocumentParser.parse("[verify-concurrent-d.md](verify-concurrent-d.md)\n")
            .single().let { (it as MarkdownBlockNode.Paragraph).inlines }
        assertEquals(
            "verify-concurrent-d.md",
            flattenInlines(explicitFile).filterIsInstance<MarkdownInlineNode.Link>().single().destination,
        )
    }

    @Test
    fun `survives deep nesting and incomplete input`() {
        val blocks = MarkdownDocumentParser.parse(
            "> ".repeat(150) + "nested\n\n" + "[".repeat(150) + "x\n",
            MarkdownOptions(maxNesting = 10),
        )
        assertTrue(blocks.isNotEmpty())
        assertNotNull(MarkdownDocumentParser.parse("<b>still streaming\n").firstOrNull())
    }

    private fun flattenInlines(nodes: List<MarkdownInlineNode>): List<MarkdownInlineNode> = nodes.flatMap { node ->
        when (node) {
            is MarkdownInlineNode.Emphasis -> listOf(node) + flattenInlines(node.children)
            is MarkdownInlineNode.Strong -> listOf(node) + flattenInlines(node.children)
            is MarkdownInlineNode.Strikethrough -> listOf(node) + flattenInlines(node.children)
            is MarkdownInlineNode.Link -> listOf(node) + flattenInlines(node.children)
            is MarkdownInlineNode.Image -> listOf(node) + flattenInlines(node.alt)
            else -> listOf(node)
        }
    }
}
