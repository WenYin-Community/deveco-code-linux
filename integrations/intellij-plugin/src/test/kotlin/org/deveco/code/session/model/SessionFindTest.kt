package org.deveco.code.session.model

import com.agentclientprotocol.model.SessionUpdate
import com.agentclientprotocol.model.ToolCallId
import com.agentclientprotocol.model.ToolCallLocation
import com.agentclientprotocol.model.ToolKind
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.MessageGroup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Core search matching across message text, paths, and hidden internal messages. */
internal class SessionFindTest {
    private val groups = listOf(
        MessageGroup(ConversationItem.user("u1", "Hello world, hello again")),
        MessageGroup(ConversationItem.agent("a1", "World answer")),
        MessageGroup(ConversationItem.thought("t1", "world reasoning")),
        MessageGroup(
            ConversationItem.tool(
                ConversationItem.Assistant.ToolItem.Read(
                    SessionUpdate.ToolCall(
                        toolCallId = ToolCallId("1"),
                        title = "Read",
                        kind = ToolKind.READ,
                        content = emptyList(),
                        locations = listOf(ToolCallLocation(path = "src/world.ets")),
                        rawInput = buildJsonObject { put("path", "src/world.ets") },
                    ),
                ),
            ),
        ),
        MessageGroup(ConversationItem.system("hidden", "", "world internal", internalOnly = true)),
    )

    @Test
    fun `search counts every occurrence case-insensitively across snapshot fields`() {
        val matches = findSessionMatches(groups, "WORLD")

        assertEquals(4, matches.size)
        assertEquals(listOf(0, 1, 2, 3), matches.map { it.groupIndex })
        assertEquals(listOf("u1", "a1", "t1", "tool-1"), matches.map { it.itemId })
    }

    @Test
    fun `blank and missing queries produce no matches`() {
        assertTrue(findSessionMatches(groups, " ").isEmpty())
        assertTrue(findSessionMatches(groups, "absent").isEmpty())
    }
}
