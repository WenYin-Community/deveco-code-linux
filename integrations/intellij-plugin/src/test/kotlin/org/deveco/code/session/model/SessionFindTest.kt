package org.deveco.code.session.model

import com.agentclientprotocol.model.ContentBlock
import com.agentclientprotocol.model.SessionUpdate
import com.agentclientprotocol.model.ToolCallContent
import com.agentclientprotocol.model.ToolCallId
import com.agentclientprotocol.model.ToolKind
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.ConversationRow
import org.deveco.code.session.model.conversation.MessageGroup
import org.deveco.code.session.model.conversation.conversationRows
import org.deveco.code.session.ui.AgentProcessSection
import org.deveco.code.session.ui.activityBatchKey
import org.deveco.code.session.ui.agentProcessSections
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
            MessageGroup(ConversationItem.thought("t1", "world reasoning")),
        )
        val keys = rows.process().expandedKeys()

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
    fun `fenced code is not searched because its hits cannot be highlighted`() {
        val rows = rowsOf(MessageGroup(ConversationItem.agent("a2", "intro\n```\nworld in code\n```")))

        assertTrue(find(rows, "world").isEmpty())
        assertEquals(1, find(rows, "intro").size)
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
    fun `blank and missing queries produce no matches`() {
        val rows = rowsOf(MessageGroup(ConversationItem.user("u1", "world")))

        assertTrue(find(rows, " ").isEmpty())
        assertTrue(find(rows, "absent").isEmpty())
    }
}
