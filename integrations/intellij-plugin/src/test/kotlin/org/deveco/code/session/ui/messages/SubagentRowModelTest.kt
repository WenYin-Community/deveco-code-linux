package org.deveco.code.session.ui.messages

import com.agentclientprotocol.model.SessionUpdate
import com.agentclientprotocol.model.ToolCallId
import com.agentclientprotocol.model.ToolCallStatus
import com.agentclientprotocol.model.ToolKind
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.ConversationRow
import org.deveco.code.session.model.conversation.MessageGroup
import org.deveco.code.session.model.conversation.conversationRows
import org.deveco.code.session.model.conversation.groupMessages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class SubagentRowModelTest {

    private fun think(
        id: String,
        status: ToolCallStatus,
        createdAt: Long = 0,
        completedAt: Long = 0,
    ): ConversationItem = ConversationItem.Assistant.ToolItem.Subagent(
        native = SessionUpdate.ToolCall(
            toolCallId = ToolCallId(id),
            title = id,
            kind = ToolKind.THINK,
            status = status,
            content = emptyList(),
            locations = emptyList(),
            rawInput = null,
            rawOutput = null,
        ),
        createdAt = createdAt,
        completedAt = completedAt,
    )

    @Test
    fun `avatar ordinals never repeat inside any window of eight`() {
        val keys = (0 until 32).map(::avatarKeyForOrdinal)
        assertEquals(8, keys.take(8).toSet().size)
        keys.windowed(8).forEach { window ->
            assertEquals(8, window.toSet().size)
        }
    }

    @Test
    fun `avatar keys stay within the eight shipped icons`() {
        val expected = (1..8).map { "subagent-avatar-$it" }.toSet()
        assertEquals(expected, (0 until 16).map(::avatarKeyForOrdinal).toSet())
    }

    @Test
    fun `elapsed time drops zero lead segments`() {
        assertEquals("0s", formatSubagentElapsed(0))
        assertEquals("58s", formatSubagentElapsed(58_500))
        assertEquals("15m58s", formatSubagentElapsed((15 * 60 + 58) * 1000L))
        assertEquals("1h15m58s", formatSubagentElapsed((3600 + 15 * 60 + 58) * 1000L))
    }

    @Test
    fun `creating lasts until the child session links up`() {
        val pending = think("t1", ToolCallStatus.PENDING)
        val inFlight = think("t2", ToolCallStatus.IN_PROGRESS)
        assertEquals(SubagentState.CREATING, subagentStateOf(pending, childLinked = false))
        assertEquals(SubagentState.CREATING, subagentStateOf(inFlight, childLinked = false))
        assertEquals(SubagentState.RUNNING, subagentStateOf(inFlight, childLinked = true))
    }

    @Test
    fun `terminal statuses map directly`() {
        assertEquals(
            SubagentState.FAILED,
            subagentStateOf(think("t1", ToolCallStatus.FAILED), childLinked = true),
        )
        assertEquals(
            SubagentState.COMPLETED,
            subagentStateOf(think("t2", ToolCallStatus.COMPLETED), childLinked = true),
        )
    }

    @Test
    fun `a failure before the child links up is a creation failure`() {
        assertEquals(
            SubagentState.CREATE_FAILED,
            subagentStateOf(think("t1", ToolCallStatus.FAILED), childLinked = false),
        )
        assertTrue(isSubagentFailure(SubagentState.CREATE_FAILED))
        assertTrue(isSubagentFailure(SubagentState.FAILED))
        assertFalse(isSubagentFailure(SubagentState.RUNNING))
    }

    @Test
    fun `summary stacks three chips plus an ellipsis beyond three`() {
        assertEquals(listOf(1) to false, summaryChips(listOf(1)))
        assertEquals(listOf(1, 2, 3) to false, summaryChips(listOf(1, 2, 3)))
        assertEquals(listOf(1, 2, 3) to true, summaryChips(listOf(1, 2, 3, 4)))
        assertEquals(listOf(1, 2, 3) to true, summaryChips((1..9).toList()))
    }

    @Test
    fun `summary waits for every subagent to settle`() {
        assertFalse(allSubagentsSettled(emptyList()))
        assertFalse(allSubagentsSettled(listOf(SubagentState.CREATING)))
        assertFalse(allSubagentsSettled(listOf(SubagentState.COMPLETED, SubagentState.RUNNING)))
        assertTrue(
            allSubagentsSettled(
                listOf(SubagentState.COMPLETED, SubagentState.FAILED, SubagentState.CREATE_FAILED),
            ),
        )
    }

    @Test
    fun `completion cards slot after the group current at completion time`() {
        val groups = listOf(
            MessageGroup(ConversationItem.agent("g1", "a", createdAt = 100)),
            MessageGroup(ConversationItem.agent("g2", "b", createdAt = 200)),
            MessageGroup(ConversationItem.agent("g3", "c", createdAt = 300)),
        )
        val first = think("t1", ToolCallStatus.COMPLETED, completedAt = 150)
        val second = think("t2", ToolCallStatus.COMPLETED, completedAt = 250)
        val late = think("t3", ToolCallStatus.COMPLETED, completedAt = 900)

        val slots = completionBannerSlots(groups, listOf(late to 900L, second to 250L, first to 150L))

        assertEquals(listOf(first), slots[0])
        assertEquals(listOf(second), slots[1])
        assertEquals(listOf(late), slots[2])
    }

    @Test
    fun `completions before the first group clamp to the first slot in order`() {
        val groups = listOf(MessageGroup(ConversationItem.agent("g1", "a", createdAt = 100)))
        val first = think("t1", ToolCallStatus.COMPLETED, completedAt = 10)
        val second = think("t2", ToolCallStatus.COMPLETED, completedAt = 20)

        val slots = completionBannerSlots(groups, listOf(second to 20L, first to 10L))

        assertEquals(listOf(first, second), slots[0])
    }

    @Test
    fun `no groups or no completions yield no slots`() {
        val slots: Map<Int, List<ConversationItem>> = completionBannerSlots(emptyList(), emptyList())
        assertTrue(slots.isEmpty())
    }

    @Test
    fun `three completion cards across groups share one between-card gap`() {
        val groups = listOf(
            MessageGroup(ConversationItem.agent("g1", "a", createdAt = 100)),
            MessageGroup(ConversationItem.agent("g2", "b", createdAt = 200)),
            MessageGroup(ConversationItem.agent("g3", "c", createdAt = 300)),
        )
        val first = think("t1", ToolCallStatus.COMPLETED, completedAt = 150)
        val second = think("t2", ToolCallStatus.COMPLETED, completedAt = 250)
        val third = think("t3", ToolCallStatus.COMPLETED, completedAt = 350)

        val slots = completionBannerSlots(groups, listOf(first to 150L, second to 250L, third to 350L))
        assertEquals(setOf(0, 1, 2), slots.keys)

        val spacings = completionCardSpacings(
            completionBanners = slots,
            groupIndices = listOf(0, 1, 2),
            firstTop = SubagentCompletionSpacing.AFTER_MODULE,
        )
        val ordered = listOf(0, 1, 2).map { groupIndex ->
            spacings.getValue(groupIndex to 0)
        }

        assertEquals(listOf(12, 8, 8), ordered.map { it.top })
        assertEquals(listOf(0, 0, 14), ordered.map { it.bottom })
        assertEquals(listOf(8, 8), ordered.zipWithNext { before, after -> before.bottom + after.top })
    }

    @Test
    fun `process final body uses text spacing before its first completion card`() {
        val groups = groupMessages(
            listOf(
                ConversationItem.thought("t1", "thinking", createdAt = 100),
                ConversationItem.agent("a1", "final answer", createdAt = 200),
            ),
        )
        val row = conversationRows(groups).single() as ConversationRow.Process
        val finalBody = row.finalBody ?: error("final body should stay outside the activity fold")
        val completed = think("t2", ToolCallStatus.COMPLETED, completedAt = 200)
        val slots = completionBannerSlots(groups, listOf(completed to 200L))

        assertEquals(listOf(completed), slots[finalBody.index])
        val spacing = completionCardSpacings(
            completionBanners = slots,
            groupIndices = listOf(finalBody.index),
            firstTop = completionBannerFirstTop(finalBody.group.parent),
        ).getValue(finalBody.index to 0)

        assertEquals(SubagentCompletionSpacing.AFTER_TEXT, spacing.top)
        assertEquals(SubagentCompletionSpacing.AFTER_LAST_CARD, spacing.bottom)
    }
}
