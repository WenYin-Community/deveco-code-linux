package org.deveco.code.session.ui.selection

import androidx.compose.ui.graphics.Color
import com.agentclientprotocol.model.ToolCallLocation
import com.agentclientprotocol.model.ToolCallStatus
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.deveco.code.acp.AcpToolInputParser
import org.deveco.code.session.model.command.CommandChoice
import org.deveco.code.session.model.command.CommandKind
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.model.conversation.displayPath
import org.deveco.code.session.model.conversation.outputText
import org.deveco.code.session.model.conversation.rawInput
import org.deveco.code.session.model.conversation.rawOutput
import org.deveco.code.session.panel.panelPath
import org.deveco.code.session.ui.markdown.CHIP_GAP_TEXT
import org.deveco.code.session.ui.markdown.CHIP_ICON_SLOT_TEXT
import org.deveco.code.session.ui.markdown.MarkdownBlockNode
import org.deveco.code.session.ui.markdown.MarkdownDocumentParser
import org.deveco.code.session.ui.markdown.MarkdownImagePhase
import org.deveco.code.session.ui.markdown.MarkdownInlineNode
import org.deveco.code.session.ui.markdown.MarkdownRunOrdinals
import org.deveco.code.session.ui.markdown.MarkdownSelectionKeys
import org.deveco.code.session.ui.markdown.MarkdownTheme
import org.deveco.code.session.ui.markdown.buildImageFallback
import org.deveco.code.session.ui.markdown.buildMarkdownInlineSelection
import org.deveco.code.session.ui.markdown.markdownImageFailedText
import org.deveco.code.session.ui.markdown.markdownImageSelectionText
import org.deveco.code.session.ui.messages.FileTreeParser
import org.deveco.code.session.ui.messages.middleEllipsisPath
import org.deveco.code.session.ui.messages.tool.BashToolModel
import org.deveco.code.session.ui.messages.tool.GenericToolModel
import org.deveco.code.session.ui.messages.tool.GrepToolModel
import org.deveco.code.session.ui.messages.tool.SubagentToolModel
import org.deveco.code.session.ui.messages.tool.SwitchCwdToolModel
import org.deveco.code.session.ui.messages.tool.WebFetchToolModel
import org.deveco.code.session.ui.messages.tool.chatSessionActionLabel
import org.deveco.code.session.ui.messages.tool.chatSessionStatusLabel
import org.deveco.code.session.ui.messages.tool.chatSessionTitleAnnotatedString
import org.deveco.code.session.ui.messages.tool.output.derivedToolOutputKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectionRendererMappingTest {
    @Test
    fun `inline selection map lengths match painted success failed math and chip slots`() {
        val inlines = markdownInlines("Before \$x+1\$ and \$bad\$ after")
        val success = buildMarkdownInlineSelection(inlines, chips = false)
        val failed = buildMarkdownInlineSelection(inlines, chips = false) { it == "bad" }
        val chipInlines = markdownInlines("see [Main.kt](/repo/src/Main.kt) \$x\$")
        val rendered = buildMarkdownInlineSelection(chipInlines, chips = true)
        val failedChip = buildMarkdownInlineSelection(chipInlines, chips = true) { true }
        val base = "see" + CHIP_GAP_TEXT + CHIP_ICON_SLOT_TEXT + "Main.kt" + CHIP_GAP_TEXT
        assertEquals("Before x+1 and bad after", success.copyText)
        assertEquals("Before x+1 and bad after".length - 4, success.map.renderedLength)
        assertEquals("Before x+1 and \$bad\$ after", failed.copyText)
        assertEquals("Before x+1 and \$bad\$ after".length - 2, failed.map.renderedLength)
        assertEquals(
            listOf(success.copyText.length, failed.copyText.length),
            listOf(
                success.map.copyOffsetForRenderedOffset(success.map.renderedLength),
                failed.map.copyOffsetForRenderedOffset(failed.map.renderedLength),
            ),
        )
        assertEquals(listOf(2, 1), listOf(success.map.atoms.size, failed.map.atoms.size))
        assertEquals((base + "x").length, rendered.map.renderedLength)
        assertEquals((base + "\$x\$").length, failedChip.map.renderedLength)
        val image = MarkdownInlineNode.Image("/repo/pic.png", "Title", listOf(MarkdownInlineNode.Text("Alt")))
        val noAlt = MarkdownInlineNode.Image(source = "/repo/pic.png", title = null, alt = emptyList())
        val phases = listOf(MarkdownImagePhase.LOADING, MarkdownImagePhase.FAILED, MarkdownImagePhase.LOADED)
        assertEquals(listOf(listOf("Alt", "Alt", ""), listOf("Load", "/repo/pic.png", "")), listOf(phases.map { markdownImageSelectionText(image, it, "Load") }, phases.map { markdownImageSelectionText(noAlt, it, "Load") }))
        assertEquals(markdownImageFailedText(noAlt), buildImageFallback(noAlt, null, MarkdownTheme.default()).text)
    }

    @Test
    fun `markdown bash and chat highlight spans map copy ranges to rendered offsets`() {
        val identity = SelectionTextMap.identity(6)
        assertEquals(listOf(HighlightSpan(1, 4, false)), mapHighlightSpans(listOf(1..4), identity, 6))
        assertEquals(listOf(HighlightSpan(2, 2, true)), mapHighlightSpans(listOf(2..2), identity, 6))
        val bash = bashCommandTextMap(5)
        assertEquals(listOf(HighlightSpan(2, 7, false)), mapHighlightSpans(listOf(0..5), bash, bash.renderedLength))
        assertEquals(listOf(HighlightSpan(3, 6, false)), mapHighlightSpans(listOf(1..4), bash, bash.renderedLength))
        assertEquals(listOf(HighlightSpan(0, 0, true), HighlightSpan(4, 4, true), HighlightSpan(7, 7, true)), mapHighlightSpans(listOf(0..0, 2..2, 5..5), bash, bash.renderedLength))
        val parts = chatSessionTitleParts("Read", "My chat", "Completed")
        val titleMap = chatSessionTitleTextMap(parts)
        assertEquals(
            listOf(HighlightSpan(parts.titleStart, parts.titleEnd, false)),
            mapHighlightSpans(listOf(0..7), titleMap, parts.rendered.length),
        )
        val inline = buildMarkdownInlineSelection(markdownInlines("see [Main.kt](/repo/src/Main.kt) end"), chips = true)
        val copyRange = listOf(0..inline.copyText.length)
        val rendered = inline.map.renderedRangeForCopyRange(0, inline.copyText.length)!!
        assertEquals(
            listOf(HighlightSpan(rendered.first, rendered.last, false)),
            mapHighlightSpans(copyRange, inline.map, inline.map.renderedLength),
        )
        assertEquals(
            listOf(0..inline.copyText.length),
            listOf(inline.map.copyRangeForRenderedRange(rendered.first, rendered.last)),
        )
    }
    @Test
    fun `user command atom copies chip label and user key factories match renderer formulas`() {
        assertEquals(
            listOf("u1:user:body", "u1:user:file:2", "u1:user:command", "u1:user:attach:3"),
            listOf(userBodyKey("u1"), userFileKey("u1", 2), userCommandKey("u1"), userAttachKey("u1", 3)),
        )
        val commands = listOf(CommandChoice("explore", "", CommandKind.COMMAND))
        val doc = documentOf(userItem("u1", "/explore 看下"), options = SelectionBuildOptions(commands = commands))
        assertEquals(listOf("u1:user:command", "u1:user:body"), doc.blocks.map { it.key })
        assertEquals("explore", doc.blocks.first().text)
        val range = doc.normalizeRange(
            SelectionEndpoint("u1", "u1:user:command", 0),
            SelectionEndpoint("u1", "u1:user:body", 2),
        )!!
        assertEquals("explore\n看下", doc.serializeSelection(range))
    }
    @Test
    fun `bash renderer keys and maps match projection including prefix and rendered range mapping`() {
        val bash =
            toolItem(
                id = "bash-r",
                name = "bash",
                text = "\u001B[31mred\u001B[0m\r\nsecond\rgreen\n\n",
                rawInput = json("command" to str("echo hi")),
                rawOutput = json("metadata" to json("exit" to str("2"))),
            )
        val model = BashToolModel(bash)
        assertTrue(bash.id == model.item.id && model.item.id != model.callId)
        val blocks = toolBlocksOf(bash)
        assertEquals(listOf(toolCommandKey(model.item.id), toolOutputKey(model.item.id)), blocks.map { it.key })
        val command = model.command!!
        val painted = "$ $command"
        val commandMap = bashCommandTextMap(command.length)
        assertEquals(painted.length, commandMap.renderedLength)
        assertMapParity(commandMap, blocks[0].textMap)
        val shortMap = bashCommandTextMap(3)
        assertEquals(5, shortMap.renderedLength)
        assertEquals(listOf(0, 0, 0, 1, 2, 3), (0..5).map(shortMap::copyOffsetForRenderedOffset))
        assertZeroLength(commandMap.copyRangeForRenderedRange(0, 2))
        assertEquals(0..command.length, commandMap.copyRangeForRenderedRange(2, painted.length))
        assertEquals(2..painted.length, commandMap.renderedRangeForCopyRange(0, command.length))
        assertEquals(model.output.trimEnd(), blocks[1].text)
        assertEquals(model.output.length, blocks[1].textMap.renderedLength)
        assertMapParity(trimEndTextMap(model.output, blocks[1].text), blocks[1].textMap)
    }
    @Test
    fun `tool output renderers use item id derived keys child rows and identity maps`() {
        assertNull(derivedToolOutputKey(null, "x"))
        assertNull(derivedToolOutputKey("id", " \n"))
        assertEquals(toolOutputKey("id"), derivedToolOutputKey("id", "x"))
        val grep = toolItem(id = "grep-r", name = "grep", text = "hit line")
        val fetch = toolItem(id = "fetch-r", name = "webfetch", text = "page body")
        val cwd = toolItem(id = "cwd-r", name = "switch_cwd", text = "/workspace")
        val question = toolItem(id = "question-r", name = "question", text = "answer")
        val task = toolItem(id = "task-r", name = "task", text = "subagent result")
        val generic = toolItem(id = "generic-r", name = "custom_tool", text = "main result")
        val cases = listOf(
            Triple(grep, GrepToolModel(grep).item.id, GrepToolModel(grep).hit),
            Triple(fetch, WebFetchToolModel(fetch).item.id, WebFetchToolModel(fetch).text),
            Triple(cwd, SwitchCwdToolModel(cwd).item.id, SwitchCwdToolModel(cwd).text),
            Triple(question, question.id, question.outputText.trim()),
            Triple(task, SubagentToolModel(task).item.id, SubagentToolModel(task).body.orEmpty()),
            Triple(generic, GenericToolModel(generic, "custom_tool").item.id, GenericToolModel(generic, "custom_tool").output),
        )
        cases.forEach { (item, itemId, painted) ->
            val block = toolBlocksOf(item).single()
            assertEquals(item.id, itemId)
            assertEquals(toolOutputKey(itemId), block.key)
            assertEquals(item.id, block.messageId)
            assertEquals(painted.trimEnd(), block.text)
            assertMapParity(trimEndTextMap(painted, painted.trimEnd()), block.textMap)
        }
        val painted = "line1\nline2\n\n"
        val trimmedMap = trimEndTextMap(painted, painted.trimEnd())
        assertEquals(painted.length, trimmedMap.renderedLength)
        assertEquals(painted.trimEnd().length, trimmedMap.copyOffsetForRenderedOffset(painted.length))
        assertEquals(0..painted.trimEnd().length, trimmedMap.copyRangeForRenderedRange(0, painted.length))
        val child = toolItem(id = "child-r", locations = listOf(ToolCallLocation(path = "C:\\proj\\entry\\Main.ets")))
        val pathBlock = toolChildBlocks(child).single()
        val paintedPath = FileTreeParser.normalizePath(child.displayPath()!!)
        assertEquals(childPathKey(child.id), pathBlock.key)
        assertEquals(paintedPath, pathBlock.text)
        val textChild = toolItem(id = "child-t", text = "  raw child text \n")
        assertEquals(childTextKey(textChild.id), toolChildBlocks(textChild).single().key)
        assertEquals("  raw child text", toolChildBlocks(textChild).single().text)
    }
    @Test
    fun `trimEnd map aligns trimmed highlight spans with untrimmed rendered layout`() {
        val raw = "alpha  \n\n"
        val trimmed = raw.trimEnd()
        val map = trimEndTextMap(raw, trimmed)
        assertEquals(raw.length, map.renderedLength)
        assertEquals(trimmed.length, map.copyOffsetForRenderedOffset(raw.length))
        assertEquals(trimmed.length, map.copyOffsetForRenderedOffset(trimmed.length + 1))
        assertEquals(0..trimmed.length, map.copyRangeForRenderedRange(0, raw.length))
        assertEquals(trimmed.length..trimmed.length, map.copyRangeForRenderedRange(trimmed.length, raw.length))
        assertEquals(0..trimmed.length, map.renderedRangeForCopyRange(0, trimmed.length))
        assertEquals(2..4, map.renderedRangeForCopyRange(2, 4))
        assertNull(map.renderedRangeForCopyRange(trimmed.length, trimmed.length))
        assertTrue(map.atoms.isEmpty())
        assertEquals(listOf(HighlightSpan(0, trimmed.length, false)), mapHighlightSpans(listOf(0..trimmed.length), map, raw.length))
        assertEquals(listOf(HighlightSpan(2, 4, false)), mapHighlightSpans(listOf(2..4), map, raw.length))
        assertEquals(listOf(HighlightSpan(trimmed.length, trimmed.length, true)), mapHighlightSpans(listOf(trimmed.length..trimmed.length), map, raw.length))
        val projection = thoughtBodyBlock("trim-r", raw)!!
        assertEquals(trimmed, projection.text)
        assertMapParity(map, projection.textMap)
    }
    @Test
    fun `long wide chat session title keeps logical offsets for end ellipsis`() {
        val longTitle = "很长的聊天会话标题 with a very long suffix ".repeat(8).trimEnd()
        val action = "Read chat session"
        val status = "Completed"
        val parts = chatSessionTitleParts(action, longTitle, status)
        val annotated = chatSessionTitleAnnotatedString(parts, Color.Black)
        val map = chatSessionTitleTextMap(parts)
        assertTrue(longTitle.length > 100)
        assertEquals("$action · $longTitle · $status", parts.rendered)
        assertEquals(parts.rendered, annotated.text)
        assertEquals(annotated.text.length, map.renderedLength)
        assertEquals(parts.titleStart..parts.titleEnd, map.renderedRangeForCopyRange(0, longTitle.length))
        assertEquals(longTitle, annotated.text.substring(parts.titleStart, parts.titleEnd))
        assertEquals(listOf(parts.titleStart to parts.titleEnd), annotated.spanStyles.map { it.start to it.end })
        assertEquals(0..longTitle.length, map.copyRangeForRenderedRange(0, map.renderedLength))
        assertZeroLength(map.copyRangeForRenderedRange(0, parts.titleStart))
        assertZeroLength(map.copyRangeForRenderedRange(parts.action.length, parts.titleStart))
        assertZeroLength(map.copyRangeForRenderedRange(parts.titleEnd, parts.titleEnd + 3))
        assertZeroLength(map.copyRangeForRenderedRange(parts.titleEnd, map.renderedLength))
    }
    @Test
    fun `chat session renderer parity and no title or blank title parts`() {
        val item = chatSessionTool("cs-r", "s1", "My chat", "completed", ToolCallStatus.COMPLETED)
        val session = AcpToolInputParser.chatSessionRef(item.rawInput(), item.rawOutput())!!
        val title =
            session.title?.takeIf { it.isNotBlank() }
                ?: item.native.title.takeIf { it.isNotBlank() && !it.equals("read_chat_session", ignoreCase = true) }
        val parts =
            chatSessionTitleParts(chatSessionActionLabel(false, false), title, chatSessionStatusLabel(session.status))
        val block = toolBlocks(item, SelectionBuildOptions(), chatSessionTexts()).single()
        assertEquals(chatSessionTitleKey(item.id), block.key)
        val painted = chatSessionTitleAnnotatedString(parts, Color.Black)
        assertEquals(parts.rendered, painted.text)
        assertEquals(parts.rendered.length, block.textMap.renderedLength)
        assertMapParity(chatSessionTitleTextMap(parts), block.textMap)
        assertZeroLength(block.textMap.copyRangeForRenderedRange(0, parts.action.length))
        val running = chatSessionTool("cs-run", "s2", "My chat", "running", ToolCallStatus.IN_PROGRESS)
        val runningParts =
            chatSessionTitleParts(chatSessionActionLabel(true, false), title, chatSessionStatusLabel("running"))
        val runningBlock = toolBlocks(running, SelectionBuildOptions(), chatSessionTexts()).single()
        assertEquals(runningParts.rendered.length, runningBlock.textMap.renderedLength)
        assertMapParity(chatSessionTitleTextMap(runningParts), runningBlock.textMap)
        val exact = chatSessionTitleParts("Read", "My chat", "Completed")
        assertEquals("Read · My chat · Completed", exact.rendered)
        val exactMap = chatSessionTitleTextMap(exact)
        assertZeroLength(exactMap.copyRangeForRenderedRange(0, 4))
        assertZeroLength(exactMap.copyRangeForRenderedRange(4, 7))
        assertZeroLength(exactMap.copyRangeForRenderedRange(14, 26))
        val noTitle = chatSessionTitleParts("Read", null, "Completed")
        assertEquals("Read · Completed", noTitle.rendered)
        val noTitleMap = chatSessionTitleTextMap(noTitle)
        assertEquals(noTitle.rendered.length, noTitleMap.renderedLength)
        assertZeroLength(noTitleMap.copyRangeForRenderedRange(0, noTitle.rendered.length))
        assertNull(noTitleMap.renderedRangeForCopyRange(0, 1))
        val blank = chatSessionTitleParts("Read", "   ", " ")
        assertEquals("Read", blank.rendered)
    }
    @Test
    fun `middle ellipsis map edges proportional boundaries and reported render match projection`() {
        val full = "src/main/kotlin/org/deveco/VeryLongName.kt"
        val rendered = "src/main/…/VeryLongName.kt"
        val map = middleEllipsisTextMap(rendered, full)
        val ellipsis = rendered.indexOf('…')
        val middleStart = "src/main/".length
        val middleEnd = full.length - "/VeryLongName.kt".length
        assertEquals(rendered.length, map.renderedLength)
        assertEquals(middleStart..middleEnd, map.copyRangeForRenderedRange(ellipsis, ellipsis + 1))
        assertEquals(0..full.length, map.copyRangeForRenderedRange(0, rendered.length))
        assertEquals(0..rendered.length, map.renderedRangeForCopyRange(0, full.length))
        assertEquals(0.."unrelated/path.kt".length, middleEllipsisTextMap("abc…def", "unrelated/path.kt").copyRangeForRenderedRange(0, 3))
        val filenameOnly = middleEllipsisTextMap("VeryLongName.kt", full)
        val identical = middleEllipsisTextMap(full, full)
        assertEquals(full.length, identical.renderedLength)
        assertEquals(3..7, identical.copyRangeForRenderedRange(3, 7))
        assertEquals(3..7, identical.renderedRangeForCopyRange(3, 7))
        assertEquals(7, identical.copyOffsetForRenderedOffset(7))
        assertEquals("VeryLongName.kt".length, filenameOnly.renderedLength)
        assertEquals(0..full.length, filenameOnly.copyRangeForRenderedRange(0, 3))
        assertEquals(0.."VeryLongName.kt".length, filenameOnly.renderedRangeForCopyRange(0, full.length))
        assertEquals(0.."VeryLongName.kt".length, filenameOnly.renderedRangeForCopyRange(3, 8))
        assertZeroLength(filenameOnly.copyRangeForRenderedRange(2, 2))
        val markerText = "◦◦"
        val proportional = SelectionTextMap.proportional(1, markerText.length)
        assertEquals(0..markerText.length, proportional.copyRangeForRenderedRange(0, 1))
        assertEquals(0..1, proportional.renderedRangeForCopyRange(0, markerText.length))
        val path = panelPath("/repo", "src/very/long/nested/Component.kt")
        val change = changeEntry("src/very/long/nested/Component.kt")
        val input = TurnFooterSelectionInput(null, listOf(change), null, "/repo", "u1")
        val texts = SelectionCardTexts()
        val requested = mutableListOf<String>()
        fun rowFor(reported: String?) = turnFooterBlocks("a-r", input, emptyMap(), texts.changeCardTitleOf) { key ->
            requested += key
            if (key == turnChangesFileKey("a-r", 0)) reported else null
        }.last()
        val painted = middleEllipsisPath(path) { it.length <= 24 }
        assertTrue(painted.contains('…'))
        val row = rowFor(painted)
        assertEquals(listOf(turnChangesFileKey("a-r", 0)), requested)
        assertEquals(turnChangesFileKey("a-r", 0), row.key)
        assertEquals(path, row.text)
        assertMapParity(middleEllipsisTextMap(painted, path), row.textMap)
        val ell = painted.indexOf('…')
        val middle = row.textMap.copyRangeForRenderedRange(ell, ell + 1)
        val prefix = painted.substring(0, ell)
        val suffix = painted.substring(ell + 1)
        assertEquals(
            path.substring(prefix.length, path.length - suffix.length),
            path.substring(middle.first, middle.last),
        )
        val whole = row.textMap.copyRangeForRenderedRange(0, painted.length)
        assertEquals(path, path.substring(whole.first, whole.last))
        val nameOnly = middleEllipsisPath(path) { it.length <= 4 }
        assertEquals(path.substringAfterLast('/'), nameOnly)
        val fallback = rowFor(nameOnly)
        val partial = fallback.textMap.copyRangeForRenderedRange(1, 3)
        assertEquals(path, path.substring(partial.first, partial.last))
        val unreported = rowFor(null)
        assertEquals(path.length, unreported.textMap.renderedLength)
        assertEquals(2..7, unreported.textMap.copyRangeForRenderedRange(2, 7))
    }
    @Test
    fun `markdown projection keys and copy maps stay identical after consolidation`() {
        val markdown = goldenMarkdown()
        val parsed = MarkdownDocumentParser.parse(markdown)
        val keys = MarkdownSelectionKeys(parsed, "m1", "m1")
        val details = parsed.filterIsInstance<MarkdownBlockNode.Details>()
        val ordinals = MarkdownRunOrdinals(parsed, "m1")
        details.forEach { assertEquals(ordinals.detailsKeyOf(it), keys.detailsKeyOf(it)) }
        val expanded = details.associate { keys.detailsKeyOf(it) to true }
        val doc = documentOf(agentItem("m1", markdown), options = SelectionBuildOptions(detailsExpanded = expanded))
        assertTrue(doc.blocks.any { it.text == "Hidden body" })
        val expectedKeys = listOf(
            "m1:md:0", "m1:md:1", "m1:md:2.i0.marker", "m1:md:2.i0.0", "m1:md:2.i0.1.i0.marker", "m1:md:2.i0.1.i0.0", "m1:md:2.i1.marker", "m1:md:2.i1.0", "m1:md:3.alert", "m1:md:3.0",
            "m1:md:table:4:0:0", "m1:md:table:4:0:1", "m1:md:table:4:1:0", "m1:md:table:4:1:1", "m1:md:5.dt0", "m1:md:5.d0.0", "m1:md:6", "m1:md:6.0", "m1:md:7", "m1:md:7.0", "m1:md:8", "m1:md:9", "m1:md:10", "m1:md:11", "m1:md:12", "m1:md:14.f0.label", "m1:md:14.f0.0",
        )
        assertEquals(expectedKeys, doc.blocks.map { it.key })
        val table = parsed.filterIsInstance<MarkdownBlockNode.Table>().single()
        val emptyCell = keys.cellKeyOf(table, 0, 1)
        val emptySummary = keys.blockKeyOf(details[1])
        assertTrue(doc.block(emptyCell)!!.text.isEmpty())
        assertEquals("Details", doc.block(emptySummary)!!.text)
        val list = parsed.filterIsInstance<MarkdownBlockNode.BulletList>().single()
        list.items.forEachIndexed { index, item ->
            val glyph = when (item.task) {
                true -> "☑"
                false -> "☐"
                else -> "•"
            }
            val markerBlock = doc.block(keys.markerKeyOf(list, index))!!
            assertTrue(markerBlock.text.endsWith(glyph))
            assertEquals(glyph.length, markerBlock.textMap.renderedLength)
            assertEquals(markerBlock.text.length, markerBlock.textMap.copyOffsetForRenderedOffset(glyph.length))
        }
        val quote = parsed.filterIsInstance<MarkdownBlockNode.BlockQuote>().single()
        val footnote = parsed.filterIsInstance<MarkdownBlockNode.FootnoteSection>().single()
        val definition = parsed.filterIsInstance<MarkdownBlockNode.DefinitionList>().single()
        assertEquals(keys.alertKeyOf(quote), doc.blocks.first { it.text == "i Note" }.key)
        assertEquals(keys.footnoteLabelKeyOf(footnote, 0), doc.blocks.first { it.text == "1." }.key)
        assertEquals(keys.definitionTermKeyOf(definition, 0), doc.blocks.first { it.text == "Term" }.key)
        val paragraph = parsed[1] as MarkdownBlockNode.Paragraph
        val paragraphSelection = buildMarkdownInlineSelection(paragraph.inlines, chips = true)
        val projectedParagraph = doc.block(keys.blockKeyOf(paragraph))!!
        assertEquals("m1:md:1", keys.blockKeyOf(paragraph))
        assertEquals(paragraphSelection.copyText, projectedParagraph.text)
        assertMapParity(paragraphSelection.map, projectedParagraph.textMap)
        assertEquals(
            listOf("m1:md:table:4", "m1:md:table:4:1:1", "m1:md:7"),
            listOf(keys.tableKeyOf(table), keys.cellKeyOf(table, 1, 1), keys.blockKeyOf(details[1])),
        )
        assertEquals(
            "Head\n\nPara x+1 and Main.kt\n\n• item\n  ◦ child\n☑ task\n\ni Note\n\nAlert body\n\nA\t\n1\t\n\nTerm\n\nDefinition\n\nSum\n\nHidden body\n\nDetails\n\nEmpty summary body\n\nx^2\n\ncode()\n\nHello world\n\nText1\n\n1. Note content",
            doc.copyAll(),
        )
        val failed = documentOf(
            agentItem("m2", "\$\$\nx^2\n\$\$\n\ninline \$bad\$"),
            options = SelectionBuildOptions(blockMathFailed = { _, _ -> true }, inlineMathFailed = { it == "bad" }),
        )
        assertEquals("\$\$x^2\$\$\n\ninline \$bad\$", failed.copyAll())
    }

    private fun toolBlocksOf(tool: ToolItem) = toolBlocks(tool, SelectionBuildOptions(expandedTools = mapOf(tool.id to true)), SelectionCardTexts())
    private fun chatSessionTexts() = SelectionCardTexts(chatSessionActionOf = ::chatSessionActionLabel, chatSessionStatusOf = ::chatSessionStatusLabel)
    private fun chatSessionTool(id: String, sessionId: String, title: String?, status: String?, callStatus: ToolCallStatus): ToolItem {
        val metadata = buildMap<String, JsonElement> {
            if (title != null) put("title", str(title))
            if (status != null) put("status", str(status))
        }
        return toolItem(id = id, name = "read_chat_session", title = "read_chat_session", status = callStatus, rawInput = json("sessionID" to str(sessionId)), rawOutput = json("metadata" to JsonObject(metadata)))
    }
    private fun str(value: String) = JsonPrimitive(value)
    private fun json(vararg pairs: Pair<String, JsonElement>) = JsonObject(mapOf(*pairs))
}
