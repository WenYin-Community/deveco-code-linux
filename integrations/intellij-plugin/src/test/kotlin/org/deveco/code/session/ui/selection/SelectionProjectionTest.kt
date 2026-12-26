package org.deveco.code.session.ui.selection

import com.agentclientprotocol.model.ToolCallLocation
import com.agentclientprotocol.model.ToolCallStatus
import com.agentclientprotocol.model.ToolKind
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.deveco.code.session.model.conversation.AssistantContentState
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.ConversationRow
import org.deveco.code.session.model.conversation.IndexedMessageGroup
import org.deveco.code.session.model.conversation.MessageGroup
import org.deveco.code.session.model.conversation.SystemRole
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.model.conversation.TurnFooterAnchors
import org.deveco.code.session.model.conversation.TurnTerminalStatus
import org.deveco.code.session.model.conversation.outputText
import org.deveco.code.session.model.conversation.updateNative
import org.deveco.code.session.model.prompt.PromptPart
import org.deveco.code.session.panel.TurnChangeSnapshot
import org.deveco.code.session.tool.ToolEditTracker
import org.deveco.code.session.ui.markdown.MarkdownBlockNode
import org.deveco.code.session.ui.markdown.MarkdownSelectionKeys
import org.deveco.code.session.ui.messages.SubagentState
import org.deveco.code.session.ui.messages.parseMarkdownDocumentBlocks
import org.deveco.code.session.ui.messages.tool.GenericToolModel
import org.deveco.code.session.ui.messages.tool.QuestionToolModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectionProjectionTest {
    @Test
    fun `thought bodies and child thoughts project only when expanded and trim tail`() {
        val rawThought = "  first\n\n    indented  \n"
        val thought = thoughtItem("t1", rawThought)
        assertTrue(project(MessageGroup(thought)).isEmpty())
        val block = project(MessageGroup(thought), opts(thoughts = mapOf("t1" to true))).single()
        assertEquals("  first\n\n    indented", block.text)
        assertEquals(rawThought.length, block.textMap.renderedLength)
        assertEquals(block.text.length, block.textMap.copyOffsetForRenderedOffset(rawThought.length))
        assertEquals(0..block.text.length, block.textMap.copyRangeForRenderedRange(0, rawThought.length))
        assertEquals(block.text.length..block.text.length, block.textMap.copyRangeForRenderedRange(block.text.length, rawThought.length))
        assertEquals(0..block.text.length, block.textMap.renderedRangeForCopyRange(0, block.text.length))
        assertTrue(block.textMap.atoms.isEmpty())
        assertEquals(listOf(HighlightSpan(2, 7, false)), mapHighlightSpans(listOf(2..7), block.textMap, rawThought.length))
        val merged = MessageGroup(thoughtItem("t2", "part"), children = listOf(thoughtItem("t3", "two")), displayText = "part\ntwo\n")
        assertTrue(project(merged, opts(thoughts = mapOf("t3" to true))).isEmpty())
        val mergedBlock = project(merged, opts(thoughts = mapOf("t2" to true))).single()
        assertEquals(thoughtBodyKey("t2"), mergedBlock.key)
        assertEquals(listOf("t2", merged.displayText!!.trimEnd()), listOf(mergedBlock.messageId, mergedBlock.text))
        val blank = MessageGroup(thoughtItem("t4", "  \n  "))
        assertTrue(project(blank, opts(thoughts = mapOf("t4" to true))).isEmpty())
        val tool = toolItem(id = "read-1", name = "read", text = "")
        val child = thoughtItem("child-t", "child thinking \n")
        val group = MessageGroup(tool, children = listOf(child))
        assertTrue(project(group, opts(thoughts = mapOf(child.id to true))).isEmpty())
        val childBlock = project(group, opts(tools = mapOf(tool.id to true))).single()
        assertEquals(listOf(thoughtBodyKey(child.id), child.id), listOf(childBlock.key, childBlock.messageId))
        assertEquals(listOf(SelectionBlockKind.TEXT, "child thinking"), listOf(childBlock.kind, childBlock.text))
    }
    @Test
    fun `user image chip and cached markdown image text update when provider changes`() {
        val imageTexts = mutableMapOf<String, String>()
        val options = SelectionBuildOptions(imageText = { key, _ -> imageTexts[key].orEmpty() })
        val cache = SelectionDocumentCache()
        val attachment = userItem("u1", "hello", attachments = listOf(PromptPart.Image("/repo/pic.png", "pic.png", "image/png")))
        val assistant = agentItem("a1", "![alt](/repo/pic.png)")
        val initial = documentOf(listOf(attachment, assistant), options = options, cache = cache)
        assertEquals(listOf("", ""), listOf(initial.block("u1:user:attach:0")!!.text, initial.block("a1:md:0")!!.text))
        imageTexts["u1:user:attach:0"] = "pic.png"
        imageTexts["a1:md:0"] = "pic.png"
        val updated = documentOf(listOf(attachment, assistant), options = options, cache = cache)
        assertEquals(listOf("pic.png", "pic.png"), listOf(updated.block("u1:user:attach:0")!!.text, updated.block("a1:md:0")!!.text))
        assertNotSame(initial.block("a1:md:0"), updated.block("a1:md:0"))
    }
    @Test
    fun `trimmed projection blocks map painted whitespace to trimmed copy end`() {
        fun assertTrimmedMap(block: SelectionBlock, raw: String) {
            assertEquals(raw.trimEnd(), block.text)
            assertEquals(raw.length, block.textMap.renderedLength)
            assertEquals(block.text.length, block.textMap.copyOffsetForRenderedOffset(raw.length))
            assertEquals(0..block.text.length, block.textMap.copyRangeForRenderedRange(0, raw.length))
            assertEquals(block.text.length..block.text.length, block.textMap.copyRangeForRenderedRange(block.text.length, raw.length))
            assertEquals(0..block.text.length, block.textMap.renderedRangeForCopyRange(0, block.text.length))
            assertTrue(block.textMap.atoms.isEmpty())
        }
        val rawThought = "thought  \n\n"
        assertTrimmedMap(thoughtBodyBlock("t-trim", rawThought)!!, rawThought)
        val rawSystemTitle = "Title \n"
        val rawSystemText = "Detail\t\n"
        val system = systemBlocks(systemItem("sys-trim", rawSystemTitle, rawSystemText))
        assertEquals(listOf(systemTitleKey("sys-trim"), systemTextKey("sys-trim")), system.map { it.key })
        assertTrimmedMap(system[0], rawSystemTitle)
        assertTrimmedMap(system[1], rawSystemText)
        val parent = taskTool("sub-parent", "Parent")
        val child = taskTool("sub-child", "Child")
        val group = MessageGroup(parent, children = listOf(child))
        val rawSubagentTitle = "  Member ${child.id}  \n"
        val subagent = subagentMemberBlocks(group, mapOf("subagents:${parent.id}" to true)) {
            if (it.id == child.id) rawSubagentTitle else "Parent"
        }.single { it.key == subagentTitleKey(child.id) }
        assertTrimmedMap(subagent, rawSubagentTitle)
        val rawChild = "  raw child text \n"
        val childTool = toolItem(id = "trim-child", text = rawChild)
        val childBlock = toolChildBlocks(childTool).single()
        assertEquals(childTextKey(childTool.id), childBlock.key)
        assertTrimmedMap(childBlock, rawChild)
        val rawOutput = "hit line\n\n"
        val output = blocksOf(toolItem(id = "trim-grep", name = "grep", text = rawOutput)).single()
        assertTrimmedMap(output, rawOutput)
        val rawBanner = "Banner  \n"
        assertTrimmedMap(completionBannerBlocks(listOf(agentItem("trim-banner", "done"))) { rawBanner }.single(), rawBanner)
        val rawSummary = "1 subagent\n"
        assertTrimmedMap(turnSummaryBlock("trim-anchor", 1) { rawSummary }!!, rawSummary)
        val rawError = "turn failed  \n"
        val rawChangeError = "change error\n"
        val rawChangeTitle = "1 files changed\n"
        val footerInput = TurnFooterSelectionInput(rawError, listOf(changeEntry("src/A.kt")), rawChangeError, "/repo", "u1")
        val footer = turnFooterBlocks("trim-anchor", footerInput, emptyMap(), { rawChangeTitle }, { null })
        assertTrimmedMap(footer.single { it.key == turnErrorKey("trim-anchor") }, rawError)
        assertTrimmedMap(footer.single { it.key == turnChangesTitleKey("trim-anchor") }, rawChangeTitle)
        assertTrimmedMap(footer.single { it.key == turnChangesErrorKey("trim-anchor") }, rawChangeError)
    }
    @Test
    fun `tool dispatcher skips header tools projects patch rows and glob rows or fallback`() {
        listOf("read", "edit", "write").forEach { name ->
            val header = toolItem(id = "head-$name", name = name, rawInput = json("file_path" to str("src/A.kt")))
            assertTrue(blocksOf(header).isEmpty())
        }
        val patch = toolItem(id = "patch-1", name = "apply_patch", kind = ToolKind.EDIT) as ConversationItem.Assistant.ToolItem.FileMutation
        patch.setFileEdits(listOf(ToolEditTracker.FileEdit("src/A.kt", 2, 1), ToolEditTracker.FileEdit("src/B.kt", 1, 0)))
        val rows = blocksOf(patch)
        assertEquals(listOf(listOf(toolFileKey(patch.id, 0), toolFileKey(patch.id, 1)), listOf("src/A.kt", "src/B.kt")), listOf(rows.map { it.key }, rows.map { it.text }))
        assertTrue(blocksOf(toolItem(id = "patch-2", name = "patch", kind = ToolKind.EDIT)).isEmpty())
        val glob = toolItem(id = "glob-1", name = "glob", text = "C:\\proj\\entry\\Index.ets\nsrc\\B.ets\nNo files found\nC:\\proj\\entry\\Index.ets")
        val globRows = blocksOf(glob)
        assertEquals(listOf(listOf(toolFileKey(glob.id, 0), toolFileKey(glob.id, 1)), listOf("entry/Index.ets", "src/B.ets")), listOf(globRows.map { it.key }, globRows.map { it.text }))
        val raw = toolItem(id = "glob-2", name = "glob", text = "No files found\n\n")
        val rawBlock = blocksOf(raw).single()
        assertEquals(toolOutputKey(raw.id), rawBlock.key)
        assertEquals(listOf("No files found", SelectionJoin.BLOCK), listOf(rawBlock.text, rawBlock.join))
    }
    @Test
    fun `bash generic and output tools sanitize and gate on expansion`() {
        val bash = toolItem(id = "bash-1", name = "bash", text = "\u001B[31mred\u001B[0m\r\nsecond\rgreen\n\n", rawInput = json("command" to str("echo hi")), rawOutput = json("metadata" to json("exit" to str("2"))))
        assertTrue(toolBlocks(bash, SelectionBuildOptions(), texts).isEmpty())
        val blocks = blocksOf(bash)
        assertEquals(listOf(listOf(toolCommandKey(bash.id), toolOutputKey(bash.id)), listOf("echo hi", "red\ngreen")), listOf(blocks.map { it.key }, blocks.map { it.text }))
        val commandOnly = toolItem(id = "bash-3", name = "bash", text = "  \n", rawInput = json("command" to str("ls")))
        val commandOnlyBlock = blocksOf(commandOnly).single()
        assertEquals(listOf(toolCommandKey(commandOnly.id), "ls", SelectionJoin.BLOCK), listOf(commandOnlyBlock.key, commandOnlyBlock.text, commandOnlyBlock.join))
        val grep = toolItem(id = "grep-1", name = "grep", text = "hit line\n")
        assertEquals(listOf(toolOutputKey(grep.id), "hit line"), blocksOf(grep).single().run { listOf(key, text) })
        val fetch = toolItem(id = "fetch-1", name = "webfetch", text = "page body\n")
        val cwd = toolItem(id = "cwd-1", name = "switch_cwd", text = "/workspace\n")
        val ask = toolItem(id = "question-1", name = "question", text = "  answer  \n")
        val task = toolItem(id = "task-1", name = "task", text = "<task id=\"child\" state=\"done\"><task_result>unwrapped\n</task_result></task>")
        assertEquals(listOf("page body", "/workspace", "answer", "unwrapped"), listOf(fetch, cwd, ask, task).map { blocksOf(it).single().text })
        val runningText = "<task id=\"child\" state=\"running\"><task_result>partial</task_result></task>"
        assertTrue(blocksOf(toolItem(id = "task-2", name = "task", status = ToolCallStatus.IN_PROGRESS, text = runningText)).isEmpty())
        val generic = toolItem(id = "generic-1", name = "custom_tool", title = "Custom action", text = "main result", rawOutput = json("state" to json("output" to str("state result"), "metadata" to json("source" to str("mcp")))))
        assertEquals(GenericToolModel(generic, "custom_tool").output, blocksOf(generic).single().text)
    }
    @Test
    fun `question and ask tools project renderer output for live and snapshot raw shapes`() {
        val outputText = "User has answered your questions: \"你希望这个提示更偏哪种风格？\"=\"满意\". You can now continue with the user's answers in mind."
        val liveRaw = json("metadata" to json("answers" to JsonArray(listOf(str("满意")))), "truncated" to JsonPrimitive(false))
        val snapshotRaw = json(
            "status" to str("completed"),
            "input" to json("questions" to JsonArray(listOf(json("question" to str("你希望这个提示更偏哪种风格？"), "header" to str("风格"))))),
            "output" to str(outputText),
            "title" to str("question"),
            "metadata" to json("answers" to JsonArray(listOf(JsonArray(listOf(str("满意"))))), "truncated" to JsonPrimitive(false)),
            "time" to JsonPrimitive(1234),
        )
        listOf("question", "ask").forEach { name ->
            listOf("live" to liveRaw, "snapshot" to snapshotRaw).forEach { (shape, rawOutput) ->
                val item = toolItem(id = "$name-$shape", name = name, text = "$outputText\n", rawOutput = rawOutput)
                val rendererOutput = QuestionToolModel(item).output
                assertEquals(outputText, rendererOutput)
                assertEquals(outputText, item.outputText.trim())
                val block = blocksOf(item).single()
                assertEquals(rendererOutput, block.text)
                assertEquals(
                    listOf(toolOutputKey(item.id), item.id, outputText, SelectionJoin.BLOCK, SelectionGranularity.CHARACTER),
                    listOf(block.key, block.messageId, block.text, block.join, block.granularity),
                )
                assertTrue(blocksOf(item).none { it.key == toolCommandKey(item.id) })
                assertTrue(toolBlocks(item, SelectionBuildOptions(), texts).isEmpty())
                assertFalse(block.text.contains("\"status\":"))
                assertFalse(block.text.contains("\"output\":"))
            }
        }
    }
    @Test
    fun `same id question replacement with new native rebuilds projection cache while keeping renderer output`() {
        val outputText = "User has answered your questions: \"你希望这个提示更偏哪种风格？\"=\"满意\". You can now continue with the user's answers in mind."
        val liveRaw = json("metadata" to json("answers" to JsonArray(listOf(str("满意")))), "truncated" to JsonPrimitive(false))
        val snapshotRaw = json(
            "status" to str("completed"),
            "input" to json("questions" to JsonArray(listOf(json("question" to str("你希望这个提示更偏哪种风格？"))))),
            "output" to str(outputText),
            "title" to str("question"),
            "metadata" to json("answers" to JsonArray(listOf(JsonArray(listOf(str("满意"))))), "truncated" to JsonPrimitive(false)),
            "time" to JsonPrimitive(1234),
        )
        val live = toolItem(id = "question-replace", name = "question", text = "$outputText\n", rawOutput = liveRaw)
        val replacement = toolItem(id = "question-replace", name = "question", text = "$outputText\n", rawOutput = snapshotRaw)
        assertNotSame(live.native, replacement.native)
        val liveOutput = QuestionToolModel(live).output
        val replacementOutput = QuestionToolModel(replacement).output
        assertEquals(listOf(outputText, outputText), listOf(liveOutput, replacementOutput))
        assertEquals(listOf(liveOutput, replacementOutput), listOf(live.outputText.trim(), replacement.outputText.trim()))
        val options = cardOptions(rowsOf(listOf(live)), expandedTools = mapOf(live.id to true, "activity-batch:${live.id}" to true))
        val cache = SelectionDocumentCache()
        val first = buildSelectionDocument(rowsOf(listOf(live)), options, cache)
        assertEquals(liveOutput, first.block(toolOutputKey(live.id))!!.text)
        val second = buildSelectionDocument(rowsOf(listOf(replacement)), options, cache)
        assertNotSame(first.block(toolOutputKey(live.id)), second.block(toolOutputKey(live.id)))
        val current = second.block(toolOutputKey(live.id))!!.text
        assertEquals(replacementOutput, current)
        assertFalse(current.contains("\"output\":"))
        assertFalse(current.contains("\"status\":"))
    }
    @Test
    fun `chat session title projection and list tools`() {
        val session = chatSessionTool("cs-1", "s1", "My chat", "completed", ToolCallStatus.COMPLETED)
        val block = toolBlocks(session, SelectionBuildOptions(), texts).single()
        val prefix = "Read chat session · "
        val rendered = "${prefix}My chat · Completed"
        val zeroWidths = listOf(block.textMap.copyRangeForRenderedRange(0, "Read chat session".length), block.textMap.copyRangeForRenderedRange("Read chat session".length, prefix.length)).map { it.first == it.last }
        assertEquals(listOf(rendered.length, true, true, 0..7, 0..7), listOf(block.textMap.renderedLength, zeroWidths[0], zeroWidths[1], block.textMap.copyRangeForRenderedRange(prefix.length, prefix.length + 7), block.textMap.copyRangeForRenderedRange(0, rendered.length)))
        val running = chatSessionTool("cs-2", "s2", "Live", "running", ToolCallStatus.IN_PROGRESS)
        val custom = SelectionCardTexts(chatSessionActionOf = { runningNow, failed -> when { runningNow -> "RUN"; failed -> "FAIL"; else -> "DONE" } }, chatSessionStatusOf = { it?.uppercase() })
        val runningBlock = toolBlocks(running, SelectionBuildOptions(), custom).single()
        assertEquals(listOf("Live", "RUN · Live · RUNNING".length), listOf(runningBlock.text, runningBlock.textMap.renderedLength))
        assertTrue(toolBlocks(chatSessionTool("cs-3", "s3", "   ", null, ToolCallStatus.COMPLETED), SelectionBuildOptions(), texts).isEmpty())
        val fallbackBlock = toolBlocks(toolItem(id = "cs-4", name = "read_chat_session", title = "Named session", rawInput = json("sessionID" to str("s4"))), SelectionBuildOptions(), texts).single()
        assertEquals(listOf("Named session", "Read chat session · Named session".length), listOf(fallbackBlock.text, fallbackBlock.textMap.renderedLength))
        assertTrue(blocksOf(toolItem(id = "list-2", title = "whatever", rawOutput = json("metadata" to json("sessionIDs" to str("x"))))).isEmpty())
        assertTrue(blocksOf(toolItem(id = "list-1", name = "list_chat_sessions", text = "sessions")).isEmpty())
    }
    @Test
    fun `tool child rows system gates and subagent member rows`() {
        val pathChild = toolItem(id = "child-1", locations = listOf(ToolCallLocation(path = "C:\\proj\\entry\\Main.ets")))
        val pathBlock = toolChildBlocks(pathChild).single()
        val dirChild = toolItem(id = "child-dir", locations = listOf(ToolCallLocation(path = "src/")))
        assertEquals(listOf(childPathKey(pathChild.id), pathChild.id, SelectionBlockKind.TEXT, SelectionJoin.BLOCK), listOf(pathBlock.key, pathBlock.messageId, pathBlock.kind, pathBlock.join))
        assertEquals(listOf("entry/Main.ets", "src/"), listOf(pathBlock.text, toolChildBlocks(dirChild).single().text))
        assertEquals("  raw child text", toolChildBlocks(toolItem(id = "child-2", text = "  raw child text \n")).single().text)
        assertTrue(listOf(toolChildBlocks(toolItem(id = "child-3", text = "   \n")), systemBlocks(systemItem("sys-c", "T", "body", role = SystemRole.COMPACTION_DIVIDER)), systemBlocks(systemItem("sys-cr", "Credit", "CreditInsufficient", creditExhausted = true)), systemBlocks(systemItem("sys-cr2", "Credit", "insufficient_credit")), systemBlocks(systemItem("sys-i", "T", "body", internalOnly = true))).all { it.isEmpty() })
        val full = systemBlocks(systemItem("sys-1", " Title  ", " Detail\n"))
        assertEquals(listOf(" Title", " Detail"), full.map { it.text })
        val textOnly = systemBlocks(systemItem("sys-2", "   ", "Detail"))
        val titleOnly = systemBlocks(systemItem("sys-3", "Title", " \n "))
        assertEquals(listOf(systemTextKey("sys-2"), SelectionJoin.BLOCK, systemTitleKey("sys-3"), SelectionJoin.BLOCK), listOf(textOnly.single().key, textOnly.single().join, titleOnly.single().key, titleOnly.single().join))
        assertTrue(systemBlocks(systemItem("sys-4", "", "  ")).isEmpty())
        val parent = taskTool("sub-1", "First member")
        val child = taskTool("sub-2", "Second member")
        val group = MessageGroup(parent, children = listOf(child, toolItem(id = "read-child", name = "read"), thoughtItem("sub-thought", "ignored")))
        assertTrue(project(group).isEmpty())
        val tools = mapOf("subagents:${parent.id}" to true)
        val memberBlocks = projectGroupCards(group, opts(tools = tools), SelectionCardInputs())
        assertEquals(listOf("First member", "Second member"), memberBlocks.map { it.text })
        assertEquals(listOf("T:${parent.id}", "T:${child.id}"), subagentMemberBlocks(group, tools) { "T:${it.id}" }.map { it.text })
        val customTexts = SelectionCardTexts(subagentTitleOf = { if (it.id == child.id) "   " else "Row ${it.id}" })
        assertEquals("Row ${parent.id}", projectGroupCards(group, opts(tools = tools), SelectionCardInputs(texts = customTexts)).single().text)
    }
    @Test
    fun `promoted children single card gates process visibility and cross card copy`() {
        val user = userItem("u1", "hello")
        val system = systemItem("sys-promo", "Notice", "Detail")
        val bash = toolItem(id = "promo-bash", name = "bash", text = "output\n", rawInput = json("command" to str("echo x")))
        val thought = thoughtItem("t-promo", "promoted thought\n")
        val group = MessageGroup(agentItem("a-blank", "   "), children = listOf(user, system, bash, thought))
        val expanded = opts(tools = expandedMap(bash), thoughts = mapOf("t-promo" to true))
        val blocks = project(group, expanded)
        assertEquals(listOf(listOf(systemTitleKey("sys-promo"), systemTextKey("sys-promo"), toolCommandKey(bash.id)), listOf("Notice", "Detail", "echo x", "output", "promoted thought")), listOf(blocks.take(3).map { it.key }, blocks.map { it.text }))
        assertTrue(project(MessageGroup(agentItem("a1", "hello"), children = listOf(system))).isEmpty())
        val tool = toolItem(id = "single-tool", name = "grep", text = "hit\n")
        val single = projectSingleCard(tool, opts(tools = expandedMap(tool)), SelectionCardInputs()).single()
        assertEquals(listOf(toolOutputKey(tool.id), "hit"), listOf(single.key, single.text))
        assertTrue(projectSingleCard(tool, opts(), SelectionCardInputs()).isEmpty())
        val promoted = MessageGroup(agentItem("a-blank", "   "), children = listOf(userItem("u-child", "child question"), agentItem("a-child", "child **answer**"), systemItem("sys-child", "Notice", "Detail")))
        val promotedDoc = buildSelectionDocument(listOf(ConversationRow.Item(listOf(IndexedMessageGroup(0, promoted)))))
        assertEquals(listOf(listOf("u-child:user:body", "a-child:md:0", systemTitleKey("sys-child")), systemTextKey("sys-child"), "child question\n\nchild answer\n\nNotice\nDetail"), listOf(promotedDoc.blocks.take(3).map { it.key }, promotedDoc.blocks.last().key, promotedDoc.copyAll()))
        val items = listOf(userItem("u1", "hello"), thoughtItem("t1", "think\n\n  deeper"), bash, systemItem("sys1", "Notice", "Detail"), agentItem("a1", "final"))
        val rows = rowsOf(items)
        val processKey = rows.filterIsInstance<ConversationRow.Process>().single().let { it.activityRowId ?: it.id }
        val tools = mapOf(processKey to true, "activity-batch:t1" to true, bash.id to true)
        val crossOpts = opts(tools = tools, thoughts = mapOf("t1" to true))
        val doc = buildSelectionDocument(rows, crossOpts)
        assertEquals(listOf(listOf("u1:user:body", thoughtBodyKey("t1"), toolCommandKey(bash.id)), listOf(toolOutputKey(bash.id), systemTitleKey("sys1"), systemTextKey("sys1"), "a1:md:0"), "hello\n\nthink\n\n  deeper\n\necho x\noutput\n\nNotice\nDetail\n\nfinal"), listOf(doc.blocks.take(3).map { it.key }, doc.blocks.drop(3).map { it.key }, doc.copyAll()))
        val hiddenTools = mapOf(processKey to true, "activity-batch:t1" to true)
        assertEquals("hello\n\nthink\n\n  deeper\n\nNotice\nDetail\n\nfinal", buildSelectionDocument(rows, crossOpts.copy(expandedTools = hiddenTools)).copyAll())
        val processItems = listOf(userItem("u1", "question"), agentItem("a1", "first answer"), thoughtItem("t1", "thinking"), agentItem("a2", "final answer"))
        val rowKey = rowsOf(processItems).filterIsInstance<ConversationRow.Process>().single().let { it.activityRowId ?: it.id }
        val collapsed = documentOf(processItems)
        val expandedDoc = documentOf(processItems, options = opts(tools = mapOf(rowKey to true)))
        val expandedThought = documentOf(processItems, options = opts(tools = mapOf(rowKey to true, "activity-batch:t1" to true), thoughts = mapOf("t1" to true)))
        val expandedTexts = expandedDoc.blocks.map { it.text }
        assertTrue(collapsed.blocks.any { it.text == "final answer" } && collapsed.blocks.none { it.text == "first answer" || it.text == "thinking" } && "first answer" in expandedTexts && "thinking" !in expandedTexts && expandedThought.blocks.any { it.text == "thinking" })
    }
    @Test
    fun `decorations follow bodies folded activity keeps slots and turn changes expansion threads`() {
        val member = taskTool("sub1", "Member title", "member out")
        val items = listOf(userItem("u1", "go"), thoughtItem("t1", "think"), member, agentItem("a1", "final"))
        val rows = rowsOf(items)
        val processKey = rows.filterIsInstance<ConversationRow.Process>().single().let { it.activityRowId ?: it.id }
        val inputs = SelectionCardInputs(completionBanners = mapOf(1 to listOf(agentItem("b1", "status")), 2 to listOf(member)), turnSummarySlots = mapOf(3 to listOf(member)), turnFooters = mapOf("a1" to TurnFooterSelectionInput("turn failed", listOf(changeEntry("src/A.kt"), changeEntry("src/B.kt")), "change error", "/repo", "u1")), texts = SelectionCardTexts(subagentTitleOf = { if (it.id == member.id) "Member title" else "Banner ${it.id}" }, summaryCountTextOf = { "$it done" }, changeCardTitleOf = { "$it files" }))
        val tools = mapOf(processKey to true, "activity-batch:t1" to true, "subagents:${member.id}" to true)
        val expanded = opts(tools = tools, thoughts = mapOf("t1" to true), inputs = inputs)
        val doc = buildSelectionDocument(rows, expanded)
        assertEquals(listOf(listOf("u1:user:body", thoughtBodyKey("t1"), completionTitleKey("b1"), subagentTitleKey(member.id)), listOf(completionTitleKey(member.id), "a1:md:0", turnSummaryKey("a1"), turnErrorKey("a1")), listOf(turnChangesTitleKey("a1"), turnChangesErrorKey("a1"), turnChangesFileKey("a1", 0), turnChangesFileKey("a1", 1)), "go\n\nthink\n\nBanner b1\n\nMember title\n\nMember title\n\nfinal\n\n1 done\n\nturn failed\n\n2 files\nchange error\nsrc/A.kt\nsrc/B.kt"), listOf(doc.blocks.take(4).map { it.key }, doc.blocks.drop(4).take(4).map { it.key }, doc.blocks.takeLast(4).map { it.key }, doc.copyAll()))
        val collapsed = buildSelectionDocument(rows, expanded.copy(expandedTools = mapOf("subagents:${member.id}" to true)))
        assertTrue(collapsed.blocks.size == doc.blocks.size - 2 && collapsed.blocks.none { it.key == thoughtBodyKey("t1") } && collapsed.blocks.any { it.key == turnChangesFileKey("a1", 1) })
        val foldedRows = listOf(ConversationRow.Activity(listOf(IndexedMessageGroup(0, MessageGroup(thoughtItem("t1", "think"))))))
        val foldInputs = SelectionCardInputs(completionBanners = mapOf(0 to listOf(agentItem("b1", "status"))), texts = SelectionCardTexts(subagentTitleOf = { "Banner" }))
        buildSelectionDocument(foldedRows, opts(inputs = foldInputs))
        val expandedFold = buildSelectionDocument(foldedRows, opts(tools = mapOf("activity:t1" to true), thoughts = mapOf("t1" to true), inputs = foldInputs))
        assertEquals(listOf(thoughtBodyKey("t1"), completionTitleKey("b1")), expandedFold.blocks.map { it.key })
        val footerInputs = SelectionCardInputs(turnFooters = mapOf("a1" to TurnFooterSelectionInput(null, (0 until 5).map { changeEntry("src/$it.kt") }, null, "/repo", "u1")), texts = SelectionCardTexts(changeCardTitleOf = { "$it files" }))
        val footerRows = rowsOf(listOf(userItem("u1", "go"), agentItem("a1", "final")))
        val footerCollapsed = buildSelectionDocument(footerRows, opts(inputs = footerInputs))
        val footerExpanded = buildSelectionDocument(footerRows, opts(inputs = footerInputs.copy(turnChangesExpanded = mapOf("u1" to true))))
        assertEquals(listOf(3, 5), listOf(footerCollapsed, footerExpanded).map { doc -> doc.blocks.count { it.key.startsWith("a1:turn:changes:file:") } })
    }
    @Test
    fun `projection classifies row-oriented tool and path blocks as ROW`() {
        val bash = toolItem(id = "row-bash", name = "bash", text = "out1\nout2\n", rawInput = json("command" to str("echo hi")))
        val bashBlocks = blocksOf(bash)
        assertEquals(listOf(toolCommandKey(bash.id), toolOutputKey(bash.id)), bashBlocks.map { it.key })
        assertTrue(bashBlocks.all { it.granularity == SelectionGranularity.ROW })
        val grep = toolItem(id = "row-grep", name = "grep", text = "hit1\nhit2\n")
        assertEquals(listOf(toolOutputKey(grep.id) to SelectionGranularity.ROW), blocksOf(grep).map { it.key to it.granularity })
        val glob = toolItem(id = "row-glob", name = "glob", text = "C:\\proj\\entry\\Index.ets\nsrc\\B.ets\n")
        val globRows = blocksOf(glob)
        assertEquals(listOf(toolFileKey(glob.id, 0), toolFileKey(glob.id, 1)), globRows.map { it.key })
        assertTrue(globRows.all { it.granularity == SelectionGranularity.ROW })
        val globFallback = toolItem(id = "row-glob-fallback", name = "glob", text = "No files found\n\n")
        val globFallbackBlock = blocksOf(globFallback).single()
        assertEquals(listOf(toolOutputKey(globFallback.id), SelectionGranularity.ROW, SelectionJoin.BLOCK), listOf(globFallbackBlock.key, globFallbackBlock.granularity, globFallbackBlock.join))
        val patch = toolItem(id = "row-patch", name = "apply_patch", kind = ToolKind.EDIT) as ConversationItem.Assistant.ToolItem.FileMutation
        patch.setFileEdits(listOf(ToolEditTracker.FileEdit("src/A.kt", 2, 1)))
        val patchRows = blocksOf(patch)
        assertEquals(listOf(toolFileKey(patch.id, 0)), patchRows.map { it.key })
        assertTrue(patchRows.all { it.granularity == SelectionGranularity.ROW })
        val pathChild = toolItem(id = "row-child", locations = listOf(ToolCallLocation(path = "C:\\proj\\entry\\Main.ets")))
        val pathBlock = toolChildBlocks(pathChild).single()
        assertEquals(listOf(childPathKey(pathChild.id), SelectionGranularity.ROW), listOf(pathBlock.key, pathBlock.granularity))
        assertEquals(SelectionGranularity.CHARACTER, toolChildBlocks(toolItem(id = "char-child", text = "raw child text")).single().granularity)
        val footerInput = TurnFooterSelectionInput("turn failed", listOf(changeEntry("src/A.kt")), "change error", "/repo", "u1")
        val footer = turnFooterBlocks("a1", footerInput, mapOf("u1" to true), { "$it files" }, { null })
        assertEquals(SelectionGranularity.ROW, footer.single { it.key == turnChangesFileKey("a1", 0) }.granularity)
        assertTrue(footer.filter { it.key != turnChangesFileKey("a1", 0) }.all { it.granularity == SelectionGranularity.CHARACTER })
        val page = toolItem(id = "char-fetch", name = "webfetch", text = "page\nbody\n")
        val generic = toolItem(id = "char-generic", name = "custom_tool", text = "main result")
        val question = toolItem(id = "char-question", name = "question", text = "answer\n")
        val subagent = toolItem(id = "char-task", name = "task", text = "<task id=\"child\" state=\"done\"><task_result>unwrapped\n</task_result></task>")
        val cwd = toolItem(id = "char-cwd", name = "switch_cwd", text = "/workspace\n")
        val chat = chatSessionTool("char-chat", "s1", "My chat", "completed", ToolCallStatus.COMPLETED)
        val thought = thoughtBodyBlock("char-thought", "thinking")
        val system = systemBlocks(systemItem("char-system", "Notice", "Detail"))
        val characterBlocks = listOf(page, generic, question, subagent, cwd, chat).flatMap { blocksOf(it) } + listOfNotNull(thought) + system
        assertTrue(characterBlocks.all { it.granularity == SelectionGranularity.CHARACTER })
        val doc = documentOf(userItem("u1", "hello"), agentItem("a1", "prose\n\n```kotlin\nval x = 1\n```"))
        assertTrue(doc.blocks.all { it.granularity == SelectionGranularity.CHARACTER })
        assertTrue(doc.blocks.any { it.kind == SelectionBlockKind.CODE })
    }
    @Test
    fun `all ten tool output call sites project keys and granularity`() {
        val row = SelectionGranularity.ROW
        val character = SelectionGranularity.CHARACTER
        val bash = toolItem(id = "out-bash", name = "bash", text = "out1\nout2\n", rawInput = json("command" to str("echo hi")))
        val bashBlocks = blocksOf(bash)
        assertEquals(listOf(toolCommandKey(bash.id) to row, toolOutputKey(bash.id) to row), bashBlocks.map { it.key to it.granularity })
        assertEquals(listOf("echo hi", "out1\nout2"), bashBlocks.map { it.text })
        val glob = toolItem(id = "out-glob", name = "glob", text = "C:\\proj\\entry\\Index.ets\nsrc\\B.ets\n")
        val globBlocks = blocksOf(glob)
        assertEquals(listOf(toolFileKey(glob.id, 0) to row, toolFileKey(glob.id, 1) to row), globBlocks.map { it.key to it.granularity })
        assertEquals(listOf("entry/Index.ets", "src/B.ets"), globBlocks.map { it.text })
        val globFallback = toolItem(id = "out-glob-fallback", name = "glob", text = "No files found\n\n")
        val fallbackBlock = blocksOf(globFallback).single()
        assertEquals(listOf(toolOutputKey(globFallback.id) to row, "No files found"), listOf(fallbackBlock.key to fallbackBlock.granularity, fallbackBlock.text))
        val patch = toolItem(id = "out-patch", name = "apply_patch", kind = ToolKind.EDIT) as ConversationItem.Assistant.ToolItem.FileMutation
        patch.setFileEdits(listOf(ToolEditTracker.FileEdit("src/A.kt", 2, 1), ToolEditTracker.FileEdit("src/B.kt", 1, 0)))
        val patchBlocks = blocksOf(patch)
        assertEquals(listOf(toolFileKey(patch.id, 0) to row, toolFileKey(patch.id, 1) to row), patchBlocks.map { it.key to it.granularity })
        assertEquals(listOf("src/A.kt", "src/B.kt"), patchBlocks.map { it.text })
        val grep = toolItem(id = "out-grep", name = "grep", text = "hit1\nhit2\n")
        val grepBlock = blocksOf(grep).single()
        assertEquals(listOf(toolOutputKey(grep.id) to row, "hit1\nhit2"), listOf(grepBlock.key to grepBlock.granularity, grepBlock.text))
        val outputs = listOf(
            toolItem(id = "out-fetch", name = "webfetch", text = "page body\n") to "page body",
            toolItem(id = "out-generic", name = "custom_tool", text = "main result") to "main result",
            toolItem(id = "out-question", name = "question", text = "  answer  \n") to "answer",
            toolItem(id = "out-task", name = "task", text = "<task id=\"child\" state=\"done\"><task_result>unwrapped\n</task_result></task>") to "unwrapped",
            toolItem(id = "out-cwd", name = "switch_cwd", text = "/workspace\n") to "/workspace",
        )
        outputs.forEach { (tool, text) ->
            val outputBlocks = blocksOf(tool)
            assertEquals(listOf(toolOutputKey(tool.id) to character, text), listOf(outputBlocks.single().key to outputBlocks.single().granularity, outputBlocks.single().text))
        }
    }
    @Test
    fun `turnSummarySlots matches settled subagent anchor placement and carry over`() {
        val u1 = userItem("u1", "one")
        val u2 = userItem("u2", "two")
        val u3 = userItem("u3", "three")
        val u4 = userItem("u4", "four")
        val s1 = subagent("s1")
        val s2 = subagent("s2")
        val s2Child = subagent("s2-child")
        val s3 = subagent("s3", ToolCallStatus.IN_PROGRESS)
        val s4 = subagent("s4")
        val a1 = agentItem("a1", "done")
        val a2 = agentItem("a2", "done")
        val a3 = agentItem("a3", "done")
        val a4 = agentItem("a4", "done")
        val a5 = agentItem("a5", "done")
        val groups = listOf(MessageGroup(u1), MessageGroup(s1), MessageGroup(a1), MessageGroup(u2), MessageGroup(s2, children = listOf(s2Child)), MessageGroup(a2), MessageGroup(a3), MessageGroup(u3), MessageGroup(s3), MessageGroup(a4), MessageGroup(u4), MessageGroup(s4), MessageGroup(a5))
        val states = mapOf(s1.id to SubagentState.COMPLETED, s2.id to SubagentState.COMPLETED, s2Child.id to SubagentState.COMPLETED, s3.id to SubagentState.RUNNING, s4.id to SubagentState.COMPLETED)
        val anchors = TurnFooterAnchors(mapOf("a1" to "a1", "a3" to "a3", "a4" to "a4"), mapOf("a2" to terminal(), "a5" to terminal()))
        val slots = turnSummarySlots(groups, anchors, groups.associate { it.parent.id to it.parent }) { states[it.id] ?: SubagentState.COMPLETED }
        assertEquals(listOf(setOf(2, 5), listOf(s1), listOf(s2, s2Child)), listOf(slots.keys, slots[2], slots[5]))
    }
    @Test
    fun `turnFooterSelectionInput excludes credit exhausted blank error missing and streaming and projects ordinals decorations`() {
        val complete = agentItem("a1", "done")
        val streaming = agentItem("a2", "partial", AssistantContentState.Streaming)
        val anchors = TurnFooterAnchors(
            mapOf("complete" to "a1", "streaming" to "a2"),
            mapOf(
                "creditFlag" to TurnTerminalStatus("failed", 1, errorText = "custom credit", creditExhausted = true),
                "creditText" to TurnTerminalStatus("failed", 1, errorText = "insufficient_credit"),
                "nonCredit" to TurnTerminalStatus("failed", 1, errorText = "boom"),
                "blank" to TurnTerminalStatus("failed", 1, errorText = "   "),
            ),
        )
        val items = mapOf(complete.id to complete, streaming.id to streaming)
        fun input(id: String) = turnFooterSelectionInput(id, anchors, items, emptyMap(), emptyMap(), emptyMap(), { null }, "/repo")
        assertNull(input("missing"))
        assertNull(input("streaming"))
        assertNull(input("creditFlag")!!.errorText)
        assertNull(input("creditText")!!.errorText)
        assertEquals("boom", input("nonCredit")!!.errorText)
        assertNull(input("blank")!!.errorText)
        val footer = input("complete")!!
        assertNull(footer.errorText)
        assertTrue(footer.changes.isEmpty())
        assertEquals("/repo" to null, footer.basePath to footer.promptId)
        val prompt = userItem("u1", "prompt")
        val changes = listOf(changeEntry("src/A.kt"), changeEntry("src/B.kt"))
        val ordinalAnchors = TurnFooterAnchors(mapOf("a2" to "a2"), mapOf("a1" to terminal(), "a3" to terminal()))
        val snapshot = TurnChangeSnapshot(changes, fromTools = true, undone = true)
        fun ordinalInput(error: (String?) -> String?) = turnFooterSelectionInput("a1", ordinalAnchors, emptyMap(), mapOf("a1" to prompt), mapOf("u1" to 3), mapOf(3 to snapshot), error, "/repo")
        assertEquals(TurnFooterSelectionInput(null, changes, "change failed", "/repo", "u1"), ordinalInput { "change failed" })
        assertNull(ordinalInput { "   " }!!.changeError)
        val noChanges = turnFooterSelectionInput("a1", ordinalAnchors, emptyMap(), mapOf("a1" to prompt), mapOf("u1" to 3), emptyMap(), { "orphan" }, "/repo")
        assertNull(noChanges!!.changeError)
        val a1 = agentItem("a1", "done")
        val a2 = agentItem("a2", "done")
        val a3 = agentItem("a3", "done")
        val a4 = agentItem("a4", "done")
        val groups = listOf(MessageGroup(prompt), MessageGroup(a1), MessageGroup(a2), MessageGroup(a3))
        val footers = selectionTurnFooters(groups, TurnFooterAnchors(mapOf("a2" to "a2"), mapOf("a1" to TurnTerminalStatus("failed", 1, errorText = "boom"))), groups.associate { it.parent.id to it.parent }, mapOf("a1" to prompt, "a2" to prompt), mapOf("u1" to 0), mapOf(0 to TurnChangeSnapshot(changes, fromTools = true)), { null }, "/repo")
        assertEquals(setOf("a1", "a2"), footers.keys)
        assertEquals("boom" to null, footers["a1"]!!.errorText to footers["a2"]!!.errorText)
        assertEquals(changes to changes, footers["a1"]!!.changes to footers["a2"]!!.changes)
        val indexed = listOf(a1, a2, a3, a4).mapIndexed { index, item -> IndexedMessageGroup(index, MessageGroup(item)) }
        val row = ConversationRow.Process(indexed)
        val anchorItems = indexed.associate { it.group.parent.id to it.group.parent }
        fun anchor(anchors: TurnFooterAnchors) = processFooterAnchor(row, anchors, anchorItems)?.group?.parent?.id
        assertEquals("a3", anchor(TurnFooterAnchors(mapOf("a3" to "a3"), mapOf("a2" to terminal()))))
        assertEquals("a4", anchor(TurnFooterAnchors(mapOf("a3" to "a3"), mapOf("a2" to terminal(), "a4" to terminal()))))
        val banner = agentItem("b1", "done")
        val member = subagent("s1")
        val slotIndex = IndexedMessageGroup(2, MessageGroup(a1))
        val inputs = SelectionCardInputs(completionBanners = mapOf(2 to listOf(banner)), turnSummarySlots = mapOf(2 to listOf(member)))
        assertEquals(listOf(SelectionDecorationSlot.Banners(listOf(banner)), SelectionDecorationSlot.Summary("a1", listOf(member))), groupDecorationSlots(slotIndex, inputs))
        assertTrue(groupDecorationSlots(slotIndex, SelectionCardInputs()).isEmpty())
    }
    @Test
    fun `completion banners summary counts footer blocks order collapse undone and card text defaults`() {
        val banners = listOf(agentItem("b1", "status"), agentItem("b2", "status"), agentItem("b3", "status"))
        val titles = mapOf("b1" to "First done", "b2" to "   ", "b3" to "Third done  ")
        assertEquals(listOf("First done", "Third done"), completionBannerBlocks(banners) { titles.getValue(it.id) }.map { it.text })
        val texts = SelectionCardTexts()
        val single = turnSummaryBlock("a1", 1, texts.summaryCountTextOf)!!
        assertEquals(listOf(turnSummaryKey("a1"), "a1"), listOf(single.key, single.messageId))
        assertEquals(listOf("1 subagent", SelectionJoin.BLOCK), listOf(single.text, single.join))
        assertEquals("3 subagents", turnSummaryBlock("a1", 3, texts.summaryCountTextOf)!!.text)
        assertEquals("Rendered 2", turnSummaryBlock("a2", 2) { "Rendered $it" }!!.text)
        assertNull(turnSummaryBlock("a1", 0, texts.summaryCountTextOf))
        assertNull(turnSummaryBlock("a1", -1, texts.summaryCountTextOf))
        val id = "shared"
        val footer = turnFooterBlocks(id, TurnFooterSelectionInput("boom", listOf(changeEntry("src/A.kt")), "changed failed", "/repo", "u1"), emptyMap(), { "1 file changed" }, { null })
        val all = completionBannerBlocks(listOf(agentItem(id, "done"))) { "Banner" } + listOfNotNull(turnSummaryBlock(id, 1) { "1 subagent" }) + footer
        assertEquals(all.size, all.map { it.key }.toSet().size)
        assertEquals(listOf(completionTitleKey(id), turnSummaryKey(id), turnErrorKey(id), turnChangesTitleKey(id), turnChangesErrorKey(id), turnChangesFileKey(id, 0)), all.map { it.key })
        assertEquals("Title", texts.subagentTitleOf(agentItem("a1", "Title")))
        val input = TurnFooterSelectionInput("turn failed  \n", listOf(changeEntry("src/A.kt"), changeEntry("src/B.kt")), "change error\n", "/repo", "u1")
        val blocks = turnFooterBlocks("a1", input, emptyMap(), { "$it files changed" }, { null })
        assertEquals(listOf(turnErrorKey("a1"), turnChangesTitleKey("a1"), turnChangesErrorKey("a1"), turnChangesFileKey("a1", 0), turnChangesFileKey("a1", 1)), blocks.map { it.key })
        val errorOnly = turnFooterBlocks("a1", input.copy(changes = emptyList(), changeError = null), emptyMap(), { "$it files changed" }, { null })
        assertEquals(listOf(turnErrorKey("a1")), errorOnly.map { it.key })
        assertEquals("turn failed", errorOnly.single().text)
        assertTrue(turnFooterBlocks("a1", TurnFooterSelectionInput(null, emptyList(), null, "/repo", null), emptyMap(), { "$it files changed" }, { null }).isEmpty())
        val collapsedInput = TurnFooterSelectionInput(null, (0 until 5).map { changeEntry("src/$it.kt") }, null, "/repo", "u1")
        fun rows(expanded: Map<String, Boolean>) = turnFooterBlocks("a1", collapsedInput, expanded, { "$it files changed" }, { null })
        assertTrue(rows(emptyMap()).none { it.text.contains("Show") || it.text.contains("more") })
        assertTrue(rows(mapOf("u1" to true)).none { it.text.contains("Collapse") || it.text.contains("Show") })
        val undone = turnFooterBlocks("a1", TurnFooterSelectionInput(null, listOf(changeEntry("src/Main.ets", 7, 3), changeEntry("src/Other.ets", 2, 1)), null, "/repo", "u1"), emptyMap(), { "$it files changed" }, { null })
        val copy = SelectionDocument(undone).copyAll()
        listOf("+7", "-3", "+2", "-1", "Revert", "Redo", "View").forEach { assertTrue("unexpected $it", !copy.contains(it)) }
    }
    @Test
    fun `streaming append completion eviction replacement and equal text instance rebuild conservatively`() {
        val items = (0 until 4).map { agentItem("a$it", "# Title $it\n\nBody **bold** $it") }
        val parse = CountingParse()
        val cache = SelectionDocumentCache()
        val first = documentOf(items, cache = cache, parse = parse::parse)
        assertEquals(4, parse.calls)
        var current = items
        repeat(3) { chunk ->
            current = current.toMutableList().also { it[3] = agentItem("a3", it[3].text + "\n\nappended chunk $chunk", AssistantContentState.Streaming) }
            val next = documentOf(current, cache = cache, parse = parse::parse)
            assertEquals(4 + chunk + 1, parse.calls)
            assertTrue(next.blocks.any { it.messageId == "a3" && it.text.contains("appended chunk $chunk") })
        }
        val finalDoc = documentOf(current, cache = cache, parse = parse::parse)
        assertEquals(7, parse.calls)
        for (index in 0 until 3) {
            val oldBlocks = first.blocks.filter { it.messageId == "a$index" }
            val newBlocks = finalDoc.blocks.filter { it.messageId == "a$index" }
            assertEquals(oldBlocks.size, newBlocks.size)
            oldBlocks.indices.forEach { assertSame(oldBlocks[it], newBlocks[it]) }
        }
        val stable = agentItem("a0", "stable text")
        val parse2 = CountingParse()
        val cache2 = SelectionDocumentCache()
        val firstSoft = documentOf(listOf(stable, agentItem("a1", "line1\nline2", AssistantContentState.Streaming)), cache = cache2, parse = parse2::parse)
        assertEquals(2, parse2.calls)
        assertEquals("line1\nline2", firstSoft.block("a1:md:0")!!.text)
        val completed = documentOf(listOf(stable, agentItem("a1", "line1\nline2", AssistantContentState.Completed)), cache = cache2, parse = parse2::parse)
        assertEquals(3, parse2.calls)
        assertEquals("line1 line2", completed.block("a1:md:0")!!.text)
        assertSame(firstSoft.block("a0:md:0"), completed.block("a0:md:0"))
        val evictItems = listOf(agentItem("a0", "first"), agentItem("a1", "second"), agentItem("a2", "third"))
        val evictParse = CountingParse()
        val evictCache = SelectionDocumentCache()
        val evictFirst = documentOf(evictItems, cache = evictCache, parse = evictParse::parse)
        assertEquals(3, evictParse.calls)
        val remaining = documentOf(listOf(evictItems[0], evictItems[2]), cache = evictCache, parse = evictParse::parse)
        assertEquals(listOf(3, null, listOf("a0:md:0", "a2:md:0")), listOf(evictParse.calls, remaining.block("a1:md:0"), remaining.blocks.map { it.key }))
        assertSame(evictFirst.block("a0:md:0"), remaining.block("a0:md:0"))
        assertSame(evictFirst.block("a2:md:0"), remaining.block("a2:md:0"))
        val restored = documentOf(evictItems, cache = evictCache, parse = evictParse::parse)
        assertEquals(4, evictParse.calls)
        assertNotSame(evictFirst.block("a1:md:0"), restored.block("a1:md:0"))
        assertSame(remaining.block("a0:md:0"), restored.block("a0:md:0"))
        val fresh = CountingParse()
        documentOf(evictItems, cache = SelectionDocumentCache(), parse = fresh::parse)
        documentOf(evictItems, cache = SelectionDocumentCache(), parse = fresh::parse)
        assertEquals(6, fresh.calls)
        val text = "# Title"
        val equalParse = CountingParse()
        val equalCache = SelectionDocumentCache()
        val equalFirst = documentOf(listOf(agentItem("a0", text)), cache = equalCache, parse = equalParse::parse)
        val equalSecond = documentOf(listOf(agentItem("a0", String(text.toCharArray()))), cache = equalCache, parse = equalParse::parse)
        assertEquals(2, equalParse.calls)
        assertEquals(equalFirst.blocks.map { it.key to it.text }, equalSecond.blocks.map { it.key to it.text })
        val replaced = documentOf(listOf(agentItem("a0", "completely different")), cache = equalCache, parse = equalParse::parse)
        assertEquals(listOf(3, "completely different"), listOf(equalParse.calls, replaced.block("a0:md:0")!!.text))
        val user = userItem("u1", "hello")
        val chatParse = CountingParse()
        val chatCache = SelectionDocumentCache()
        val chatFirst = documentOf(listOf(user, agentItem("a1", "answer", AssistantContentState.Streaming)), cache = chatCache, parse = chatParse::parse)
        assertEquals(1, chatParse.calls)
        val chatSecond = documentOf(listOf(user, agentItem("a1", "answer more", AssistantContentState.Streaming)), cache = chatCache, parse = chatParse::parse)
        assertEquals(listOf(2, "hello", "answer more"), listOf(chatParse.calls, chatSecond.block("u1:user:body")!!.text, chatSecond.block("a1:md:0")!!.text))
        assertEquals(chatFirst.block("u1:user:body")!!.text, chatSecond.block("u1:user:body")!!.text)
    }
    @Test
    fun `details image and math option lookups invalidate affected messages keep recorded lookups and evict after cleanup`() {
        val markdown = "<details>\n<summary>More</summary>\n\ninside\n</details>"
        val parsed = parseMarkdownDocumentBlocks(markdown)
        val detailsKey = MarkdownSelectionKeys(parsed, "a1", "a1").detailsKeyOf(parsed.single() as MarkdownBlockNode.Details)
        val items = listOf(agentItem("a0", "plain"), agentItem("a1", markdown))
        val parse = CountingParse()
        val cache = SelectionDocumentCache()
        val first = documentOf(items, cache = cache, parse = parse::parse)
        assertEquals(2, parse.calls)
        val unrelated = documentOf(items, SelectionBuildOptions(detailsExpanded = mapOf("not-queried" to true)), cache, parse::parse)
        assertEquals(2, parse.calls)
        listOf("a0:md:0", "a1:md:0").forEach { assertSame(first.block(it), unrelated.block(it)) }
        val expandedOptions = SelectionBuildOptions(detailsExpanded = mapOf(detailsKey to true))
        val expanded = documentOf(items, expandedOptions, cache, parse::parse)
        assertEquals(3, parse.calls)
        assertTrue(expanded.blocks.any { it.messageId == "a1" && it.text == "inside" })
        assertSame(first.block("a0:md:0"), expanded.block("a0:md:0"))
        assertNotSame(first.block("a1:md:0"), expanded.block("a1:md:0"))
        documentOf(items, expandedOptions, cache, parse::parse)
        assertEquals(3, parse.calls)
        val collapsed = documentOf(items, cache = cache, parse = parse::parse)
        assertEquals(listOf(4, false), listOf(parse.calls, collapsed.blocks.any { it.text == "inside" }))
        val media = listOf(agentItem("a0", "plain"), agentItem("a1", "![alt](/repo/pic.png)"), agentItem("a2", "\$\$\nx^2\n\$\$"), agentItem("a3", "inline \$bad\$"))
        val mediaParse = CountingParse()
        val mediaCache = SelectionDocumentCache()
        val firstMedia = documentOf(media, cache = mediaCache, parse = mediaParse::parse)
        assertEquals(4, mediaParse.calls)
        val updated = documentOf(media, SelectionBuildOptions(imageText = { _, _ -> "pic.png" }, blockMathFailed = { _, _ -> true }, inlineMathFailed = { it == "bad" }), mediaCache, mediaParse::parse)
        assertEquals(7, mediaParse.calls)
        assertSame(firstMedia.block("a0:md:0"), updated.block("a0:md:0"))
        assertEquals(listOf("pic.png", "\$\$x^2\$\$", "inline \$bad\$"), listOf("a1:md:0", "a2:md:0", "a3:md:0").map { updated.block(it)!!.text })
        val imageOnly = documentOf(media, SelectionBuildOptions(imageText = { _, _ -> "other.png" }), mediaCache, mediaParse::parse)
        assertEquals(listOf(10, "other.png", "x^2", "inline bad"), listOf(mediaParse.calls, imageOnly.block("a1:md:0")!!.text, imageOnly.block("a2:md:0")!!.text, imageOnly.block("a3:md:0")!!.text))
        val retainedItems = listOf(agentItem("a0", "plain"), agentItem("a1", markdown), agentItem("a2", "![alt](/repo/pic.png)"), agentItem("a3", "\$\$\nx^2\n\$\$\n\ninline \$bad\$"))
        val retainedParse = CountingParse()
        val retainedCache = SelectionDocumentCache()
        val options = SelectionBuildOptions(detailsExpanded = mapOf(detailsKey to true), imageText = { _, image -> image.source }, blockMathFailed = { _, _ -> true }, inlineMathFailed = { it == "bad" })
        val retainedFirst = documentOf(retainedItems, options, retainedCache, retainedParse::parse)
        assertEquals(4, retainedParse.calls)
        assertEquals(listOf("inside", "/repo/pic.png", "\$\$x^2\$\$", "inline \$bad\$"), listOf("a1:md:0.0", "a2:md:0", "a3:md:0", "a3:md:1").map { retainedFirst.block(it)!!.text })
        val same = documentOf(retainedItems, options, retainedCache, retainedParse::parse)
        assertEquals(4, retainedParse.calls)
        listOf("a0:md:0", "a1:md:0", "a1:md:0.0", "a2:md:0", "a3:md:0", "a3:md:1").forEach { assertSame(retainedFirst.block(it), same.block(it)) }
        val renamed = options.copy(imageText = { _, _ -> "other" })
        val changedImage = documentOf(retainedItems, renamed, retainedCache, retainedParse::parse)
        assertEquals(5, retainedParse.calls)
        listOf("a0:md:0", "a1:md:0.0", "a3:md:0").forEach { assertSame(retainedFirst.block(it), changedImage.block(it)) }
        assertEquals("other", changedImage.block("a2:md:0")!!.text)
        val retained = documentOf(listOf(retainedItems[0], retainedItems[2]), renamed, retainedCache, retainedParse::parse)
        assertEquals(5, retainedParse.calls)
        listOf("a0:md:0", "a2:md:0").forEach { assertSame(changedImage.block(it), retained.block(it)) }
        val restoredDoc = documentOf(retainedItems, renamed, retainedCache, retainedParse::parse)
        assertEquals(7, retainedParse.calls)
        listOf("a1:md:0", "a3:md:0").forEach { assertNotSame(changedImage.block(it), restoredDoc.block(it)) }
        documentOf(retainedItems, renamed, SelectionDocumentCache(), retainedParse::parse)
        assertEquals(11, retainedParse.calls)
        val cardInput = TurnFooterSelectionInput(null, listOf(changeEntry("src/A.kt")), null, "/repo", "p1")
        val cardRows = rowsOf(listOf(agentItem("c1", "answer")))
        val rendered = mutableMapOf(turnChangesFileKey("c1", 0) to "src/…A.kt")
        val cachedCardOptions = cardOptions(cardRows, cardInputs = SelectionCardInputs(turnFooters = mapOf("c1" to cardInput))).copy(renderedText = rendered::get)
        val cardCache = SelectionDocumentCache()
        val cardParse = CountingParse()
        val firstCard = buildSelectionDocument(cardRows, cachedCardOptions, cardCache, cardParse::parse)
        val sameCard = buildSelectionDocument(cardRows, cachedCardOptions, cardCache, cardParse::parse)
        listOf("c1:md:0", turnChangesFileKey("c1", 0)).forEach { assertSame(firstCard.block(it), sameCard.block(it)) }
        rendered[turnChangesFileKey("c1", 0)] = "A.kt"
        val changedCard = buildSelectionDocument(cardRows, cachedCardOptions, cardCache, cardParse::parse)
        assertSame(firstCard.block("c1:md:0"), changedCard.block("c1:md:0"))
        assertEquals(listOf(false, "A.kt".length), listOf(firstCard.block(turnChangesFileKey("c1", 0)) === changedCard.block(turnChangesFileKey("c1", 0)), changedCard.block(turnChangesFileKey("c1", 0))!!.textMap.renderedLength))
        val noFooter = buildSelectionDocument(cardRows, cachedCardOptions.copy(cardInputs = SelectionCardInputs()), cardCache, cardParse::parse)
        assertNull(noFooter.block(turnChangesFileKey("c1", 0)))
        val restoredCard = buildSelectionDocument(cardRows, cachedCardOptions, cardCache, cardParse::parse)
        assertNotSame(changedCard.block(turnChangesFileKey("c1", 0)), restoredCard.block(turnChangesFileKey("c1", 0)))
        val clearedCard = buildSelectionDocument(cardRows, cachedCardOptions, SelectionDocumentCache(), cardParse::parse)
        listOf("c1:md:0", turnChangesFileKey("c1", 0)).forEach { assertNotSame(restoredCard.block(it), clearedCard.block(it)) }
        assertEquals(2, cardParse.calls)
    }
    @Test
    fun `tool card cache reuses same native reference and rebuilds on copy replacement`() {
        val tool = toolItem(id = "native-id", name = "bash", text = "before\n", rawInput = json("command" to str("echo before")))
        val options = cardOptions(rowsOf(listOf(tool)), expandedTools = expandedMap(tool) + mapOf("activity-batch:${tool.id}" to true))
        val cache = SelectionDocumentCache()
        val first = buildSelectionDocument(rowsOf(listOf(tool)), options, cache)
        val stable = buildSelectionDocument(rowsOf(listOf(tool)), options, cache)
        assertSame(first.block(toolOutputKey(tool.id)), stable.block(toolOutputKey(tool.id)))
        assertEquals(listOf("echo before", "before"), listOf(first.block(toolCommandKey(tool.id))!!.text, first.block(toolOutputKey(tool.id))!!.text))
        val originalNative = tool.native
        val updatedNative = originalNative.copy(content = toolItem(id = tool.id, name = "bash", text = "after").native.content)
        assertNotSame(originalNative, updatedNative)
        tool.updateNative(updatedNative)
        assertSame(updatedNative, tool.native)
        val updated = buildSelectionDocument(rowsOf(listOf(tool)), options, cache)
        assertNotSame(first.block(toolOutputKey(tool.id)), updated.block(toolOutputKey(tool.id)))
        assertNotSame(stable.block(toolOutputKey(tool.id)), updated.block(toolOutputKey(tool.id)))
        assertEquals(listOf("before", "after"), listOf(first.block(toolOutputKey(tool.id))!!.text, updated.block(toolOutputKey(tool.id))!!.text))
        assertEquals("echo before", updated.block(toolCommandKey(tool.id))!!.text)
    }
    @Test
    fun `card entries reuse unchanged cards and rebuild only the changed card`() {
        val thought = thoughtItem("t1", "first")
        val bash = toolItem(id = "b1", name = "bash", text = "out")
        val other = thoughtItem("t2", "second")
        val system = systemItem("s1", "Title", "Detail")
        val items = listOf(thought, bash, other, system, agentItem("a1", "final"))
        val options = cardOptions(rowsOf(items), expandedTools = mapOf("activity-batch:t1" to true, "tool-b1" to true), expandedThoughts = mapOf("t1" to true, "t2" to true))
        val cache = SelectionDocumentCache()
        val first = buildSelectionDocument(rowsOf(items), options, cache)
        val second = buildSelectionDocument(rowsOf(items), options, cache)
        listOf(thoughtBodyKey("t1"), thoughtBodyKey("t2"), toolOutputKey("tool-b1"), systemTitleKey("s1"), systemTextKey("s1"), "a1:md:0").forEach { assertSame(first.block(it), second.block(it)) }
        thought.appendText(" more")
        val appended = buildSelectionDocument(rowsOf(items), options, cache)
        assertEquals("first more", appended.block(thoughtBodyKey("t1"))!!.text)
        assertNotSame(second.block(thoughtBodyKey("t1")), appended.block(thoughtBodyKey("t1")))
        listOf(thoughtBodyKey("t2"), toolOutputKey("tool-b1"), "a1:md:0").forEach { assertSame(second.block(it), appended.block(it)) }
        bash.native = toolItem(id = "b1", name = "bash", text = "changed").native
        val replaced = buildSelectionDocument(rowsOf(items), options, cache)
        assertEquals("changed", replaced.block(toolOutputKey("tool-b1"))!!.text)
        assertNotSame(appended.block(toolOutputKey("tool-b1")), replaced.block(toolOutputKey("tool-b1")))
        listOf(thoughtBodyKey("t1"), systemTitleKey("s1")).forEach { assertSame(appended.block(it), replaced.block(it)) }
        val collapsed = buildSelectionDocument(rowsOf(items), options.copy(expandedThoughts = emptyMap()), cache)
        assertNull(collapsed.block(thoughtBodyKey("t1")))
        assertSame(replaced.block(toolOutputKey("tool-b1")), collapsed.block(toolOutputKey("tool-b1")))
        val reexpanded = buildSelectionDocument(rowsOf(items), options, cache)
        assertEquals("first more", reexpanded.block(thoughtBodyKey("t1"))!!.text)
        assertNotSame(replaced.block(thoughtBodyKey("t1")), reexpanded.block(thoughtBodyKey("t1")))
        thought.setState(AssistantContentState.Streaming)
        val streaming = buildSelectionDocument(rowsOf(items), options, cache)
        assertNotSame(reexpanded.block(thoughtBodyKey("t1")), streaming.block(thoughtBodyKey("t1")))
    }

    private val texts = SelectionCardTexts()
    private fun opts(tools: Map<String, Boolean> = emptyMap(), thoughts: Map<String, Boolean> = emptyMap(), inputs: SelectionCardInputs = SelectionCardInputs()) = SelectionBuildOptions(expandedTools = tools, expandedThoughts = thoughts, cardInputs = inputs)
    private fun project(group: MessageGroup, options: SelectionBuildOptions = opts()) = projectGroupCards(group, options, SelectionCardInputs())
    private fun expandedMap(vararg tools: ToolItem) = tools.associate { it.id to true }
    private fun blocksOf(tool: ToolItem) = toolBlocks(tool, opts(tools = expandedMap(tool)), texts)
    private fun taskTool(id: String, description: String, text: String = "output") = toolItem(id = id, name = "task", text = text, rawInput = json("description" to str(description)))
    private fun chatSessionTool(id: String, sessionId: String, title: String?, status: String?, callStatus: ToolCallStatus): ToolItem {
        val metadata = listOfNotNull(title?.let { "title" to str(it) }, status?.let { "status" to str(it) }).toMap()
        return toolItem(id = id, name = "read_chat_session", title = "read_chat_session", status = callStatus, rawInput = json("sessionID" to str(sessionId)), rawOutput = json("metadata" to JsonObject(metadata)))
    }
    private fun str(value: String) = JsonPrimitive(value)
    private fun json(vararg pairs: Pair<String, JsonElement>) = JsonObject(mapOf(*pairs))
    private fun subagent(id: String, status: ToolCallStatus = ToolCallStatus.COMPLETED) = toolItem(id = id, name = "task", title = id, kind = ToolKind.THINK, status = status, text = "")
    private fun terminal(): TurnTerminalStatus = TurnTerminalStatus("failed", 1)
}
