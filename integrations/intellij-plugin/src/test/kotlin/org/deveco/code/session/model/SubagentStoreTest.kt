package org.deveco.code.session.model

import com.agentclientprotocol.model.SessionUpdate
import com.agentclientprotocol.model.ToolCallId
import com.agentclientprotocol.model.ToolCallStatus
import com.agentclientprotocol.model.ToolKind
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.deveco.code.acp.DevEcoHttpApi
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.ConversationThread
import org.deveco.code.session.model.conversation.status
import org.deveco.code.session.ui.messages.SubagentState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The pure child-transcript cache: child threads keyed by child session,
 * released with their owner, with transcript loads projected through the
 * standard thread restore path.
 */
internal class SubagentStoreTest {

    private fun transcript(vararg entries: DevEcoHttpApi.TranscriptEntry): Result<DevEcoHttpApi.TranscriptResult> =
        Result.success(DevEcoHttpApi.TranscriptResult(entries.toList(), entries.size, truncated = false))

    private fun text(id: String, role: String, text: String): DevEcoHttpApi.TranscriptEntry =
        DevEcoHttpApi.TranscriptEntry(
            id = id,
            role = role,
            kind = DevEcoHttpApi.TranscriptKind.TEXT,
            text = text,
        )

    private fun error(id: String, text: String): DevEcoHttpApi.TranscriptEntry = DevEcoHttpApi.TranscriptEntry(
        id = id,
        role = "assistant",
        kind = DevEcoHttpApi.TranscriptKind.ERROR,
        text = text,
    )

    private fun parentWithCard(status: ToolCallStatus = ToolCallStatus.COMPLETED): ConversationThread {
        val parent = ConversationThread("ses-parent")
        parent.restore(
            listOf(
                ConversationItem.tool(
                    ConversationItem.Assistant.ToolItem.Subagent(
                        native = SessionUpdate.ToolCall(
                            toolCallId = ToolCallId("tool-1"),
                            title = "tool-1",
                            kind = ToolKind.THINK,
                            status = status,
                            content = emptyList(),
                            locations = emptyList(),
                            rawOutput = JsonObject(
                                mapOf("metadata" to JsonObject(mapOf("sessionId" to JsonPrimitive("ses-child")))),
                            ),
                        ),
                        description = null,
                        createdAt = 1_000,
                    ),
                ),
            ),
        )
        return parent
    }

    @Test
    fun `ensure creates one child thread per child and caches it`() {
        val cache = SubagentTranscriptCache()

        val first = cache.ensure("ses-child", "ses-parent")
        val second = cache.ensure("ses-child", "ses-parent")

        assertSame(first, second)
        assertEquals("ses-child", first.thread.id)
        assertEquals("ses-parent", first.thread.parentThreadId)
        assertSame(first, cache.transcript("ses-child"))
    }

    @Test
    fun `apply projects the transcript and drops the dispatch prompt`() {
        val cache = SubagentTranscriptCache()
        val parent = parentWithCard()
        cache.ensure("ses-child", "ses-parent")

        cache.applyTranscript(
            "ses-child",
            parent,
            transcript(
                text("m0", "user", "instruction text"),
                text("m1", "assistant", "subagent answer"),
            ),
            silent = false,
        )

        val entry = cache.transcript("ses-child")!!
        assertFalse(entry.loading)
        assertNull(entry.error)
        assertEquals(2, entry.messageCount)
        assertEquals(
            listOf("subagent answer"),
            entry.thread.items().filterIsInstance<ConversationItem.Assistant.Text>().map { it.text },
        )
    }

    @Test
    fun `a transcript error tail refines the parent card to failed`() {
        val cache = SubagentTranscriptCache()
        val parent = parentWithCard()
        cache.ensure("ses-child", "ses-parent")

        cache.applyTranscript(
            "ses-child",
            parent,
            transcript(text("m1", "assistant", "partial work"), error("m2", "rate limited")),
            silent = true,
        )

        val card = parent.items().single() as ConversationItem.Assistant.ToolItem
        assertEquals(ToolCallStatus.FAILED, card.status())
        assertEquals(SubagentState.FAILED, parent.subagentDisplayState(card))
    }

    @Test
    fun `a transcript error tail recorded while running folds in once the card completes`() {
        val cache = SubagentTranscriptCache()
        val parent = parentWithCard(ToolCallStatus.IN_PROGRESS)
        cache.ensure("ses-child", "ses-parent")

        cache.applyTranscript(
            "ses-child",
            parent,
            transcript(text("m1", "assistant", "partial work"), error("m2", "rate limited")),
            silent = true,
        )

        // The running card is not mutated, but the outcome is recorded.
        val card = parent.items().single() as ConversationItem.Assistant.ToolItem
        assertEquals(ToolCallStatus.IN_PROGRESS, card.status())
        assertEquals(SubagentState.RUNNING, parent.subagentDisplayState(card))

        parent.applyToolCall(
            SessionUpdate.ToolCallUpdate(toolCallId = ToolCallId("tool-1"), status = ToolCallStatus.COMPLETED),
        )
        assertEquals(SubagentState.FAILED, parent.subagentDisplayState(parent.items().single()))
    }

    @Test
    fun `a failed fetch surfaces its error only on the first load`() {
        val cache = SubagentTranscriptCache()
        cache.ensure("ses-child", "ses-parent")

        cache.applyTranscript("ses-child", null, Result.failure(IllegalStateException("boom")), silent = false)
        assertEquals("boom", cache.transcript("ses-child")!!.error)

        cache.applyTranscript("ses-child", null, Result.failure(IllegalStateException("later")), silent = true)
        assertEquals("boom", cache.transcript("ses-child")!!.error)
        assertFalse(cache.transcript("ses-child")!!.loading)
    }

    @Test
    fun `release owner drops that owner's children only`() {
        val cache = SubagentTranscriptCache()
        cache.ensure("ses-a", "ses-parent")
        cache.ensure("ses-b", "ses-side")

        cache.releaseOwner("ses-parent")

        assertNull(cache.transcript("ses-a"))
        assertSame(cache.ensure("ses-b", "ses-side"), cache.transcript("ses-b"))
    }

    @Test
    fun `release after a session-id replacement only clears the original owner id`() {
        val cache = SubagentTranscriptCache()
        cache.ensure("ses-child", "ses-parent")

        // A replaced session id must not strand the children: the owner's
        // dispose releases both the original and the current id, but only the
        // id the children were registered under actually matches.
        cache.releaseOwner("ses-parent-edited")
        assertSame(cache.ensure("ses-child", "ses-parent"), cache.transcript("ses-child"))

        cache.releaseOwner("ses-parent")
        assertNull(cache.transcript("ses-child"))
    }
}
