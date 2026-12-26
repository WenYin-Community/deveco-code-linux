package org.deveco.code.session.ui.selection

import org.deveco.code.session.model.command.CommandChoice
import org.deveco.code.session.model.command.CommandKind
import org.deveco.code.session.model.conversation.AssistantContentState
import org.deveco.code.session.model.prompt.PromptPart
import org.deveco.code.session.ui.markdown.MarkdownBlockNode
import org.deveco.code.session.ui.markdown.MarkdownDocumentParser
import org.deveco.code.session.ui.markdown.MarkdownSelectionKeys
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectionModelTest {
    @Test
    fun `selection block factories preserve defaults and atomic endpoints normalize to whole block`() {
        val text = SelectionBlock.text(key = "m:text", messageId = "m", text = "hello")
        assertEquals(listOf("m:text", "m", SelectionBlockKind.TEXT, "hello", SelectionJoin.BLOCK, null, null, 5, 3..5, true), listOf(text.key, text.messageId, text.kind, text.text, text.join, text.tableCell, text.inlineGroup, text.textMap.renderedLength, text.textMap.copyRangeForRenderedRange(3, 5), text.textMap.atoms.isEmpty()))
        val atom = SelectionBlock.atom("m:atom", "m", "IMG")
        val code = SelectionBlock.code("m:code", "m", "val x = 1")
        assertEquals(listOf(SelectionBlockKind.ATOM, SelectionJoin.BLOCK, null, null, 3, 0..3, SelectionBlockKind.CODE, SelectionJoin.BLOCK, null, null, 9, 0..9), listOf(atom.kind, atom.join, atom.tableCell, atom.inlineGroup, atom.textMap.renderedLength, atom.textMap.copyRangeForRenderedRange(0, 3), code.kind, code.join, code.tableCell, code.inlineGroup, code.textMap.renderedLength, code.textMap.copyRangeForRenderedRange(0, 9)))
        val doc = documentOf(agentItem("a1", "![alt](/repo/pic.png)\n\nnext"), options = SelectionBuildOptions(imageText = { _, _ -> "IMG" }))
        val range = doc.normalizeRange(SelectionEndpoint("a1", "a1:md:0", 99, atomic = true), doc.endpoint("a1:md:1", 2))!!
        assertEquals(listOf(0, true, 0, 3, "IMG\n\nne"), listOf(range.anchor.offset, range.anchor.atomic, doc.selectedFragments(range).first().start, doc.selectedFragments(range).first().end, doc.serializeSelection(range)))
    }
    @Test
    fun `user image attachment chip copies name after image text provider updates`() {
        val imageTexts = mutableMapOf<String, String>()
        val options = SelectionBuildOptions(imageText = { key, _ -> imageTexts[key].orEmpty() })
        val item = userItem("u1", "hello", attachments = listOf(PromptPart.Image("/repo/pic.png", "pic.png", "image/png")))
        val initial = documentOf(item, options = options)
        assertEquals("", initial.block("u1:user:attach:0")!!.text)
        imageTexts["u1:user:attach:0"] = "pic.png"
        val updated = documentOf(item, options = options)
        val chip = updated.block("u1:user:attach:0")!!
        assertEquals(listOf("pic.png", SelectionBlockKind.ATOM), listOf(chip.text, chip.kind))
        val chipRange = updated.normalizeRange(updated.endpoint("u1:user:attach:0", 0), updated.endpoint("u1:user:attach:0", 0))!!
        val clipboard = FakeClipboard()
        assertEquals(CopyResult.Copied, copySelectionToClipboard(updated, chipRange, clipboard = clipboard))
        assertEquals(listOf("pic.png"), clipboard.writes)
        val crossRange = updated.normalizeRange(updated.endpoint("u1:user:attach:0", 0), updated.endpoint("u1:user:body", 5))!!
        assertEquals("pic.png\nhello", updated.serializeSelection(crossRange))
    }
    @Test
    fun `trimEnd text map keeps painted length and clamps trailing whitespace to copy end`() {
        val raw = "alpha  \n\n"
        val trimmed = "alpha"
        val map = trimEndTextMap(raw)
        assertEquals(raw.length, map.renderedLength)
        assertEquals(trimmed.length, map.copyOffsetForRenderedOffset(raw.length))
        assertEquals(trimmed.length, map.copyOffsetForRenderedOffset(trimmed.length))
        assertEquals(0..trimmed.length, map.copyRangeForRenderedRange(0, raw.length))
        assertEquals(trimmed.length..trimmed.length, map.copyRangeForRenderedRange(trimmed.length, raw.length))
        assertEquals(0..trimmed.length, map.renderedRangeForCopyRange(0, trimmed.length))
        assertEquals(2..4, map.renderedRangeForCopyRange(2, 4))
        assertNull(map.renderedRangeForCopyRange(0, 0))
        assertTrue(map.atoms.isEmpty())
        val identity = trimEndTextMap(trimmed)
        assertEquals(trimmed.length, identity.renderedLength)
        assertEquals(3..4, identity.copyRangeForRenderedRange(3, 4))
        val whitespace = trimEndTextMap("  \n", "")
        assertEquals(3, whitespace.renderedLength)
        assertEquals(0..0, whitespace.copyRangeForRenderedRange(0, 3))
        assertEquals(0, whitespace.copyOffsetForRenderedOffset(3))
        assertNull(whitespace.renderedRangeForCopyRange(0, 0))
        val empty = trimEndTextMap("")
        assertEquals(listOf(0, 0, true), listOf(empty.renderedLength, empty.copyOffsetForRenderedOffset(0), empty.atoms.isEmpty()))
    }
    @Test
    fun `user chips join with spaces and body follows on a new line`() {
        val attachments = listOf(PromptPart.Resource.Text(uri = "file:///repo/notes.txt", text = "content", name = "notes.txt"), PromptPart.Image("/repo/pic.png", "pic.png", "image/png"))
        val options = SelectionBuildOptions(commands = listOf(CommandChoice("explore", "", CommandKind.COMMAND)), imageText = { key, _ -> if (key == "u1:user:attach:1") "pic.png" else "" })
        val doc = documentOf(userItem("u1", "/explore 看下", attachments, listOf("src/Main.kt" to 3..5)), options = options)
        assertEquals(listOf("u1:user:attach:1", "u1:user:attach:0", "u1:user:file:0", "u1:user:command", "u1:user:body"), doc.blocks.map { it.key })
        assertTrue(doc.blocks.filter { it.kind == SelectionBlockKind.ATOM }.all { it.inlineGroup == "u1:chips" })
        assertEquals(listOf("Main.kt 3-5", "explore", "看下", "pic.png notes.txt Main.kt 3-5 explore\n看下"), listOf(doc.block("u1:user:file:0")!!.text, doc.block("u1:user:command")!!.text, doc.block("u1:user:body")!!.text, doc.copyAll()))
    }
    @Test
    fun `user command chip body separate and internal user visibility`() {
        val options = SelectionBuildOptions(commands = listOf(CommandChoice("explore", "", CommandKind.COMMAND), CommandChoice("review", "", CommandKind.COMMAND), CommandChoice("custom-subtask", "", CommandKind.COMMAND)))
        val doc = documentOf(userItem("u2", "/explore 检查构建"), options = options)
        assertEquals(listOf("u2:user:command", "u2:user:body", "explore", "检查构建", "explore\n检查构建"), doc.blocks.map { it.key } + doc.blocks.map { it.text } + doc.copyAll())
        assertTrue(documentOf(userItem("u1", "server injection", internalOnly = true), options = options).blocks.isEmpty() && documentOf(userItem("u3", "/custom-subtask 做任务", internalOnly = true), options = options).blocks.isEmpty())
        val visibleBuiltin = documentOf(userItem("u2", "/review 审查", internalOnly = true), options = options)
        assertEquals(listOf("u2:user:command", "u2:user:body", "review\n审查"), visibleBuiltin.blocks.map { it.key } + visibleBuiltin.copyAll())
        val visibleCustom = documentOf(userItem("u4", "/custom-subtask 做任务", internalOnly = true), options = options.copy(subtaskCommandNames = setOf("custom-subtask")))
        assertEquals("custom-subtask\n做任务", visibleCustom.copyAll())
    }
    @Test
    fun `markdown inline styles copy plain text while inline and failed math keep raw source`() {
        val markdown = "# Title\n\nA **bold** *em* ~~del~~ ==hi== `code` [site](https://example.com) \$x+1\$"
        val doc = documentOf(agentItem("a1", markdown))
        assertEquals(listOf("a1:md:0", "a1:md:1"), doc.blocks.map { it.key })
        val paragraph = doc.block("a1:md:1")!!
        val mathStart = paragraph.text.indexOf("x+1")
        assertEquals(listOf("Title", "A bold em del hi code site x+1", "Title\n\nA bold em del hi code site x+1"), listOf(doc.block("a1:md:0")!!.text, paragraph.text, doc.copyAll()))
        assertTrue(paragraph.textMap.atoms.any { it.kind == InlineAtomKind.INLINE_MATH && it.copyStart == mathStart && it.copyEnd == mathStart + 3 })
        assertEquals(paragraph.text.length - 2, paragraph.textMap.renderedLength)
        assertEquals(paragraph.text.length, paragraph.textMap.copyOffsetForRenderedOffset(paragraph.textMap.renderedLength))
        val failed = documentOf(agentItem("a1", "Before \$bad\$ after"), options = SelectionBuildOptions(inlineMathFailed = { it == "bad" }))
        val failedBlock = failed.block("a1:md:0")!!
        assertTrue(failedBlock.textMap.atoms.isEmpty() && failedBlock.text == "Before \$bad\$ after" && failed.copyAll() == "Before \$bad\$ after" && failedBlock.textMap.renderedLength == failedBlock.text.length)
    }
    @Test
    fun `local file markdown chip is atomic while remote link and inline code stay character precise`() {
        val doc = documentOf(agentItem("a1", "see [Main.kt](/repo/src/Main.kt) and [site](https://example.com) and `code`"))
        val block = doc.block("a1:md:0")!!
        val atom = block.textMap.atoms.single()
        assertEquals(listOf(InlineAtomKind.OBJECT_CHIP, "Main.kt", "Main.kt"), listOf(atom.kind, block.text.substring(atom.copyStart, atom.copyEnd), doc.copyRange("a1:md:0", atom.copyStart + 2, "a1:md:0", atom.copyStart + 4)))
        val siteStart = block.text.indexOf("site")
        val codeStart = block.text.indexOf("code")
        assertEquals(listOf("te", "de", "Main.kt and site and code"), listOf(doc.copyRange("a1:md:0", siteStart + 2, "a1:md:0", siteStart + 4), doc.copyRange("a1:md:0", codeStart + 2, "a1:md:0", codeStart + 4), doc.copyRange("a1:md:0", atom.copyStart + 1, "a1:md:0", codeStart + 4)))
    }
    @Test
    fun `bullet ordered task and nested lists keep markers and joins`() {
        val bullets = documentOf(agentItem("a1", "- one\n- two"))
        assertEquals(listOf("•", "one", "•", "two", "• one\n• two"), bullets.blocks.map { it.text } + bullets.copyAll())
        val ordered = documentOf(agentItem("a1", "3. three\n4. four"))
        val tasks = documentOf(agentItem("a1", "- [x] done\n- [ ] todo"))
        val nested = documentOf(agentItem("a1", "- parent\n  - child\n- sibling"))
        val separated = documentOf(agentItem("a1", "before\n\n- a\n- b\n\nafter"))
        assertEquals(listOf("3. three\n4. four", "☑ done\n☐ todo", "• parent\n  ◦ child\n• sibling", "before\n\n• a\n• b\n\nafter"), listOf(ordered, tasks, nested, separated).map { it.copyAll() })
        assertEquals(listOf(listOf("•", "parent", "  ◦", "child", "•", "sibling"), listOf("3.", "three", "4.", "four"), listOf("☑", "done", "☐", "todo")), listOf(nested.blocks.map { it.text }, ordered.blocks.map { it.text }, tasks.blocks.map { it.text }))
    }
    @Test
    fun `nested list markers map one rendered glyph to indented copy marker for selection copy and highlight`() {
        val doc = documentOf(agentItem("a1", "- parent\n  - child\n- [ ] todo\n  - [x] nested"))
        assertEquals("• parent\n  ◦ child\n☐ todo\n  ☑ nested", doc.copyAll())
        val nestedBullet = doc.blocks.first { it.text == "  ◦" }
        val nestedTask = doc.blocks.first { it.text == "  ☑" }
        listOf(nestedBullet, nestedTask).forEach { marker ->
            assertEquals(1, marker.textMap.renderedLength)
            assertEquals(listOf(0, 3), (0..1).map(marker.textMap::copyOffsetForRenderedOffset))
            assertEquals(0..3, marker.textMap.copyRangeForRenderedRange(0, 1))
            assertEquals(0..1, marker.textMap.renderedRangeForCopyRange(0, 3))
            assertEquals(0..1, marker.textMap.renderedRangeForCopyRange(1, 2))
            assertEquals(listOf(HighlightSpan(0, 1, false)), mapHighlightSpans(listOf(0..3), marker.textMap, 1))
        }
        assertEquals(
            listOf("  ◦", "  ☑"),
            listOf(
                doc.copyRange(nestedBullet.key, 0, nestedBullet.key, 3),
                doc.copyRange(nestedTask.key, 0, nestedTask.key, 3),
            ),
        )
        val topBullet = doc.blocks.first { it.text == "•" }
        val topTask = doc.blocks.first { it.text == "☐" }
        listOf(topBullet, topTask).forEach { marker ->
            assertEquals(1, marker.textMap.renderedLength)
            assertEquals(listOf(0, 1), (0..1).map(marker.textMap::copyOffsetForRenderedOffset))
            assertEquals(0..1, marker.textMap.copyRangeForRenderedRange(0, 1))
        }
    }
    @Test
    fun `blockquote alert definition footnotes html and thematic break rules`() {
        assertEquals("one\n\ntwo", documentOf(agentItem("a1", "> one\n>\n> two")).copyAll())
        val alert = documentOf(agentItem("a1", "> [!NOTE]\n> body"))
        assertEquals(listOf("i Note", "body", "i Note\n\nbody"), alert.blocks.map { it.text } + alert.copyAll())
        val definitions = documentOf(agentItem("a1", "Term\n: Definition"))
        assertEquals(listOf("Term", "Definition", "Term\n\nDefinition"), definitions.blocks.map { it.text } + definitions.copyAll())
        val footnotes = documentOf(agentItem("a1", "Text[^1]\n\n[^1]: Note content"))
        assertEquals(listOf("Text1", "1.", "Note content", "Text1\n\n1. Note content"), listOf(footnotes.blocks.first().text, footnotes.blocks.first { it.text == "1." }.text, footnotes.blocks.last().text, footnotes.copyAll()))
        val html = documentOf(agentItem("a1", "<div>Hello <b>world</b></div>"))
        assertEquals(listOf(listOf("Hello world"), "Hello world"), listOf(html.blocks.map { it.text }, html.copyAll()))
        val breakDoc = documentOf(agentItem("a1", "a\n\n---\n\nb"))
        assertEquals(listOf("a", "b", SelectionJoin.BLOCK, "a\n\nb"), breakDoc.blocks.map { it.text } + breakDoc.blocks[1].join + breakDoc.copyAll())
    }
    @Test
    fun `tables form TSV with header rows preserved empty cells and blank lines around`() {
        val markdown = """
            before

            | A | B | C |
            | --- | --- | --- |
            | 1 |  | 3 |
            | 4 | 5 | 6 |

            after
        """.trimIndent()
        val doc = documentOf(agentItem("m1", markdown))
        assertEquals(TableCellPos("m1:md:table:1", 0, 0), doc.block("m1:md:table:1:0:0")!!.tableCell)
        assertEquals(
            listOf("A\tB\tC\n1\t\t3\n4\t5\t6", "1\t\t3", "1\t\t3\n4\t5", "before\n\nA\tB\tC\n1\t\t3\n4\t5\t6\n\nafter"),
            listOf(doc.copyRange("m1:md:table:1:0:0", 0, "m1:md:table:1:2:2", 1), doc.copyRange("m1:md:table:1:1:0", 0, "m1:md:table:1:1:2", 1), doc.copyRange("m1:md:table:1:1:0", 0, "m1:md:table:1:2:1", 1), doc.copyAll()),
        )
        val emptyDoc = documentOf(agentItem("m2", "| A |  |\n| --- | --- |\n| 1 |  |"))
        val emptyCells = emptyDoc.blocks.filter { it.tableCell != null && it.text.isEmpty() }
        assertEquals(listOf(2, true), listOf(emptyCells.size, emptyCells.all { it.textMap.renderedLength == 0 }))
        val emptyRow = emptyDoc.normalizeRange(emptyDoc.endpoint("m2:md:table:0:0:0", 0), emptyDoc.endpoint("m2:md:table:0:0:1", 0))!!
        assertEquals(listOf(listOf(0 to "A", 0 to ""), "A\t"), listOf(emptyDoc.selectedFragments(emptyRow).map { it.start to it.block.text }, emptyDoc.serializeSelection(emptyRow)))
    }
    @Test
    fun `details summary visible collapsed children expanded and empty summary defaults`() {
        val markdown = "<details>\n<summary>Visible summary</summary>\n\nhidden body\n</details>"
        val parsed = MarkdownDocumentParser.parse(markdown)
        val details = parsed.single() as MarkdownBlockNode.Details
        val detailsKey = MarkdownSelectionKeys(parsed, "a1", "a1").detailsKeyOf(details)
        val collapsed = documentOf(agentItem("a1", markdown))
        assertEquals(listOf("Visible summary", "Visible summary", "sum"), listOf(collapsed.blocks.single().text, collapsed.copyAll(), collapsed.copyRange("a1:md:0", 8, "a1:md:0", 11)))
        val expanded = documentOf(agentItem("a1", markdown), options = SelectionBuildOptions(detailsExpanded = mapOf(detailsKey to true)))
        assertTrue(expanded.blocks[1].key.startsWith("a1:md:0."))
        assertEquals(listOf("Visible summary", "hidden body", "Visible summary\n\nhidden body"), expanded.blocks.map { it.text } + expanded.copyAll())
        assertEquals("Open\n\ninside", documentOf(agentItem("a1", "<details open>\n<summary>Open</summary>\n\ninside\n</details>")).copyAll())
        assertEquals(listOf("Details"), documentOf(agentItem("a1", "<details>\n\nbody\n</details>")).blocks.map { it.text })
    }
    @Test
    fun `standalone images atomic provider text inline fallback and empty loaded images drop separators`() {
        val markdown = "![alt](/repo/pic.png)"
        val loaded = documentOf(agentItem("a1", markdown))
        val loadedBlock = loaded.block("a1:md:0")!!
        assertEquals("", loaded.serializeSelection(loaded.normalizeRange(loaded.endpoint("a1:md:0", 0), loaded.endpoint("a1:md:0", 0))!!))
        assertEquals(listOf("loading image", "/repo/pic.png"), listOf(documentOf(agentItem("a1", markdown), options = SelectionBuildOptions(imageText = { _, _ -> "loading image" })).copyAll(), documentOf(agentItem("a1", markdown), options = SelectionBuildOptions(imageText = { _, image -> image.source })).copyAll()))
        val inline = documentOf(agentItem("a1", "see ![alt](/repo/pic.png) end")).block("a1:md:0")!!
        assertEquals(listOf(SelectionBlockKind.ATOM, "", SelectionJoin.BLOCK, SelectionBlockKind.TEXT, "see alt end", true), listOf(loadedBlock.kind, loadedBlock.text, loadedBlock.join, inline.kind, inline.text, inline.textMap.atoms.isEmpty()))
        val imageAndBody = documentOf(userItem("u1", "hello", attachments = listOf(PromptPart.Image("/repo/pic.png", "pic.png", "image/png"))))
        assertEquals(listOf("hello", "paragraph", "before\n\nafter"), listOf(imageAndBody.copyAll(), documentOf(agentItem("a1", "![alt](/repo/pic.png)\n\nparagraph")).copyAll(), documentOf(agentItem("a1", "before\n\n![alt](/repo/pic.png)\n\nafter")).copyAll()))
    }
    @Test
    fun `block formulas copy raw latex or failure source`() {
        val markdown = "\$\$\nx^2\n\$\$\n\ninline \$a+b\$"
        val blocks = MarkdownDocumentParser.parse(markdown)
        val mathContent = (blocks.first() as MarkdownBlockNode.MathBlock).content
        val doc = documentOf(agentItem("a1", markdown))
        assertEquals(listOf("intro\n\nx^2", "E = mc^2\n\nafter"), listOf(documentOf(agentItem("a1", "intro\n\n\$\$\nx^2\n\$\$")).copyAll(), documentOf(agentItem("a1", "\$\$E = mc^2\$\$\n\nafter")).copyAll()))
        val failed = documentOf(agentItem("a1", markdown), options = SelectionBuildOptions(blockMathFailed = { _, content -> content == mathContent }))
        val failedSingle = documentOf(agentItem("a1", "\$\$E = mc^2\$\$"), options = SelectionBuildOptions(blockMathFailed = { _, content -> content == "E = mc^2\n" }))
        assertEquals(listOf("\$\$x^2\$\$", "\$\$E = mc^2\$\$"), listOf(failed.blocks.first().text, failedSingle.copyAll()))
    }
    @Test
    fun `code block trims trailing whitespace and code contributions replace substring`() {
        val doc = documentOf(agentItem("a1", "```kotlin title=Main.kt\n  val x = 1  \n\n  val y = 2   \n\n\n```"))
        val code = doc.block("a1:md:0")!!
        assertEquals(listOf(SelectionBlockKind.CODE, "  val x = 1  \n\n  val y = 2", "  val x = 1  \n\n  val y = 2", "val x", "  val x = 1  \n\n  val y = 2"), listOf(code.kind, code.text, doc.copyAll(), doc.copyRange("a1:md:0", 2, "a1:md:0", 7), doc.copyRange("a1:md:0", 0, "a1:md:0", code.text.length)))
        val contributed = documentOf(agentItem("a1", "```\n0123456789\n```\n\nafter"))
        val range = contributed.normalizeRange(contributed.endpoint("a1:md:0", 0), contributed.endpoint("a1:md:1", 5))!!
        val contributions = mapOf("a1:md:0" to listOf(2..5, 7..10))
        assertEquals("234789\n\nafter", contributed.serializeSelection(range, contributions))
        val fragments = contributed.selectedFragments(range, contributions).filter { it.block.key == "a1:md:0" }
        assertEquals(listOf(2, 7, 5, 10), fragments.map { it.start } + fragments.map { it.end })
    }
    @Test
    fun `cross message selection normalizes crlf orders reversed rejects unknown and streaming keys stay stable`() {
        val doc = documentOf(userItem("u1", "Hello\r\nworld\r!"), agentItem("a1", "# Title\n\nBody"), userItem("u2", "Next"))
        assertEquals("Hello\nworld\n!\n\nTitle\n\nBody\n\nNex", doc.copyRange("u1:user:body", 0, "u2:user:body", 3))
        assertEquals("llo wo", documentOf(agentItem("a1", "hello world")).copyRange("a1:md:0", 2, "a1:md:0", 8))
        val imageOnly = documentOf(userItem("u1", "", attachments = listOf(PromptPart.Image("/repo/pic.png", "pic.png", "image/png"))))
        assertEquals("", imageOnly.copyAll())
        val crlf = documentOf(agentItem("a1", "```\r\nx\r\ny\r\n```"))
        assertEquals("x\ny", crlf.block("a1:md:0")!!.text)
        val split = SelectionDocument(listOf(block("m:code", "a\r\nb", kind = SelectionBlockKind.CODE)))
        assertEquals("a\nb", split.serializeSelection(split.normalizeRange(SelectionEndpoint("m", "m:code", 0), SelectionEndpoint("m", "m:code", 4))!!, mapOf("m:code" to listOf(0..2, 2..4))))
        val ordered = doc.normalizeRange(doc.endpoint("a1:md:1", 2), doc.endpoint("a1:md:0", 4))!!
        assertEquals(listOf("a1:md:0", 4, "a1:md:1"), listOf(ordered.anchor.blockKey, ordered.anchor.offset, ordered.focus.blockKey))
        assertNull(doc.normalizeRange(SelectionEndpoint("a1", "missing", 0), doc.endpoint("a1:md:0", 4)))
        assertNull(doc.normalizeRange(SelectionEndpoint("other", "a1:md:0", 0), doc.endpoint("a1:md:0", 4)))
        val streaming = documentOf(agentItem("a1", "line1\nline2", AssistantContentState.Streaming))
        val completed = documentOf(agentItem("a1", "line1\nline2", AssistantContentState.Completed))
        assertEquals(listOf("line1\nline2", "line1 line2", streaming.block("a1:md:0")!!.key), listOf(streaming.block("a1:md:0")!!.text, completed.block("a1:md:0")!!.text, completed.block("a1:md:0")!!.key))
        val before = documentOf(agentItem("a1", "# Head\n\nFirst"))
        val after = documentOf(agentItem("a1", "# Head\n\nFirst\n\nSecond"))
        assertEquals(listOf(listOf("a1:md:0", "a1:md:1"), listOf("a1:md:0", "a1:md:1", "a1:md:2")), listOf(before.blocks.map { it.key }, after.blocks.map { it.key }))
        assertEquals(listOf(before.block("a1:md:0")!!.text, before.block("a1:md:1")!!.text), listOf(after.block("a1:md:0")!!.text, after.block("a1:md:1")!!.text))
    }
    @Test
    fun `row fallback expands full containing rows only without contribution key`() {
        val b = rowBlock("r", "aa\nbb\ncc")
        val doc = SelectionDocument(listOf(b))
        fun range(from: Int, to: Int) = doc.normalizeRange(doc.endpoint("r", from), doc.endpoint("r", to))!!
        fun fragments(from: Int, to: Int, contributions: Map<String, List<IntRange>> = emptyMap()) = doc.selectedFragments(range(from, to), contributions)
        fun copy(from: Int, to: Int, contributions: Map<String, List<IntRange>> = emptyMap()) = doc.serializeSelection(range(from, to), contributions)

        assertEquals(listOf(SelectionGranularity.CHARACTER, SelectionGranularity.CHARACTER, SelectionGranularity.CHARACTER, 3..5), listOf(SelectionBlock.text("t", "m", "x").granularity, SelectionBlock.atom("a", "m", "x").granularity, SelectionBlock.code("c", "m", "x").granularity, rowExpandedRange("aa\nbb\ncc", 4, 5)))
        assertEquals(listOf("bb", listOf(3 to 5), "bb\ncc", "bb\ncc", listOf(3 to 8)), listOf(copy(4, 5), fragments(4, 5).map { it.start to it.end }, copy(4, 7), copy(7, 4), fragments(7, 4).map { it.start to it.end }))
        val emptyContributions = mapOf("r" to emptyList<IntRange>())
        assertTrue(fragments(4, 5, emptyContributions).isEmpty() && copy(4, 5, emptyContributions).isEmpty())
        val authoritative = mapOf("r" to listOf(4..5))
        assertEquals(listOf(listOf(4 to 5), "b", listOf(4 to 5)), listOf(fragments(4, 5, authoritative).map { it.start to it.end }, copy(4, 5, authoritative), fragments(4, 7, authoritative).map { it.start to it.end }))
        assertEquals(listOf(0..2, 0..2), listOf(rowExpandedRange("aa\n", 0, 3), rowExpandedRange("aa\n", 2, 3)))
        assertEquals(listOf(null, null, null, null), listOf(rowExpandedRange("\n", 0, 1), rowExpandedRange("aa\nbb\ncc", 5, 5), rowExpandedRange("aa\nbb\ncc", 5, 2), rowExpandedRange("aa\n\nbb", 3, 3)))
        val crlf = SelectionDocument(listOf(rowBlock("c", "aa\r\nbb\r\n")))
        fun crlfCopy(from: Int, to: Int) = crlf.serializeSelection(crlf.normalizeRange(crlf.endpoint("c", from), crlf.endpoint("c", to))!!)
        val crlfFragments = crlf.selectedFragments(crlf.normalizeRange(crlf.endpoint("c", 1), crlf.endpoint("c", 5))!!).map { it.start..it.end }
        assertEquals(listOf("aa\nbb", "bb", listOf(0..6)), listOf(crlfCopy(1, 5), crlfCopy(5, 6), crlfFragments))
        val blankOnly = SelectionDocument(listOf(rowBlock("blank", "\n")))
        val blankCopy = blankOnly.serializeSelection(blankOnly.normalizeRange(blankOnly.endpoint("blank", 0), blankOnly.endpoint("blank", 1))!!)
        assertEquals(listOf("", "aa\n\nbb", "b"), listOf(blankCopy, SelectionDocument(listOf(rowBlock("blank-row", "aa\n\nbb"))).copyRange("blank-row", 1, "blank-row", 5), SelectionDocument(listOf(block("x", "aa\nbb\ncc"))).copyRange("x", 4, "x", 5)))
    }
    @Test
    fun `snap keeps grapheme clusters whole and cached overload matches pure snap`() {
        assertEquals(listOf(0, 0, 1, 1, 3, 3, 4, 4), listOf(-5 to true, 0 to true, 1 to true, 2 to false, 2 to true, 3 to false, 4 to false, 99 to false).map { (offset, bias) -> snapOffsetToGrapheme("a😀b", offset, bias) })
        assertEquals(listOf(0, 2, 2, 3), listOf(1 to false, 1 to true, 2 to false, 3 to false).map { (offset, bias) -> snapOffsetToGrapheme("e\u0301x", offset, bias) })
        val doubleMark = "a\u0301\u0327b"
        assertEquals(listOf(0, 3, 4), listOf(snapOffsetToGrapheme(doubleMark, 1, true), snapOffsetToGrapheme(doubleMark, 2, false), snapOffsetToGrapheme(doubleMark, 4, false)))
        val heart = "\u2764\uFE0F!"
        assertEquals(listOf(0, 2), listOf(snapOffsetToGrapheme(heart, 1, false), snapOffsetToGrapheme(heart, 1, true)))
        val family = "👨‍👩‍👧‍👦"
        (1 until family.length).forEach { offset ->
            val snapped = snapOffsetToGrapheme(family, offset, offset % 2 == 0)
            assertTrue(snapped == 0 || snapped == family.length)
        }
        val mixed = "x${family}y"
        (2 until 1 + family.length).forEach { offset ->
            val snapped = snapOffsetToGrapheme(mixed, offset, false)
            assertTrue(snapped == 1 || snapped == 1 + family.length)
        }
        val cjk = "你好世界"
        assertEquals((0..cjk.length).toList(), (0..cjk.length).map { snapOffsetToGrapheme(cjk, it, true) })
        val text = "e\u0301x😀👨‍👩‍👧\r\ny"
        val boundaries = graphemeBoundaries(text)
        for (offset in 0..text.length) {
            for (bias in listOf(true, false)) assertEquals(snapOffsetToGrapheme(text, offset, bias), snapOffsetToGrapheme(text, offset, bias, boundaries))
        }
    }
    @Test
    fun `append only keeps offsets and soft break whitespace runs map old offsets to new characters`() {
        val oldDoc = blockDoc(block("m:0", "hello world", messageId = "m"))
        val newDoc = blockDoc(block("m:0", "hello world appended", messageId = "m"))
        val range = oldDoc.normalizeRange(SelectionEndpoint("m", "m:0", 0), SelectionEndpoint("m", "m:0", 5))!!
        val reconciled = reconcileSelection(SelectionSnapshot(oldDoc, range), newDoc)!!
        assertEquals(listOf(0, 5, "hello"), listOf(reconciled.anchor.offset, reconciled.focus.offset, newDoc.serializeSelection(reconciled)))
        val toEnd = oldDoc.normalizeRange(SelectionEndpoint("m", "m:0", 0), SelectionEndpoint("m", "m:0", 11))!!
        val end = reconcileSelection(SelectionSnapshot(oldDoc, toEnd), newDoc)!!
        assertEquals(listOf(11, "hello world", 8), listOf(end.focus.offset, newDoc.serializeSelection(end), reconcileEndpoint(oldDoc, newDoc, SelectionEndpoint("m", "m:0", 8))!!.offset))
        val streaming = documentOf(agentItem("a1", "line1\nline2", AssistantContentState.Streaming))
        val completed = documentOf(agentItem("a1", "line1\nline2", AssistantContentState.Completed))
        val oldBlock = streaming.block("a1:md:0")!!
        val line2Start = oldBlock.text.indexOf("line2")
        val softRange = streaming.normalizeRange(SelectionEndpoint("a1", oldBlock.key, line2Start), SelectionEndpoint("a1", oldBlock.key, oldBlock.text.length))!!
        val soft = reconcileSelection(SelectionSnapshot(streaming, softRange), completed)!!
        assertEquals(listOf("line1\nline2", "line1 line2", line2Start, oldBlock.text.length, "line2"), listOf(oldBlock.text, completed.block("a1:md:0")!!.text, soft.anchor.offset, soft.focus.offset, completed.serializeSelection(soft)))
        val whole = streaming.normalizeRange(SelectionEndpoint("a1", oldBlock.key, 0), SelectionEndpoint("a1", oldBlock.key, oldBlock.text.length))!!
        assertEquals("line1 line2", completed.serializeSelection(reconcileSelection(SelectionSnapshot(streaming, whole), completed)!!))
        val oldLines = blockDoc(block("m:0", "a\nb\nc", messageId = "m"))
        val newLines = blockDoc(block("m:0", "a b c", messageId = "m"))
        val oldRange = oldLines.normalizeRange(SelectionEndpoint("m", "m:0", 2), SelectionEndpoint("m", "m:0", 5))!!
        assertEquals("b c", newLines.serializeSelection(reconcileSelection(SelectionSnapshot(oldLines, oldRange), newLines)!!))
        val runOld = blockDoc(block("m:0", "a\n\nb", messageId = "m"))
        val runNew = blockDoc(block("m:0", "a b", messageId = "m"))
        val runRange = runOld.normalizeRange(SelectionEndpoint("m", "m:0", 3), SelectionEndpoint("m", "m:0", 4))!!
        assertEquals(listOf("b", 2, 3), listOf(runNew.serializeSelection(reconcileSelection(SelectionSnapshot(runOld, runRange), runNew)!!), reconcileEndpoint(runOld, runNew, SelectionEndpoint("m", "m:0", 3))!!.offset, reconcileEndpoint(runOld, runNew, SelectionEndpoint("m", "m:0", 4))!!.offset))
    }
    @Test
    fun `content maps replacement clears unknown or mismatched blocks and deleting truncating shrinks selection`() {
        val oldDoc = blockDoc(block("m:0", "answer", messageId = "m"))
        val prefixed = blockDoc(block("m:0", "Retry: answer", messageId = "m"))
        val range = oldDoc.normalizeRange(SelectionEndpoint("m", "m:0", 0), SelectionEndpoint("m", "m:0", 6))!!
        assertEquals(listOf(10, "answer"), listOf(reconcileEndpoint(oldDoc, prefixed, SelectionEndpoint("m", "m:0", 3))!!.offset, prefixed.serializeSelection(reconcileSelection(SelectionSnapshot(oldDoc, range), prefixed)!!)))
        val replaced = blockDoc(block("m:0", "completely unrelated", messageId = "m"))
        assertNull(reconcileEndpoint(oldDoc, replaced, SelectionEndpoint("m", "m:0", 2)))
        assertNull(reconcileSelection(SelectionSnapshot(oldDoc, range), replaced))
        val oldAssistant = documentOf(agentItem("a1", "first answer"))
        val newAssistant = documentOf(agentItem("a1", "second answer"))
        val oldBlock = oldAssistant.block("a1:md:0")!!
        val assistantRange = oldAssistant.normalizeRange(SelectionEndpoint("a1", oldBlock.key, 0), SelectionEndpoint("a1", oldBlock.key, oldBlock.text.length))!!
        assertNull(reconcileSelection(SelectionSnapshot(oldAssistant, assistantRange), newAssistant))
        val mismatched = blockDoc(block("m:0", "hello", messageId = "other"))
        assertNull(reconcileEndpoint(oldDoc, mismatched, SelectionEndpoint("m", "m:0", 1)))
        assertNull(reconcileEndpoint(oldDoc, SelectionDocument(emptyList()), SelectionEndpoint("m", "m:0", 1)))
        val oldChanged = blockDoc(block("m:0", "stable", messageId = "m"), block("m:1", "original", messageId = "m"))
        val newChanged = blockDoc(block("m:0", "stable", messageId = "m"), block("m:1", "replacement", messageId = "m"))
        val changedRange = oldChanged.normalizeRange(SelectionEndpoint("m", "m:0", 0), SelectionEndpoint("m", "m:1", 8))!!
        assertEquals("stable", newChanged.serializeSelection(reconcileSelection(SelectionSnapshot(oldChanged, changedRange), newChanged)!!))
        val insideReplaced = oldChanged.normalizeRange(SelectionEndpoint("m", "m:1", 0), SelectionEndpoint("m", "m:1", 8))!!
        assertNull(reconcileSelection(SelectionSnapshot(oldChanged, insideReplaced), newChanged))
        val before = documentOf(userItem("u1", "hello"), agentItem("a1", "world"))
        val crossRange = before.normalizeRange(before.endpoint("u1:user:body", 0), before.endpoint("a1:md:0", 5))!!
        val withoutAssistant = documentOf(userItem("u1", "hello"))
        val partialRange = before.normalizeRange(before.endpoint("u1:user:body", 1), before.endpoint("a1:md:0", 3))!!
        val withoutUser = documentOf(agentItem("a1", "world"))
        assertEquals(listOf("hello\n\nworld", "hello", "wor"), listOf(before.serializeSelection(crossRange), withoutAssistant.serializeSelection(reconcileSelection(SelectionSnapshot(before, crossRange), withoutAssistant)!!), withoutUser.serializeSelection(reconcileSelection(SelectionSnapshot(before, partialRange), withoutUser)!!)))
        val deleted = blockDoc(block("m:0", "keep", messageId = "m"), block("m:1", "vanish", messageId = "m"))
        val deletedRange = deleted.normalizeRange(SelectionEndpoint("m", "m:1", 0), SelectionEndpoint("m", "m:1", 6))!!
        val keepOnly = blockDoc(block("m:0", "keep", messageId = "m"))
        assertNull(reconcileSelection(SelectionSnapshot(deleted, deletedRange), keepOnly))
        assertNull(reconcileEndpoint(deleted, keepOnly, SelectionEndpoint("m", "m:1", 2)))
        val longDoc = blockDoc(block("m:0", "hello world", messageId = "m"))
        val truncated = blockDoc(block("m:0", "hello", messageId = "m"))
        val truncRange = longDoc.normalizeRange(SelectionEndpoint("m", "m:0", 0), SelectionEndpoint("m", "m:0", 11))!!
        val clamped = reconcileSelection(SelectionSnapshot(longDoc, truncRange), truncated)!!
        assertEquals(listOf(0, 5, "hello", 5, 3), listOf(clamped.anchor.offset, clamped.focus.offset, truncated.serializeSelection(clamped), reconcileEndpoint(longDoc, truncated, SelectionEndpoint("m", "m:0", 8))!!.offset, reconcileEndpoint(longDoc, truncated, SelectionEndpoint("m", "m:0", 3))!!.offset))
    }
    @Test
    fun `atomic reversed endpoints and card append replacement collapse reconcile in reading order`() {
        val atom = block("m:atom", "IMG", kind = SelectionBlockKind.ATOM, messageId = "m")
        val next = block("m:next", "next", messageId = "m")
        val oldDoc = blockDoc(atom, next)
        val newDoc = blockDoc(atom, next)
        val resolvedAtom = reconcileEndpoint(oldDoc, newDoc, SelectionEndpoint("m", "m:atom", 99, atomic = true))!!
        assertEquals(listOf(0, true, "m", "m:atom"), listOf(resolvedAtom.offset, resolvedAtom.atomic, resolvedAtom.messageId, resolvedAtom.blockKey))
        val stillAtomic = reconcileEndpoint(oldDoc, blockDoc(atom.copy(text = "still an atom"), next), SelectionEndpoint("m", "m:atom", 1, atomic = true))!!
        assertEquals(listOf(0, true), listOf(stillAtomic.offset, stillAtomic.atomic))
        val atomRange = oldDoc.normalizeRange(SelectionEndpoint("m", "m:atom", 0, atomic = true), SelectionEndpoint("m", "m:next", 2))!!
        val reconciled = reconcileSelection(SelectionSnapshot(oldDoc, atomRange), newDoc)!!
        assertEquals(listOf(true, 0, "IMG\n\nne"), listOf(reconciled.anchor.atomic, reconciled.anchor.offset, newDoc.serializeSelection(reconciled)))
        val doc = blockDoc(block("m:0", "hello", messageId = "m"), block("m:1", "world", messageId = "m"))
        val reversed = SelectionRange(SelectionEndpoint("m", "m:1", 3), SelectionEndpoint("m", "m:0", 2))
        val reversedReconciled = reconcileSelection(SelectionSnapshot(doc, reversed), doc)!!
        assertEquals(listOf("m:0", 2, "m:1", 3, "llo\n\nwor"), listOf(reversedReconciled.anchor.blockKey, reversedReconciled.anchor.offset, reversedReconciled.focus.blockKey, reversedReconciled.focus.offset, doc.serializeSelection(reversedReconciled)))
        val thought = thoughtItem("t1", "hello world")
        val items = listOf(userItem("u1", "q"), thought, agentItem("a1", "done"))
        val options = cardOptions(rowsOf(items), expandedThoughts = mapOf("t1" to true), expandedTools = mapOf("activity-batch:t1" to true))
        val before = documentOf(items, options = options)
        val thoughtRange = before.normalizeRange(SelectionEndpoint("t1", thoughtBodyKey("t1"), 0), SelectionEndpoint("t1", thoughtBodyKey("t1"), 5))!!
        assertEquals("hello", before.serializeSelection(thoughtRange))
        thought.appendText(" appended")
        val after = documentOf(items, options = options)
        assertEquals("hello world appended", after.block(thoughtBodyKey("t1"))!!.text)
        val grew = reconcileSelection(SelectionSnapshot(before, thoughtRange), after)!!
        assertEquals(listOf(0, 5, "hello"), listOf(grew.anchor.offset, grew.focus.offset, after.serializeSelection(grew)))
        val replacementThought = thoughtItem("t1", "hello world")
        val replacementItems = listOf(userItem("u1", "q"), replacementThought, agentItem("a1", "done"))
        val replacementOptions = cardOptions(rowsOf(replacementItems), expandedThoughts = mapOf("t1" to true), expandedTools = mapOf("activity-batch:t1" to true))
        val replacementBefore = documentOf(replacementItems, options = replacementOptions)
        val inside = replacementBefore.normalizeRange(SelectionEndpoint("t1", thoughtBodyKey("t1"), 0), SelectionEndpoint("t1", thoughtBodyKey("t1"), 5))!!
        val cross = replacementBefore.normalizeRange(SelectionEndpoint("t1", thoughtBodyKey("t1"), 0), SelectionEndpoint("a1", "a1:md:0", 4))!!
        assertEquals("hello world\n\ndone", replacementBefore.serializeSelection(cross))
        replacementThought.replaceText("completely different")
        val replaced = documentOf(replacementItems, options = replacementOptions)
        assertNull(reconcileSelection(SelectionSnapshot(replacementBefore, inside), replaced))
        val shrunk = reconcileSelection(SelectionSnapshot(replacementBefore, cross), replaced)!!
        assertEquals("done", replaced.serializeSelection(shrunk))
        val collapsed = documentOf(replacementItems, options = replacementOptions.copy(expandedThoughts = emptyMap()))
        assertNull(collapsed.block(thoughtBodyKey("t1")))
        assertEquals("done", collapsed.serializeSelection(reconcileSelection(SelectionSnapshot(replacementBefore, cross), collapsed)!!))
    }
    @Test
    fun `empty image only and thematic break selections ignored while whitespace serialized and contributed selections copy`() {
        val emptyDoc = documentOf(userItem("u1", "hello"))
        val emptyRange = emptyDoc.normalizeRange(SelectionEndpoint("u1", "u1:user:body", 2), SelectionEndpoint("u1", "u1:user:body", 2))
        val imageDoc = documentOf(agentItem("a1", "![alt](/repo/pic.png)"))
        val imageRange = imageDoc.normalizeRange(SelectionEndpoint("a1", "a1:md:0", 0, atomic = true), SelectionEndpoint("a1", "a1:md:0", 0, atomic = true))
        val breakDoc = documentOf(agentItem("a1", "---"))
        val breakRange = SelectionRange(SelectionEndpoint("a1", "a1:md:0", 0), SelectionEndpoint("a1", "a1:md:0", 0))
        listOf(emptyDoc to emptyRange, emptyDoc to null, imageDoc to imageRange, breakDoc to breakRange).forEach { (doc, range) ->
            val clipboard = FakeClipboard()
            assertEquals(CopyResult.IgnoredEmpty, copySelectionToClipboard(doc, range, clipboard = clipboard))
            assertEquals(listOf(0, 0), listOf(clipboard.attempts, clipboard.writes.size))
        }
        val whitespaceDoc = documentOf(userItem("u1", "a   b"))
        val whitespaceRange = whitespaceDoc.normalizeRange(whitespaceDoc.endpoint("u1:user:body", 1), whitespaceDoc.endpoint("u1:user:body", 4))!!
        val whitespaceClipboard = FakeClipboard()
        assertEquals(CopyResult.Copied, copySelectionToClipboard(whitespaceDoc, whitespaceRange, clipboard = whitespaceClipboard))
        assertEquals(listOf(1, "   "), listOf(whitespaceClipboard.attempts, whitespaceClipboard.writes.single()))
        val table = "| A | B |\n| --- | --- |\n| 1 | 2 |"
        val doc = documentOf(userItem("u1", "Hello"), agentItem("a1", table))
        val range = doc.normalizeRange(doc.endpoint("u1:user:body", 1), doc.endpoint("a1:md:table:0:1:1", 1))!!
        val clipboard = FakeClipboard()
        assertEquals(CopyResult.Copied, copySelectionToClipboard(doc, range, clipboard = clipboard))
        assertEquals(listOf("ello\n\nA\tB\n1\t2"), clipboard.writes)
        val codeDoc = documentOf(agentItem("a1", "```\n0123456789\n```\n\nafter"))
        val codeRange = codeDoc.normalizeRange(codeDoc.endpoint("a1:md:0", 0), codeDoc.endpoint("a1:md:1", 5))!!
        val codeClipboard = FakeClipboard()
        assertEquals(CopyResult.Copied, copySelectionToClipboard(codeDoc, codeRange, mapOf("a1:md:0" to listOf(2..5, 7..10)), codeClipboard))
        assertEquals(listOf("234789\n\nafter"), codeClipboard.writes)
    }
    @Test
    fun `clipboard failure retry and user chip command selections copy`() {
        val doc = documentOf(userItem("u1", "hello"))
        val range = doc.normalizeRange(doc.endpoint("u1:user:body", 1), doc.endpoint("u1:user:body", 4))!!
        val failing = FakeClipboard(IllegalStateException("clipboard busy"))
        assertEquals(CopyResult.Failed, copySelectionToClipboard(doc, range, clipboard = failing))
        assertEquals(listOf(1, 0, "u1:user:body", 1, 4, "hello"), listOf(failing.attempts, failing.writes.size, range.anchor.blockKey, range.anchor.offset, range.focus.offset, doc.block("u1:user:body")!!.text))
        val working = FakeClipboard()
        assertEquals(CopyResult.Copied, copySelectionToClipboard(doc, range, clipboard = working))
        assertEquals(listOf(1, "ell"), listOf(working.attempts, working.writes.single()))
        val item = userItem("u1", "/explore 看下", attachments = listOf(PromptPart.Image("/repo/pic.png", "pic.png", "image/png")))
        val chipDoc = documentOf(item, options = SelectionBuildOptions(commands = listOf(CommandChoice("explore", "", CommandKind.COMMAND)), imageText = { key, _ -> if (key == "u1:user:attach:0") "pic.png" else "" }))
        val chipRange = chipDoc.normalizeRange(chipDoc.endpoint("u1:user:attach:0", 0), chipDoc.endpoint("u1:user:body", 2))!!
        val clipboard = FakeClipboard()
        assertEquals(CopyResult.Copied, copySelectionToClipboard(chipDoc, chipRange, clipboard = clipboard))
        assertEquals(listOf("pic.png explore\n看下"), clipboard.writes)
    }
    @Test
    fun `row hidden interval and cap preserve copy keys and contributions`() {
        val rowText = "hidden0\nhidden1\nvisible2"
        fun rowDoc(text: String) = SelectionDocument(listOf(block("before", "head", messageId = "m"), rowBlock("row", text, messageId = "m"), block("after", "tail", messageId = "m")))
        val doc = rowDoc(rowText)
        val range = doc.normalizeRange(doc.endpoint("before", 0), doc.endpoint("row", 19))!!
        val resolver = SelectionIntervalResolver()
        val contributions = resolver.resolve(doc, range, interaction = true)
        assertEquals(listOf("before", "row"), contributions.keys.toList())
        assertEquals(listOf(listOf(0..4), listOf(0..rowText.length)), contributions.values.toList())
        assertEquals("head\n\nhidden0\nhidden1\nvisible2", doc.serializeSelection(range, contributions))
        assertEquals(doc.serializeSelection(range), doc.serializeSelection(range, contributions))
        assertEquals("head\n\nhid", doc.serializeSelection(range, mapOf("row" to listOf(0..3))))
        assertEquals("head", doc.serializeSelection(range, mapOf("row" to emptyList())))
        val midRange = doc.normalizeRange(doc.endpoint("before", 0), doc.endpoint("row", 3))!!
        val midContributions = SelectionIntervalResolver().resolve(doc, midRange, interaction = true)
        assertEquals(listOf(0..7), midContributions["row"])
        assertEquals("head\n\nhidden0", doc.serializeSelection(midRange, midContributions))
        val appended = rowDoc("$rowText\nmore")
        val appendedRange = appended.normalizeRange(appended.endpoint("before", 0), appended.endpoint("after", 4))!!
        assertEquals(listOf(0..rowText.length), resolver.resolve(appended, appendedRange, interaction = false)["row"])
        assertEquals(listOf(0.."$rowText\nmore".length), resolver.resolve(appended, appendedRange, interaction = true)["row"])
        val table = SelectionDocument(listOf(block("first", "A", messageId = "m", tableCell = TableCellPos("tbl", 0, 0)), block("cell", "", messageId = "m", tableCell = TableCellPos("tbl", 0, 1))))
        val tableRange = table.normalizeRange(table.endpoint("first", 0), table.endpoint("cell", 0))!!
        val tableContributions = SelectionIntervalResolver().resolve(table, tableRange, interaction = true)
        assertEquals(listOf("first", "cell"), tableContributions.keys.toList())
        assertEquals(listOf(listOf(0..1), listOf(0..0)), tableContributions.values.toList())
        assertEquals(listOf("first" to (0 to 1), "cell" to (0 to 0)), table.selectedFragments(tableRange, tableContributions).map { it.block.key to (it.start to it.end) })
        assertEquals("A\t", table.serializeSelection(tableRange, tableContributions))
        val forced = table.selectedFragments(tableRange, mapOf("first" to listOf(0..1), "cell" to emptyList()))
        assertEquals(listOf("first" to (0 to 1), "cell" to (0 to 0)), forced.map { it.block.key to (it.start to it.end) })
        val nonEmptyCell = SelectionDocument(listOf(block("cell", "B", messageId = "m", tableCell = TableCellPos("tbl", 0, 1))))
        val cellRange = nonEmptyCell.normalizeRange(nonEmptyCell.endpoint("cell", 0), nonEmptyCell.endpoint("cell", 1))!!
        assertEquals(listOf("cell" to (0 to 0)), nonEmptyCell.selectedFragments(cellRange, mapOf("cell" to emptyList())).map { it.block.key to (it.start to it.end) })
    }

    private fun blockDoc(vararg blocks: SelectionBlock): SelectionDocument = SelectionDocument(blocks.toList())

    private class FakeClipboard(private val failure: Exception? = null) : PlainTextClipboard {
        val writes = mutableListOf<String>()
        var attempts = 0

        override fun writePlainText(text: String) {
            attempts += 1
            if (failure != null) throw failure
            writes += text
        }
    }
}
