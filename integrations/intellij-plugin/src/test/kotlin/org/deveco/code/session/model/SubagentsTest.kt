package org.deveco.code.session.model

import com.agentclientprotocol.model.SessionUpdate
import com.agentclientprotocol.model.ToolCallId
import com.agentclientprotocol.model.ToolCallStatus
import com.agentclientprotocol.model.ToolKind
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.ConversationThread
import org.deveco.code.session.model.conversation.status
import org.deveco.code.session.ui.messages.SubagentState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Parent-side subagent derivations over the owning ConversationThread. */
internal class SubagentsTest {

    private fun thinkCard(id: String, status: ToolCallStatus, rawOutput: JsonElement? = null): ConversationItem =
        ConversationItem.tool(
            ConversationItem.Assistant.ToolItem.Subagent(
                native = SessionUpdate.ToolCall(
                    toolCallId = ToolCallId(id),
                    title = id,
                    kind = ToolKind.THINK,
                    status = status,
                    content = emptyList(),
                    locations = emptyList(),
                    rawInput = null,
                    rawOutput = rawOutput,
                ),
                description = null,
                createdAt = 1_000,
            ),
        )

    private fun linkedOutput(childSessionId: String): JsonObject = JsonObject(
        mapOf("metadata" to JsonObject(mapOf("sessionId" to JsonPrimitive(childSessionId)))),
    )

    private fun ConversationThread.singleTool(): ConversationItem.Assistant.ToolItem =
        items().single() as ConversationItem.Assistant.ToolItem

    @Test
    fun `child id resolves from raw output metadata`() {
        val card = thinkCard("tool-1", ToolCallStatus.IN_PROGRESS, linkedOutput("ses-child"))

        assertEquals("ses-child", ConversationThread("ses-parent").subagentChildId(card))
    }

    @Test
    fun `child id falls back to the dispatch side table`() {
        val thread = ConversationThread("ses-parent")
        val card = thinkCard("tool-1", ToolCallStatus.COMPLETED)
        thread.subagentChildren[card.id] = "ses-child"

        assertEquals("ses-child", thread.subagentChildId(card))
    }

    @Test
    fun `child id is null without metadata or side entry`() {
        assertNull(ConversationThread("ses-parent").subagentChildId(thinkCard("tool-1", ToolCallStatus.IN_PROGRESS)))
    }

    @Test
    fun `display state maps card status through the child link`() {
        val thread = ConversationThread("ses-parent")
        val linked = thinkCard("tool-1", ToolCallStatus.IN_PROGRESS, linkedOutput("ses-child"))
        val unlinked = thinkCard("tool-2", ToolCallStatus.IN_PROGRESS)

        assertEquals(SubagentState.RUNNING, thread.subagentDisplayState(linked))
        assertEquals(SubagentState.CREATING, thread.subagentDisplayState(unlinked))
    }

    @Test
    fun `running detection follows the linked card status`() {
        val thread = ConversationThread("ses-parent")
        thread.restore(listOf(thinkCard("tool-1", ToolCallStatus.IN_PROGRESS, linkedOutput("ses-child"))))

        assertTrue(thread.isSubagentRunning("ses-child"))
        assertFalse(thread.isSubagentRunning("ses-other"))
    }

    @Test
    fun `refine folds a transcript error tail into a completed card only`() {
        val thread = ConversationThread("ses-parent")
        thread.restore(listOf(thinkCard("tool-1", ToolCallStatus.COMPLETED, linkedOutput("ses-child"))))

        thread.refineSubagentOutcome("ses-child", failed = true)
        assertEquals(ToolCallStatus.FAILED, thread.singleTool().status())

        // One-directional by design: a later non-error load does not resurrect.
        thread.refineSubagentOutcome("ses-child", failed = false)
        assertEquals(ToolCallStatus.FAILED, thread.singleTool().status())
    }

    @Test
    fun `refine never touches a running card`() {
        val thread = ConversationThread("ses-parent")
        thread.restore(listOf(thinkCard("tool-1", ToolCallStatus.IN_PROGRESS, linkedOutput("ses-child"))))

        thread.refineSubagentOutcome("ses-child", failed = true)
        assertEquals(ToolCallStatus.IN_PROGRESS, thread.singleTool().status())
    }

    @Test
    fun `an error tail recorded while the card runs folds in once it completes`() {
        val thread = ConversationThread("ses-parent")
        thread.restore(listOf(thinkCard("tool-1", ToolCallStatus.IN_PROGRESS, linkedOutput("ses-child"))))

        thread.refineSubagentOutcome("ses-child", failed = true)
        assertEquals(SubagentState.RUNNING, thread.subagentDisplayState(thread.singleTool()))

        thread.applyToolCall(
            SessionUpdate.ToolCallUpdate(toolCallId = ToolCallId("tool-1"), status = ToolCallStatus.COMPLETED),
        )
        assertEquals(SubagentState.FAILED, thread.subagentDisplayState(thread.singleTool()))
    }

    @Test
    fun `a recorded outcome survives a snapshot rebuild of the card`() {
        val thread = ConversationThread("ses-parent")
        thread.restore(listOf(thinkCard("tool-1", ToolCallStatus.COMPLETED, linkedOutput("ses-child"))))

        thread.refineSubagentOutcome("ses-child", failed = true)
        assertEquals(ToolCallStatus.FAILED, thread.singleTool().status())

        // A snapshot rebuild re-lands the card as COMPLETED; the durable
        // record, not the folded status, keeps the display failed.
        thread.restore(listOf(thinkCard("tool-1", ToolCallStatus.COMPLETED, linkedOutput("ses-child"))))
        assertEquals(ToolCallStatus.COMPLETED, thread.singleTool().status())
        assertEquals(SubagentState.FAILED, thread.subagentDisplayState(thread.singleTool()))
    }

    @Test
    fun `child transcript derivations read the child thread`() {
        val child = ConversationThread("ses-child", parentThreadId = "ses-parent")
        child.restore(
            listOf(
                ConversationItem.agent(id = "m1", text = "answer", createdAt = 1_000, completedAt = 5_000),
                ConversationItem.system(
                    id = "m2",
                    title = "tool",
                    text = "provider rate limit",
                    createdAt = 5_000,
                    completedAt = 6_000,
                ),
            ),
        )

        assertEquals("provider rate limit", child.terminalTranscriptError())
        assertEquals(6_000L, child.transcriptEndedAt())
    }
}
