package org.deveco.code.session.model.conversation

import com.agentclientprotocol.model.ToolCallLocation
import com.agentclientprotocol.model.ToolKind
import org.deveco.code.session.ui.messages.tool.ToolItemTestFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

internal class MessageGroupTest {
    private val origins = mutableMapOf<String, String>()

    private fun thought(id: String, sourceMessageId: String? = null) =
        ConversationItem.thought(id, "thinking $id").also { recordOrigin(it, sourceMessageId) }

    private fun tool(
        id: String,
        kind: ToolKind? = ToolKind.READ,
        name: String? = null,
        sourceMessageId: String? = null,
    ) = ConversationItem.tool(
        tool = ToolItemTestFactory.create(
            id = id,
            title = id,
            text = "output",
            kind = kind,
            name = name,
        ),
    ).also { recordOrigin(it, sourceMessageId) }

    private fun fileTool(
        id: String,
        path: String,
        kind: ToolKind? = ToolKind.READ,
        name: String? = null,
        sourceMessageId: String? = null,
    ) = ConversationItem.tool(
        tool = ToolItemTestFactory.create(
            id = id,
            title = id,
            text = "output",
            kind = kind,
            locations = listOf(ToolCallLocation(path = path)),
            name = name,
        ),
    ).also { recordOrigin(it, sourceMessageId) }

    private fun agent(
        id: String,
        text: String = "text",
        interrupted: Boolean = false,
        errorText: String? = null,
        creditExhausted: Boolean = false,
        completedAt: Long = 0,
        sourceMessageId: String? = null,
    ) = ConversationItem.agent(
        id = id,
        text = text,
        state = when {
            interrupted -> AssistantContentState.Interrupted(errorText)
            errorText != null -> AssistantContentState.Failed(errorText)
            else -> AssistantContentState.Completed
        },
        creditExhausted = creditExhausted,
        completedAt = completedAt,
    ).also { recordOrigin(it, sourceMessageId) }

    private fun turnBoundary(id: String) = newTurnBoundary(id)

    @Test
    fun `credit card uses the cloud error rather than partial assistant output`() {
        val groups = groupMessages(
            listOf(
                agent(
                    "a1",
                    "partial answer",
                    errorText = "积分不足，请领取后重试",
                    creditExhausted = true,
                    completedAt = 30,
                    sourceMessageId = "m1",
                ),
            ),
        )

        val status = footerAnchors(groups).terminalStatusByAnchorId.getValue("a1")
        assertEquals("partial answer", groups.single().parent.text)
        assertEquals("积分不足，请领取后重试", status.creditMessage)
    }

    private fun footerAnchors(groups: List<MessageGroup>) = turnFooterAnchors(groups) { origins[it.id] }

    @Test
    fun `system notice keeps the current prompt mapping`() {
        val user = ConversationItem.user(id = "u1", text = "prompt")
        val notice = ConversationItem.system(id = "n1", title = "System", text = "error")
        val groups = groupMessages(listOf(user, agent("a1"), notice, agent("a2")))

        val prompts = promptAnchorsByGroupId(groups)

        assertEquals("u1", prompts.getValue("a1").id)
        assertEquals("u1", prompts.getValue("n1").id)
        assertEquals("u1", prompts.getValue("a2").id)
    }

    @Test
    fun `turn boundary clears the current prompt mapping`() {
        val first = ConversationItem.user(id = "u1", text = "first")
        val second = ConversationItem.user(id = "u2", text = "second")
        val groups = groupMessages(listOf(first, agent("a1"), turnBoundary("turn-2"), agent("a2")))

        val prompts = promptAnchorsByGroupId(groups)

        assertEquals("u1", prompts.getValue("a1").id)
        assertFalse("a2" in prompts)
        val withSecond = promptAnchorsByGroupId(
            groupMessages(listOf(first, agent("a1"), turnBoundary("turn-2"), second, agent("a2"))),
        )
        assertEquals("u2", withSecond.getValue("a2").id)
    }

    private fun recordOrigin(item: ConversationItem, sourceMessageId: String?) {
        sourceMessageId?.let { origins[item.id] = it }
    }

    private fun displayId(item: ConversationItem): String = item.id.removePrefix("tool-")

    private fun roles(groups: List<MessageGroup>) = groups.joinToString { group ->
        "${kindOf(group.parent)}:${displayId(group.parent)}" +
            group.children.joinToString(prefix = "[", postfix = "]") { "${kindOf(it)}:${displayId(it)}" }
    }

    private fun kindOf(item: ConversationItem): String = when (item) {
        is ConversationItem.User -> "USER"
        is ConversationItem.Assistant.Text -> "AGENT"
        is ConversationItem.Assistant.Thought -> "THOUGHT"
        is ConversationItem.Assistant.ToolItem -> "TOOL"
        is ConversationItem.System -> "SYSTEM"
    }

    @Test
    fun `thought after narration and tools keeps its own group`() {
        val groups = groupMessages(
            listOf(
                agent("a1"),
                thought("t1"),
                tool("read-1"),
                thought("t2"),
                tool("read-2"),
                thought("t3"),
            ),
        )

        assertEquals(
            "AGENT:a1[], THOUGHT:t1[], TOOL:read-1[], THOUGHT:t2[], TOOL:read-2[], THOUGHT:t3[]",
            roles(groups),
        )
    }

    @Test
    fun `thought between tool calls is not swallowed as tool child`() {
        val groups = groupMessages(
            listOf(
                thought("t1"),
                tool("read-1"),
                thought("t2"),
                tool("read-2"),
            ),
        )

        assertEquals(
            "THOUGHT:t1[], TOOL:read-1[], THOUGHT:t2[], TOOL:read-2[]",
            roles(groups),
        )
    }

    @Test
    fun `consecutive thoughts merge into one standalone group`() {
        val groups = groupMessages(
            listOf(
                agent("a1"),
                thought("t1"),
                thought("t2"),
                agent("a2"),
            ),
        )

        assertEquals("AGENT:a1[], THOUGHT:t1[THOUGHT:t2], AGENT:a2[]", roles(groups))
        assertEquals("thinking t1thinking t2", groups[1].displayText)
        assertEquals("thinking t1", groups[1].parent.text)
    }

    @Test
    fun `thought grouping does not mutate source nodes or accumulate text`() {
        val first = ConversationItem.thought("thought-1", "a")
        val second = ConversationItem.thought("thought-2", "b")
        val messages = listOf<ConversationItem>(first, second)

        val firstPass = groupMessages(messages)
        val secondPass = groupMessages(messages)

        assertSame(first, firstPass.single().parent)
        assertEquals(listOf<ConversationItem>(second), firstPass.single().children)
        assertEquals("ab", firstPass.single().displayText)
        assertEquals("ab", secondPass.single().displayText)
        assertEquals("a", first.text)
        assertEquals("b", second.text)
    }

    @Test
    fun `parallel subagent calls merge into one group and keep stream order`() {
        val groups = groupMessages(
            listOf(
                thought("t1"),
                tool("read-1"),
                tool("task-1", ToolKind.THINK, name = "task"),
                tool("task-2", ToolKind.THINK, name = "task"),
            ),
        )

        assertEquals("THOUGHT:t1[], TOOL:read-1[], TOOL:task-1[TOOL:task-2]", roles(groups))
    }

    @Test
    fun `interleaved subagent and read calls keep stream order`() {
        val groups = groupMessages(
            listOf(
                tool("task-1", ToolKind.THINK, name = "task"),
                tool("read-1"),
                tool("task-2", ToolKind.THINK, name = "task"),
            ),
        )

        assertEquals("TOOL:task-1[], TOOL:read-1[], TOOL:task-2[]", roles(groups))
    }

    @Test
    fun `consecutive command calls keep their own output`() {
        val groups = groupMessages(
            listOf(
                agent("a1"),
                tool("cmd-1", ToolKind.EXECUTE),
                tool("cmd-2", ToolKind.EXECUTE),
            ),
        )

        assertEquals("AGENT:a1[], TOOL:cmd-1[], TOOL:cmd-2[]", roles(groups))
        assertEquals("output", groups[2].parent.text)
    }

    @Test
    fun `same-kind runs separated by another kind do not merge`() {
        val groups = groupMessages(
            listOf(
                tool("read-1"),
                tool("edit-1", ToolKind.EDIT),
                tool("read-2"),
            ),
        )

        assertEquals("TOOL:read-1[], TOOL:edit-1[], TOOL:read-2[]", roles(groups))
    }

    @Test
    fun `file-list runs with paths still keep their own groups`() {
        val groups = groupMessages(
            listOf(
                fileTool("read-1", "entry/src/main/ets/pages/Index.ets", name = "read"),
                fileTool("read-2", "entry/src/main/ets/model/CrudItem.ets", name = "read"),
            ),
        )

        assertEquals("TOOL:read-1[], TOOL:read-2[]", roles(groups))
    }

    @Test
    fun `file mutations keep their own groups across tool names`() {
        val groups = groupMessages(
            listOf(
                fileTool("edit-1", "entry/src/main/ets/pages/Index.ets", ToolKind.EDIT, name = "edit"),
                fileTool("write-1", "entry/src/main/ets/model/Crud.ets", ToolKind.EDIT, name = "write"),
                fileTool("write-2", "entry/src/main/ets/model/Todo.ets", ToolKind.EDIT, name = "write"),
            ),
        )

        assertEquals("TOOL:edit-1[], TOOL:write-1[], TOOL:write-2[]", roles(groups))
    }

    @Test
    fun `text outputs never merge even with a path`() {
        val groups = groupMessages(
            listOf(
                fileTool("grep-1", "entry/src/main", ToolKind.SEARCH, name = "grep"),
                fileTool("grep-2", "entry/src/main", ToolKind.SEARCH, name = "grep"),
                fileTool("bash-1", "/project", ToolKind.EXECUTE, name = "bash"),
                fileTool("task-1", "/project", ToolKind.THINK, name = "task"),
            ),
        )

        assertEquals("TOOL:grep-1[], TOOL:grep-2[], TOOL:bash-1[], TOOL:task-1[]", roles(groups))
    }

    @Test
    fun `same-kind search calls with file paths keep their own groups`() {
        val groups = groupMessages(
            listOf(
                fileTool("glob-1", "entry/src/Index.ets", ToolKind.SEARCH, name = "glob"),
                fileTool("glob-2", "entry/src/App.ets", ToolKind.SEARCH, name = "glob"),
            ),
        )

        assertEquals("TOOL:glob-1[], TOOL:glob-2[]", roles(groups))
    }

    @Test
    fun `pathless tools of one kind keep their own card instead of merging`() {
        val groups = groupMessages(
            listOf(
                agent("a1"),
                tool("question-1", ToolKind.OTHER),
                tool("plan-exit-1", ToolKind.OTHER),
            ),
        )

        assertEquals("AGENT:a1[], TOOL:question-1[], TOOL:plan-exit-1[]", roles(groups))
    }

    @Test
    fun `same-kind other tools with file paths keep their own groups`() {
        val groups = groupMessages(
            listOf(
                agent("a1"),
                tool("ide-search-symbol", ToolKind.OTHER),
                fileTool("ide-open-file", "entry/src/main/ets/components/TodoCrud.ets", ToolKind.OTHER),
                fileTool("ide-read-file", "entry/src/main/ets/pages/Index.ets", ToolKind.OTHER),
            ),
        )

        assertEquals(
            "AGENT:a1[], TOOL:ide-search-symbol[], TOOL:ide-open-file[], TOOL:ide-read-file[]",
            roles(groups),
        )
    }

    @Test
    fun `same-kind other tools without a narration parent keep their own groups`() {
        val groups = groupMessages(
            listOf(
                tool("ide-list-tree", ToolKind.OTHER),
                fileTool("ide-open-file", "entry/src/main/ets/components/TodoCrud.ets", ToolKind.OTHER),
            ),
        )

        assertEquals("TOOL:ide-list-tree[], TOOL:ide-open-file[]", roles(groups))
    }

    @Test
    fun `consecutive unknown-kind file tools keep their own groups`() {
        val groups = groupMessages(
            listOf(
                fileTool("unknown-1", "entry/src/main/ets/pages/Index.ets", kind = null),
                fileTool("unknown-2", "entry/src/main/ets/pages/App.ets", kind = null),
            ),
        )

        assertEquals("TOOL:unknown-1[], TOOL:unknown-2[]", roles(groups))
    }

    @Test
    fun `invisible turn boundary separates footer anchors`() {
        val groups = groupMessages(
            listOf(
                agent("normal"),
                turnBoundary("turn-2"),
                agent("subtask"),
            ),
        )

        val anchors = footerAnchors(groups)

        assertTrue("normal" in anchors.agentByAnchorId.values)
        assertTrue("subtask" in anchors.agentByAnchorId.values)
    }

    @Test
    fun `terminal status follows thinking after the final agent segment`() {
        val groups = groupMessages(
            listOf(
                agent("a1", interrupted = true, completedAt = 20, sourceMessageId = "m1"),
                thought("t1", sourceMessageId = "m1"),
            ),
        )

        val anchors = footerAnchors(groups)
        val status = anchors.terminalStatusByAnchorId.getValue("t1")

        assertEquals("stopped", status.status)
        assertEquals(20L, status.timestamp)
        assertEquals("a1", anchors.agentByAnchorId["t1"])
    }

    @Test
    fun `terminal status follows tools after the final agent segment`() {
        val groups = groupMessages(
            listOf(
                agent("a1", errorText = "model failed", completedAt = 30, sourceMessageId = "m1"),
                tool("read-1", sourceMessageId = "m1"),
            ),
        )

        val anchors = footerAnchors(groups)
        val status = anchors.terminalStatusByAnchorId.getValue("tool-read-1")

        assertEquals("failed", status.status)
        assertEquals("model failed", status.errorText)
        assertEquals(30L, status.timestamp)
        assertEquals("a1", anchors.agentByAnchorId["tool-read-1"])
    }

    @Test
    fun `empty non-todo tool is still a visible turn anchor`() {
        val emptyTool = ConversationItem.tool(
            ToolItemTestFactory.create(
                id = "empty-tool",
                kind = ToolKind.OTHER,
                text = "",
            ),
        ).also { recordOrigin(it, "m1") }
        val groups = groupMessages(
            listOf(
                agent("a1", errorText = "model failed", completedAt = 30, sourceMessageId = "m1"),
                emptyTool,
            ),
        )

        val anchors = footerAnchors(groups)
        val status = anchors.terminalStatusByAnchorId.getValue("tool-empty-tool")

        assertEquals("failed", status.status)
        assertEquals("model failed", status.errorText)
        assertEquals(30L, status.timestamp)
    }

    @Test
    fun `thinking-only stop keeps terminal status after thinking`() {
        val groups = groupMessages(
            listOf(
                thought("t1", sourceMessageId = "m1"),
                agent("placeholder", text = "", interrupted = true, completedAt = 40, sourceMessageId = "m1"),
            ),
        )

        val anchors = footerAnchors(groups)
        val status = anchors.terminalStatusByAnchorId.getValue("t1")

        assertEquals("stopped", status.status)
        assertFalse(anchors.agentByAnchorId.containsValue("placeholder"))
    }

    @Test
    fun `failed turn without body anchors its error for the footer copy button`() {
        val groups = groupMessages(
            listOf(
                agent(
                    "placeholder",
                    text = "",
                    errorText = "APIError: 429 rate limit",
                    completedAt = 40,
                    sourceMessageId = "m1",
                ),
            ),
        )

        val anchors = footerAnchors(groups)
        val status = anchors.terminalStatusByAnchorId.getValue("placeholder")

        assertEquals("failed", status.status)
        assertEquals("APIError: 429 rate limit", status.errorText)
        assertTrue(anchors.agentByAnchorId.isEmpty())
    }

    @Test
    fun `normal turn keeps its agent footer without terminal status`() {
        val groups = groupMessages(
            listOf(
                agent("a1", "answer", sourceMessageId = "m1"),
                thought("t1", sourceMessageId = "m1"),
            ),
        )

        val anchors = footerAnchors(groups)

        assertEquals("a1", anchors.agentByAnchorId["t1"])
        assertTrue(anchors.terminalStatusByAnchorId.isEmpty())
    }

    @Test
    fun `terminal status stays with the aborted assistant message before later messages`() {
        val groups = groupMessages(
            listOf(
                agent("a1", interrupted = true, completedAt = 20, sourceMessageId = "m1"),
                thought("t1", sourceMessageId = "m1"),
                agent("a2", "later assistant message", sourceMessageId = "m2"),
                thought("t2", sourceMessageId = "m2"),
            ),
        )

        val anchors = footerAnchors(groups)

        assertEquals("stopped", anchors.terminalStatusByAnchorId.getValue("t1").status)
        assertFalse("t2" in anchors.terminalStatusByAnchorId)
        assertEquals("a2", anchors.agentByAnchorId["t2"])
    }

    @Test
    fun `internal user notification is not a turn boundary`() {
        val internal = ConversationItem.user(
            id = "background",
            text = "model-facing",
            internalOnly = true,
        )

        assertFalse(isTurnBoundary(internal))
    }

    @Test
    fun `subtask copy never crosses the preceding normal turn`() {
        val messages = listOf(
            agent("normal", "previous answer"),
            turnBoundary("turn-2"),
            agent("subtask-1", "first segment"),
            tool("read-1"),
            agent("subtask-2", "second segment"),
        )

        assertEquals("first segment\n\nsecond segment", collectTurnAgentText(messages, messages.last()))
    }

    @Test
    fun `replayed subtask turn inserts one boundary before its first agent segment`() {
        val messages = insertSubtaskTurnBoundaries(
            messages = listOf(
                agent("normal"),
                agent("subtask-1"),
                tool("read-1"),
                agent("subtask-2"),
                agent("next-normal"),
            ),
            parentByLocalItemId = mapOf(
                "normal" to "user-normal-1",
                "subtask-1" to "user-subtask",
                "subtask-2" to "user-subtask",
                "next-normal" to "user-normal-2",
            ),
            subtaskUserIds = setOf("user-subtask"),
            createdAtBySubtaskUserId = mapOf("user-subtask" to 123),
        )

        assertEquals(6, messages.size)
        assertEquals("TURN-user-subtask", messages[1].id)
        assertTrue((messages[1] as ConversationItem.System).turnBoundary)
        assertEquals(123L, messages[1].createdAt)
    }

    @Test
    fun `replayed tool-only subtask also gets a turn boundary`() {
        val messages = insertSubtaskTurnBoundaries(
            messages = listOf(
                agent("normal"),
                tool("subtask-call"),
            ),
            parentByLocalItemId = mapOf(
                "normal" to "user-normal",
                "tool-subtask-call" to "user-subtask",
            ),
            subtaskUserIds = setOf("user-subtask"),
        )

        assertEquals("TURN-user-subtask", messages[1].id)
        assertTrue((messages[1] as ConversationItem.System).turnBoundary)
    }
}
