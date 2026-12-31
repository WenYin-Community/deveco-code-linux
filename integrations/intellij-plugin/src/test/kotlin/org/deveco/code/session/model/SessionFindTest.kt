package org.deveco.code.session.model

import com.agentclientprotocol.model.ContentBlock
import com.agentclientprotocol.model.SessionUpdate
import com.agentclientprotocol.model.ToolCallContent
import com.agentclientprotocol.model.ToolCallId
import com.agentclientprotocol.model.ToolKind
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.deveco.code.session.model.conversation.AssistantContentState
import org.deveco.code.session.model.conversation.ConversationInput
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.ConversationRow
import org.deveco.code.session.model.conversation.MessageGroup
import org.deveco.code.session.model.conversation.conversationRows
import org.deveco.code.session.model.conversation.promptAnchorsByGroupId
import org.deveco.code.session.model.conversation.turnFooterAnchors
import org.deveco.code.session.model.prompt.Prompt
import org.deveco.code.session.model.prompt.PromptPart
import org.deveco.code.session.panel.ChangeEntry
import org.deveco.code.session.panel.ChangeStatus
import org.deveco.code.session.panel.TurnChangeSnapshot
import org.deveco.code.session.tool.ToolEditTracker
import org.deveco.code.session.ui.AgentProcessSection
import org.deveco.code.session.ui.activityBatchKey
import org.deveco.code.session.ui.agentProcessSections
import org.deveco.code.session.ui.markdown.MarkdownBlockNode
import org.deveco.code.session.ui.markdown.MarkdownDocumentParser
import org.deveco.code.session.ui.markdown.MarkdownRunOrdinals
import org.deveco.code.session.ui.messages.tool.ToolItemTestFactory
import org.deveco.code.session.ui.sessionFindDecorations
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Search matching follows the rows and folds the transcript actually paints. */
internal class SessionFindTest {
    // The renderers dispatch on _meta.toolName, so a fixture without it falls
    // into the generic card and would not match what the page actually shows.
    private fun toolName(name: String) = buildJsonObject { put("toolName", name) }

    private fun rowsOf(vararg groups: MessageGroup): List<ConversationRow> = conversationRows(groups.toList())

    private fun List<ConversationRow>.process(): ConversationRow.Process =
        filterIsInstance<ConversationRow.Process>().single()

    private fun ConversationRow.Process.expandedKeys(): Map<String, Boolean> = buildMap {
        put(activityRowId ?: id, true)
        agentProcessSections(activityGroups)
            .filterIsInstance<AgentProcessSection.Batch>()
            .forEach { put(activityBatchKey(it.groups), true) }
    }

    private fun bash(id: String, output: String) = MessageGroup(
        ConversationItem.tool(
            ConversationItem.Assistant.ToolItem.Shell(
                SessionUpdate.ToolCall(
                    toolCallId = ToolCallId(id),
                    title = "Bash",
                    kind = ToolKind.EXECUTE,
                    content = listOf(ToolCallContent.Content(ContentBlock.Text(output))),
                    rawInput = buildJsonObject { put("command", "echo hi") },
                    _meta = toolName("bash"),
                ),
            ),
        ),
    )

    private fun find(
        rows: List<ConversationRow>,
        query: String,
        thoughts: Map<String, Boolean> = emptyMap(),
        tools: Map<String, Boolean> = emptyMap(),
        defaultExpandedProcesses: Set<String> = emptySet(),
        inheritedActivityExpansion: Map<String, Boolean> = emptyMap(),
    ) = findSessionMatches(
        rows,
        query,
        thoughts,
        tools,
        defaultExpandedProcesses = defaultExpandedProcesses,
        inheritedActivityExpansion = inheritedActivityExpansion,
    )

    @Test
    fun `a collapsed process hides activity but keeps its final body searchable`() {
        val rows = rowsOf(
            MessageGroup(ConversationItem.user("u1", "Hello world")),
            bash("1", "world output"),
            MessageGroup(ConversationItem.agent("a1", "World final")),
        )

        val matches = find(rows, "WORLD")

        assertEquals(listOf("u1", "a1"), matches.map { it.itemId })
    }

    @Test
    fun `an expanded process exposes reasoning only after the reasoning is expanded`() {
        val rows = rowsOf(
            MessageGroup(ConversationItem.user("u1", "prompt")),
            MessageGroup(
                ConversationItem.thought(
                    "t1",
                    "Header line\nworld reasoning",
                    state = AssistantContentState.Completed,
                ),
            ),
        )
        val keys = rows.process().expandedKeys()

        assertTrue(find(rows, "Header", tools = keys).any { it.itemId == "t1" })
        assertTrue(find(rows, "world", tools = keys).none { it.itemId == "t1" })
        assertTrue(find(rows, "world", thoughts = mapOf("t1" to true), tools = keys).any { it.itemId == "t1" })
    }

    @Test
    fun `a tool body is searched only while its fold is expanded`() {
        val rows = rowsOf(
            MessageGroup(ConversationItem.user("u1", "prompt")),
            bash("2", "run world command"),
        )
        val process = rows.process()
        val processKey = process.activityRowId ?: process.id
        val keys = process.expandedKeys()

        assertTrue(find(rows, "world").none { it.itemId == "tool-2" })
        assertTrue(
            "a default-expanded process still draws its batch collapsed",
            find(rows, "world", defaultExpandedProcesses = setOf(processKey)).none { it.itemId == "tool-2" },
        )
        assertTrue(find(rows, "world", tools = keys).none { it.itemId == "tool-2" })
        assertTrue(find(rows, "world", tools = keys + ("tool-2" to true)).any { it.itemId == "tool-2" })
    }

    @Test
    fun `an inherited expanded activity row is searched like the list draws`() {
        val rows = conversationRows(
            listOf(
                MessageGroup(ConversationItem.user("u1", "prompt")),
                MessageGroup(ConversationItem.thought("t1", "world reasoning")),
            ),
            expandedTurnStartIndex = 0,
        )
        val activity = rows.filterIsInstance<ConversationRow.Activity>().single()

        assertTrue(find(rows, "world", thoughts = mapOf("t1" to true)).none { it.itemId == "t1" })
        assertTrue(
            find(
                rows,
                "world",
                thoughts = mapOf("t1" to true),
                inheritedActivityExpansion = mapOf(activity.id to true),
            ).any { it.itemId == "t1" },
        )
    }

    @Test
    fun `a collapsed subagent block hides its per-subagent titles`() {
        val rows = rowsOf(
            MessageGroup(ConversationItem.user("u1", "prompt")),
            MessageGroup(
                ConversationItem.tool(
                    ConversationItem.Assistant.ToolItem.Subagent(
                        SessionUpdate.ToolCall(
                            toolCallId = ToolCallId("3"),
                            title = "Task",
                            kind = ToolKind.THINK,
                            content = emptyList(),
                            rawInput = buildJsonObject { put("description", "world survey") },
                            _meta = toolName("task"),
                        ),
                    ),
                ),
            ),
        )
        val keys = rows.process().expandedKeys()

        assertTrue(find(rows, "world", tools = keys).none { it.itemId == "tool-3" })
        assertTrue(
            find(rows, "world", tools = keys + ("subagents:tool-3" to true)).any { it.itemId == "tool-3" },
        )
    }

    @Test
    fun `fenced code body is searched with the painter key and occurrence ordinals`() {
        val markdown = "intro\n```\nworld in code\nworld again\n```\n\nafter"
        val rows = rowsOf(MessageGroup(ConversationItem.agent("a2", markdown)))
        val blocks = MarkdownDocumentParser.parse(markdown)
        val code = blocks.filterIsInstance<MarkdownBlockNode.CodeBlock>().single()
        val painter = MarkdownRunOrdinals(blocks)

        val matches = find(rows, "world")

        assertEquals(2, matches.size)
        assertEquals(setOf(painter.codeKeyOf(code)), matches.map { it.runKey }.toSet())
        assertEquals(listOf(0, 1), matches.map { it.ordinal })
    }

    @Test
    fun `identical fenced code blocks keep distinct painter run keys`() {
        val markdown = "```\nworld\n```\n\n```\nworld\n```"
        val rows = rowsOf(MessageGroup(ConversationItem.agent("a2", markdown)))

        val matches = find(rows, "world")

        assertEquals(2, matches.size)
        assertEquals(2, matches.map { it.runKey }.toSet().size)
    }

    @Test
    fun `html block searches only the text the renderer paints`() {
        val markdown = "<div>\nvisible world\n</div>"
        val rows = rowsOf(MessageGroup(ConversationItem.agent("a2", markdown)))
        val blocks = MarkdownDocumentParser.parse(markdown)
        val html = blocks.filterIsInstance<MarkdownBlockNode.HtmlBlock>().single()
        val painter = MarkdownRunOrdinals(blocks)

        val matches = find(rows, "world")

        assertEquals(1, matches.size)
        assertEquals(painter.htmlKeyOf(html), matches.single().runKey)
        assertTrue(find(rows, "div").isEmpty())
    }

    @Test
    fun `a local file link is searchable by its painted file name`() {
        val rows = rowsOf(
            MessageGroup(
                ConversationItem.agent("a3", "see [src/main/Foo.ets](src/main/Foo.ets)"),
            ),
        )

        assertEquals(1, find(rows, "Foo.ets").size)
    }

    @Test
    fun `an expanded bash body still counts its command once`() {
        val rows = rowsOf(
            MessageGroup(ConversationItem.user("u1", "prompt")),
            bash("2", "run output"),
        )
        val keys = rows.process().expandedKeys()

        val collapsed = find(rows, "echo", tools = keys)
        val expanded = find(rows, "echo", tools = keys + ("tool-2" to true))

        assertEquals(1, collapsed.count { it.itemId == "tool-2" })
        assertEquals(1, expanded.count { it.itemId == "tool-2" })
        assertEquals(SESSION_FIND_TOOL_DETAIL_RUN, expanded.single { it.itemId == "tool-2" }.runKey)
        assertEquals(1, find(rows, "$", tools = keys + ("tool-2" to true)).size)
        assertTrue(find(rows, "$", tools = keys).isEmpty())
    }

    @Test
    fun `collapsed markdown details hide body text until expanded`() {
        val markdown = """
            <details>
            <summary>Visible summary</summary>

            hidden body word
            </details>
        """.trimIndent()
        val rows = rowsOf(MessageGroup(ConversationItem.agent("a9", markdown)))
        val blocks = MarkdownDocumentParser.parse(markdown)
        val details = blocks.single() as MarkdownBlockNode.Details
        val detailsKey = MarkdownRunOrdinals(blocks, "a9").detailsKeyOf(details)

        assertEquals(1, find(rows, "summary").size)
        assertTrue(find(rows, "hidden").isEmpty())
        assertEquals(
            1,
            findSessionMatches(
                rows,
                "hidden",
                emptyMap(),
                emptyMap(),
                expandedMarkdownDetails = mapOf(detailsKey to true),
            ).size,
        )
    }

    @Test
    fun `collapsed markdown details hide fenced code until expanded`() {
        val markdown = """
            <details>
            <summary>Visible summary</summary>

            ```text
            hidden world
            ```
            </details>
        """.trimIndent()
        val rows = rowsOf(MessageGroup(ConversationItem.agent("a9", markdown)))
        val blocks = MarkdownDocumentParser.parse(markdown)
        val details = blocks.single() as MarkdownBlockNode.Details
        val detailsKey = MarkdownRunOrdinals(blocks, "a9").detailsKeyOf(details)

        assertTrue(find(rows, "world").isEmpty())
        assertEquals(
            1,
            findSessionMatches(
                rows,
                "world",
                emptyMap(),
                emptyMap(),
                expandedMarkdownDetails = mapOf(detailsKey to true),
            ).size,
        )
    }

    @Test
    fun `inactive painter skips run keys while keeping details keys identical`() {
        val markdown = """
            <details>
            <summary>Visible summary</summary>

            hidden body text
            </details>
        """.trimIndent()
        val blocks = MarkdownDocumentParser.parse(markdown)
        val details = blocks.single() as MarkdownBlockNode.Details
        val active = MarkdownRunOrdinals(blocks, "a9")
        val inactive = MarkdownRunOrdinals(blocks, "a9", collectRuns = false)

        assertTrue(inactive.runs.isEmpty())
        assertEquals(active.detailsKeyOf(details), inactive.detailsKeyOf(details))
        assertEquals("", inactive.keyOf(details.summary))
    }

    @Test
    fun `a multi-file edit matches its painted count instead of the first path`() {
        val item = ToolItemTestFactory.create(
            id = "edit-many",
            name = "edit",
            rawInput = buildJsonObject { put("filePath", "src/first.ets") },
        ) as ConversationItem.Assistant.ToolItem.FileMutation
        item.setFileEdits(
            listOf(
                ToolEditTracker.FileEdit(path = "src/first.ets", additions = 1, deletions = 0),
                ToolEditTracker.FileEdit(path = "src/second.ets", additions = 1, deletions = 0),
            ),
        )
        val rows = rowsOf(
            MessageGroup(ConversationItem.user("u1", "prompt")),
            MessageGroup(ConversationItem.tool(item)),
        )
        val keys = rows.process().expandedKeys()

        assertTrue(find(rows, "first.ets", tools = keys).isEmpty())
        assertTrue(find(rows, "second.ets", tools = keys).isEmpty())

        val expanded = find(rows, "second.ets", tools = keys + ("tool-edit-many" to true))

        assertEquals(1, expanded.size)
        assertEquals(sessionFindIndexedRun(SESSION_FIND_TOOL_ROW_RUN, 1), expanded.single().runKey)
    }

    @Test
    fun `expanded apply patch rows expose their full paths`() {
        val item = ToolItemTestFactory.create(
            id = "patch-many",
            name = "apply_patch",
            rawInput = buildJsonObject { put("filePath", "src/first.ets") },
        ) as ConversationItem.Assistant.ToolItem.FileMutation
        item.setFileEdits(
            listOf(
                ToolEditTracker.FileEdit(path = "src/first.ets", additions = 1, deletions = 0),
                ToolEditTracker.FileEdit(path = "src/second.ets", additions = 1, deletions = 0),
            ),
        )
        val rows = rowsOf(
            MessageGroup(ConversationItem.user("u1", "prompt")),
            MessageGroup(ConversationItem.tool(item)),
        )
        val keys = rows.process().expandedKeys()

        assertTrue(find(rows, "second.ets", tools = keys).isEmpty())
        val expanded = find(rows, "second.ets", tools = keys + ("tool-patch-many" to true))

        assertEquals(1, expanded.size)
        assertEquals(sessionFindIndexedRun(SESSION_FIND_TOOL_ROW_RUN, 1), expanded.single().runKey)
    }

    @Test
    fun `the credit banner is not searchable in the conversation`() {
        val rows = conversationRows(
            listOf(
                MessageGroup(
                    ConversationItem.system(
                        "credit",
                        title = "hidden title",
                        text = "Custom credit message",
                        creditExhausted = true,
                    ),
                ),
            ),
            null,
            standaloneSystemIds = setOf("credit"),
        )

        assertTrue(find(rows, "hidden").isEmpty())
        assertTrue(find(rows, "Custom credit").isEmpty())
    }

    @Test
    fun `collapsed thinking exposes its painted header but not its body`() {
        val rows = rowsOf(
            MessageGroup(ConversationItem.user("u1", "prompt")),
            MessageGroup(
                ConversationItem.thought(
                    "t1",
                    "Header line\nsecret body",
                    state = AssistantContentState.Completed,
                ),
            ),
        )
        val keys = rows.process().expandedKeys()

        assertEquals(1, find(rows, "Header", tools = keys).size)
        assertTrue(find(rows, "secret", tools = keys).isEmpty())
        assertEquals(
            1,
            find(rows, "secret", thoughts = mapOf("t1" to true), tools = keys).size,
        )
    }

    @Test
    fun `turn change card paths follow its visible file count`() {
        val groups = listOf(
            MessageGroup(ConversationItem.user("u1", "prompt")),
            MessageGroup(ConversationItem.agent("a1", "done")),
        )
        val anchors = turnFooterAnchors(groups)
        val promptByAnchor = promptAnchorsByGroupId(groups)
        val changes = listOf(
            "snake-verify/game.js",
            "snake-verify/index.html",
            "snake-verify/style.css",
            "snake-verify/extra.js",
        ).map { path ->
            ChangeEntry(
                path = path,
                status = ChangeStatus.MODIFIED,
                additions = 1,
                deletions = 0,
                beforeText = "",
                afterText = "",
                hasFullSnapshot = true,
                beforeExists = true,
                afterExists = true,
                ledgerManaged = true,
                ledgerReversible = true,
            )
        }
        val rows = conversationRows(groups)

        fun matches(query: String, expanded: Boolean = false) = findSessionMatches(
            rows,
            query,
            emptyMap(),
            emptyMap(),
            decorations = sessionFindDecorations(
                rows = rows,
                anchors = anchors,
                anchorItemsById = groups.associate { it.parent.id to it.parent },
                promptByAnchor = promptByAnchor,
                promptOrdinalById = mapOf("u1" to 0),
                turnChangesByPromptOrdinal = mapOf(0 to TurnChangeSnapshot(changes, fromTools = true)),
                turnChangesExpanded = if (expanded) mapOf("u1" to true) else emptyMap(),
                completionBanners = emptyMap(),
                expandedTools = emptyMap(),
                defaultExpandedProcesses = emptySet(),
                turnChangeErrorForPrompt = { null },
            ),
        )

        assertTrue(matches("extra.js").isEmpty())
        assertEquals(1, matches("extra.js", expanded = true).size)
        assertTrue(matches("snake-verify", expanded = true).isEmpty())
    }

    @Test
    fun `a blank attachment name does not shift later attachment run keys`() {
        val user = ConversationItem.user(
            ConversationInput.fromPrompt(
                "u1",
                Prompt(
                    listOf(
                        PromptPart.Resource.Text(uri = "file:///tmp/blank.txt", text = "x", name = ""),
                        PromptPart.Resource.Text(uri = "file:///tmp/second.kt", text = "y", name = "second.kt"),
                    ),
                ),
            ),
        )
        val rows = rowsOf(MessageGroup(user))

        val matches = find(rows, "second.kt")

        assertEquals(1, matches.size)
        assertEquals(sessionFindIndexedRun(SESSION_FIND_USER_ATTACHMENT_RUN, 1), matches.single().runKey)
    }

    @Test
    fun `identical markdown paragraphs get distinct painter run keys`() {
        val rows = rowsOf(MessageGroup(ConversationItem.agent("a4", "same\n\nsame")))

        val matches = find(rows, "same")

        assertEquals(2, matches.size)
        assertEquals(2, matches.map { it.runKey }.toSet().size)
        assertEquals(listOf(0, 1), matches.map { it.runKey.substringAfterLast('#').toInt() })
    }

    @Test
    fun `identical markdown headings keep their document order`() {
        val rows = rowsOf(MessageGroup(ConversationItem.agent("a5", "# same\n\nsame")))

        val matches = find(rows, "same")

        assertEquals(2, matches.size)
        assertEquals(listOf(0, 1), matches.map { it.runKey.substringAfterLast('#').toInt() })
    }

    @Test
    fun `the painter assigns the same ordinals as the scanner`() {
        val blocks = MarkdownDocumentParser.parse("same\n\nsame")
        val paragraphs = blocks.filterIsInstance<MarkdownBlockNode.Paragraph>()
        val ordinals = MarkdownRunOrdinals(blocks)

        assertEquals(2, paragraphs.size)
        assertEquals(sessionFindRunKeyForMarkdown("same", 0), ordinals.keyOf(paragraphs[0].inlines))
        assertEquals(sessionFindRunKeyForMarkdown("same", 1), ordinals.keyOf(paragraphs[1].inlines))
    }

    @Test
    fun `task list hits match the painter run the markdown parser builds`() {
        val markdown = "- [ ] open item"
        val rows = rowsOf(MessageGroup(ConversationItem.agent("a6", markdown)))
        val blocks = MarkdownDocumentParser.parse(markdown)
        val item = (blocks.single() as MarkdownBlockNode.BulletList).items.single()
        val paragraph = item.children.single() as MarkdownBlockNode.Paragraph
        val painter = MarkdownRunOrdinals(blocks)

        val matches = find(rows, "open")

        assertEquals(1, matches.size)
        assertEquals(painter.keyOf(paragraph.inlines), matches.single().runKey)
    }

    @Test
    fun `multiline blockquote hits match the paragraph the painter lays out`() {
        val markdown = "> foo\n> bar"
        val rows = rowsOf(MessageGroup(ConversationItem.agent("a7", markdown)))
        val blocks = MarkdownDocumentParser.parse(markdown)
        val paragraph = (blocks.single() as MarkdownBlockNode.BlockQuote).children.single()
            as MarkdownBlockNode.Paragraph
        val painter = MarkdownRunOrdinals(blocks)

        val matches = find(rows, "foo")

        assertEquals(1, matches.size)
        assertEquals(painter.keyOf(paragraph.inlines), matches.single().runKey)
    }

    @Test
    fun `inline math hits match the painter run without source delimiters`() {
        val markdown = "value \$x\$ end"
        val rows = rowsOf(MessageGroup(ConversationItem.agent("a8", markdown)))
        val blocks = MarkdownDocumentParser.parse(markdown)
        val paragraph = blocks.single() as MarkdownBlockNode.Paragraph
        val painter = MarkdownRunOrdinals(blocks)

        val matches = find(rows, "x")

        assertEquals(1, matches.size)
        assertEquals(painter.keyOf(paragraph.inlines), matches.single().runKey)
    }

    @Test
    fun `inline math inside link labels matches find text and painter run key`() {
        val markdown = "[公式 \$E=mc^2\$](file:///C:/docs/report.html)"
        val rows = rowsOf(MessageGroup(ConversationItem.agent("a9", markdown)))
        val blocks = MarkdownDocumentParser.parse(markdown)
        val paragraph = blocks.single() as MarkdownBlockNode.Paragraph
        val painter = MarkdownRunOrdinals(blocks)

        val matches = find(rows, "E=mc^2")

        assertEquals(1, matches.size)
        assertEquals(painter.keyOf(paragraph.inlines), matches.single().runKey)
    }

    @Test
    fun `blank and missing queries produce no matches`() {
        val rows = rowsOf(MessageGroup(ConversationItem.user("u1", "world")))

        assertTrue(find(rows, " ").isEmpty())
        assertTrue(find(rows, "absent").isEmpty())
    }
}
