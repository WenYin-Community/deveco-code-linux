package org.deveco.code.session.tool

import com.agentclientprotocol.model.SessionUpdate
import com.agentclientprotocol.model.ToolCallId
import com.agentclientprotocol.model.ToolCallStatus
import com.agentclientprotocol.model.ToolKind
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The live background-settle path must stamp the card's completion time. */
internal class SubagentSettleStampTest {

    private fun backgroundCard(
        id: String,
        jobId: String,
        createdAt: Long = 1_000,
    ): ConversationItem.Assistant.ToolItem.Subagent = ConversationItem.Assistant.ToolItem.Subagent(
        native = SessionUpdate.ToolCall(
            toolCallId = ToolCallId(id),
            title = id,
            kind = ToolKind.THINK,
            status = ToolCallStatus.IN_PROGRESS,
            content = emptyList(),
            locations = emptyList(),
            rawInput = null,
            rawOutput = JsonObject(
                mapOf(
                    "metadata" to JsonObject(
                        mapOf(
                            "background" to JsonPrimitive(true),
                            "jobId" to JsonPrimitive(jobId),
                        ),
                    ),
                ),
            ),
        ),
        createdAt = createdAt,
    )

    @Test
    fun `live settle stamps the completion time onto the task card`() {
        val card = backgroundCard("tool-1", "ses-child")

        val index = mergeBackgroundCardInto(listOf(card), "ses-child", "done", "completed", now = 5_000)

        assertEquals(0, index)
        assertEquals(ToolCallStatus.COMPLETED, card.status())
        assertEquals(5_000, card.completedAt)
        assertTrue(card.backgroundMerged)
    }

    @Test
    fun `settle keeps an already known completion stamp`() {
        val card = backgroundCard("tool-1", "ses-child")
        card.setEnvelope(completedAt = 2_000)

        mergeBackgroundCardInto(listOf(card), "ses-child", null, "failed", now = 5_000)

        assertEquals(2_000, card.completedAt)
        assertEquals(ToolCallStatus.FAILED, card.status())
    }

    @Test
    fun `settle without a matching card changes nothing`() {
        val card = backgroundCard("tool-1", "ses-child")

        val index = mergeBackgroundCardInto(listOf(card), "ses-other", null, "completed", now = 5_000)

        assertNull(index)
        assertEquals(0, card.completedAt)
        assertEquals(ToolCallStatus.IN_PROGRESS, card.status())
    }

    @Test
    fun `settle converges a running card an earlier settle already merged`() {
        // A snapshot rebuild can regress a merged background card to running while
        // keeping its merged stamp; a later settle (the stop-triggered reconcile
        // among them) must still converge it instead of skipping the merged card.
        val card = backgroundCard("tool-1", "ses-child")
        card.setEnvelope(completedAt = 1_500, backgroundMerged = true)

        val index = mergeBackgroundCardInto(listOf(card), "ses-child", "done", "completed", now = 9_000)

        assertEquals(0, index)
        assertEquals(ToolCallStatus.COMPLETED, card.status())
        assertEquals(1_500, card.completedAt)
        assertTrue(card.backgroundMerged)
    }
}
