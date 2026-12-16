package org.deveco.code.session.tool

import com.agentclientprotocol.model.ContentBlock
import com.agentclientprotocol.model.SessionUpdate
import com.agentclientprotocol.model.ToolCallContent
import com.agentclientprotocol.model.ToolCallId
import com.agentclientprotocol.model.ToolCallStatus
import com.agentclientprotocol.model.ToolKind
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.deveco.code.acp.AcpToolInputParser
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
        status: ToolCallStatus = ToolCallStatus.IN_PROGRESS,
    ): ConversationItem.Assistant.ToolItem.Subagent = ConversationItem.Assistant.ToolItem.Subagent(
        native = SessionUpdate.ToolCall(
            toolCallId = ToolCallId(id),
            title = id,
            kind = ToolKind.THINK,
            status = status,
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

    private fun foregroundCard(
        id: String,
        childSessionId: String,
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
                            "sessionId" to JsonPrimitive(childSessionId),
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

    @Test
    fun `reconcile converges an orphaned foreground card by its child session link`() {
        // A backend lost across an IDE restart freezes a running foreground part;
        // the aborted child's final state is the only truth left, and the card
        // must fold it in via the metadata session link instead of spinning.
        val card = foregroundCard("tool-1", "ses-child")

        val index = mergeBackgroundCardInto(listOf(card), "ses-child", null, "cancelled", now = 5_000)

        assertEquals(0, index)
        assertEquals(ToolCallStatus.FAILED, card.status())
        assertEquals(5_000, card.completedAt)
        assertTrue(card.backgroundMerged)
    }

    @Test
    fun `a null reconcile outcome fails an orphaned foreground card instead of completing it`() {
        // Null means no finalized assistant message: the child died mid-turn.
        // Settling such a card as completed would be a lie; it stays terminal
        // at failed while background cards keep their shipped default.
        val card = foregroundCard("tool-1", "ses-child")

        val index = mergeBackgroundCardInto(listOf(card), "ses-child", null, null, now = 5_000)

        assertEquals(0, index)
        assertEquals(ToolCallStatus.FAILED, card.status())
    }

    @Test
    fun `a null reconcile outcome keeps the completed default for background cards`() {
        val card = backgroundCard("tool-1", "ses-child")

        mergeBackgroundCardInto(listOf(card), "ses-child", null, null, now = 5_000)

        assertEquals(ToolCallStatus.COMPLETED, card.status())
    }

    @Test
    fun `a failed settle fold records the terminal outcome in the owner ledger`() {
        // The fold is in-memory; the ledger entry is what survives a snapshot
        // restore that re-lands the card at its durable running receipt, so a
        // restored card still displays as failed instead of completed.
        val card = backgroundCard("tool-1", "ses-child")
        val outcomes = mutableMapOf<String, Boolean>()

        mergeBackgroundCardInto(listOf(card), "ses-child", "model busy", "error", now = 5_000, outcomes = outcomes)

        assertEquals(ToolCallStatus.FAILED, card.status())
        assertEquals(mapOf("ses-child" to true), outcomes)
    }

    @Test
    fun `a completed settle fold leaves the owner ledger untouched`() {
        val card = backgroundCard("tool-1", "ses-child")
        val outcomes = mutableMapOf<String, Boolean>()

        mergeBackgroundCardInto(listOf(card), "ses-child", "done", "completed", now = 5_000, outcomes = outcomes)

        assertEquals(ToolCallStatus.COMPLETED, card.status())
        assertTrue(outcomes.isEmpty())
    }

    @Test
    fun `a snapshot-restored background card without an outcome needs a probe`() {
        // Restored at the durable running receipt: completed, unmerged, and no
        // ledger outcome — the child session is the only remaining source of
        // the terminal state, so the card joins the reconcile probe set.
        val restored = backgroundCard("tool-1", "ses-child", status = ToolCallStatus.COMPLETED)

        val probe = unprobedBackgroundCards(listOf(restored), emptyMap())

        assertEquals(setOf("ses-child"), probe)
    }

    @Test
    fun `running, merged, and ledger-recorded cards are not probed`() {
        val running = backgroundCard("tool-1", "ses-a")
        val merged = backgroundCard("tool-2", "ses-b", status = ToolCallStatus.COMPLETED)
        merged.setEnvelope(completedAt = 5_000, backgroundMerged = true)
        val recorded = backgroundCard("tool-3", "ses-c", status = ToolCallStatus.COMPLETED)

        val probe = unprobedBackgroundCards(listOf(running, merged, recorded), mapOf("ses-c" to true))

        assertTrue(probe.isEmpty())
    }

    /**
     * Replayed cancelled cards can lose the rawOutput metadata while the task
     * wrapper text still carries the child id — the shape the collect side
     * resolves through [org.deveco.code.session.model.conversation.ConversationThread.childSessionIdOf].
     */
    private fun wrapperOnlyCard(
        id: String,
        childSessionId: String,
        createdAt: Long = 1_000,
    ): ConversationItem.Assistant.ToolItem.Subagent = ConversationItem.Assistant.ToolItem.Subagent(
        native = SessionUpdate.ToolCall(
            toolCallId = ToolCallId(id),
            title = id,
            kind = ToolKind.THINK,
            status = ToolCallStatus.IN_PROGRESS,
            content = listOf(
                ToolCallContent.Content(
                    ContentBlock.Text("<task id=\"$childSessionId\" state=\"running\"><task_result>started</task_result></task>"),
                ),
            ),
            locations = emptyList(),
            rawInput = null,
            rawOutput = null,
        ),
        createdAt = createdAt,
    )

    @Test
    fun `a metadata-less orphan converges through the injected child link`() {
        // The collect side resolves this card's child via the wrapper fallback;
        // the merge side must match through the same link (production injects
        // childSessionIdOf) or the probed terminal state has nowhere to land.
        val card = wrapperOnlyCard("tool-1", "ses-child")

        val index = mergeBackgroundCardInto(
            listOf(card),
            "ses-child",
            null,
            "cancelled",
            now = 5_000,
            childLinkOf = { AcpToolInputParser.parseTaskWrapper(it.text)?.id },
        )

        assertEquals(0, index)
        assertEquals(ToolCallStatus.FAILED, card.status())
        assertEquals(5_000, card.completedAt)
        assertTrue(card.backgroundMerged)
    }

    @Test
    fun `without an injected child link a metadata-less card does not match`() {
        val card = wrapperOnlyCard("tool-1", "ses-child")

        val index = mergeBackgroundCardInto(listOf(card), "ses-child", null, "cancelled", now = 5_000)

        assertNull(index)
        assertEquals(ToolCallStatus.IN_PROGRESS, card.status())
    }
}
