package org.deveco.code.session.turn

import org.deveco.code.session.model.conversation.ActivityError
import org.deveco.code.session.model.conversation.ActivityResult
import org.deveco.code.session.model.conversation.AssistantContentState
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.newTurnBoundary
import org.deveco.code.session.ui.messages.tool.ToolItemTestFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class PromptRecoveryTest {
    @Test
    fun `recovers undispatched cancelled prompt`() {
        assertTrue(settled(ActivityResult.Cancelled()).recoversDroppedPrompt())
    }

    @Test
    fun `recovers undispatched failed prompt`() {
        assertTrue(
            settled(ActivityResult.Failed(ActivityError(message = "boom")))
                .recoversDroppedPrompt(),
        )
    }

    @Test
    fun `ignores dispatched failure`() {
        assertFalse(
            settled(
                ActivityResult.Failed(ActivityError(message = "boom")),
                dispatched = true,
            ).recoversDroppedPrompt(),
        )
    }

    @Test
    fun `ignores completed prompt`() {
        assertFalse(settled(ActivityResult.Completed).recoversDroppedPrompt())
    }

    @Test
    fun `ignores refined settlement`() {
        assertFalse(settled(ActivityResult.Cancelled(), refined = true).recoversDroppedPrompt())
    }

    @Test
    fun `ignores started event`() {
        assertFalse(TurnEvent.Started("session", "activity").recoversDroppedPrompt())
    }

    @Test
    fun `a requested stop owns a late terminal error`() {
        assertTrue(
            terminalErrorOutcome(
                stopRequested = true,
                error = ActivityError(message = "boom", type = "CreditInsufficient"),
            ) is ActivityResult.Cancelled,
        )
    }

    @Test
    fun `a terminal error without a stop remains failed`() {
        assertEquals(
            ActivityResult.Failed(ActivityError(message = "boom", type = "CreditInsufficient")),
            terminalErrorOutcome(
                stopRequested = false,
                error = ActivityError(message = "boom", type = "CreditInsufficient"),
            ),
        )
    }

    @Test
    fun `undispatched cancellation recovers before the current-turn guard`() {
        val plan = planTurnCompletion(
            promptDispatched = false,
            cancelled = true,
            promptError = false,
            turnHadOutput = false,
            isCurrentTurn = false,
        )

        assertTrue(plan.recoverDroppedPrompt)
        assertFalse(plan.consumeRecovery)
        assertFalse(plan.settle)
    }

    @Test
    fun `dispatched no-output cancellation retracts before the current-turn guard`() {
        val plan = planTurnCompletion(
            promptDispatched = true,
            cancelled = true,
            promptError = false,
            turnHadOutput = false,
            isCurrentTurn = false,
        )

        assertTrue(plan.retractCancelledTurn)
        assertFalse(plan.consumeRecovery)
        assertFalse(plan.settle)
    }

    @Test
    fun `cancelled turn keeps its prompt after thinking starts`() {
        val items = listOf(
            ConversationItem.user("USER-1", "prompt", createdAt = 10),
            ConversationItem.thought("THOUGHT-1", "thinking", createdAt = 20),
        )
        val plan = planTurnCompletion(
            promptDispatched = true,
            cancelled = true,
            promptError = false,
            turnHadOutput = items.any(ConversationItem::hasGeneratedContent),
            isCurrentTurn = true,
        )

        assertFalse(plan.retractCancelledTurn)
    }

    @Test
    fun `cancelled turn keeps its prompt while a tool is still running`() {
        val items = listOf(
            ConversationItem.user("USER-1", "prompt", createdAt = 10),
            ToolItemTestFactory.create(status = com.agentclientprotocol.model.ToolCallStatus.IN_PROGRESS),
        )
        val plan = planTurnCompletion(
            promptDispatched = true,
            cancelled = true,
            promptError = false,
            turnHadOutput = items.any(ConversationItem::hasGeneratedContent),
            isCurrentTurn = true,
        )

        assertFalse(plan.retractCancelledTurn)
    }

    @Test
    fun `cancelled turn without generated content still retracts`() {
        val items = listOf(ConversationItem.user("USER-1", "prompt", createdAt = 10))
        val plan = planTurnCompletion(
            promptDispatched = true,
            cancelled = true,
            promptError = false,
            turnHadOutput = items.any(ConversationItem::hasGeneratedContent),
            isCurrentTurn = true,
        )

        assertTrue(plan.retractCancelledTurn)
    }

    @Test
    fun `dropped turn range includes snapshot-painted rows and stops at the next turn`() {
        val items = listOf(
            ConversationItem.user("USER-1", "prompt", createdAt = 10),
            ConversationItem.agent(
                "AGENT-local",
                "",
                state = AssistantContentState.Failed("boom"),
                createdAt = 20,
            ),
            ConversationItem.agent("snapshot-a", "late answer", createdAt = 30),
            ConversationItem.user("USER-internal", "note", internalOnly = true, createdAt = 35),
            ConversationItem.agent("snapshot-b", "same turn", createdAt = 40),
            ConversationItem.user("USER-2", "next prompt", createdAt = 50),
        )

        assertEquals(0..4, droppedTurnRange(items, userItemId = "USER-1", turnStartMs = 5))
    }

    @Test
    fun `dropped turn range stops at an invisible turn boundary`() {
        val items = listOf(
            ConversationItem.user("USER-1", "prompt", createdAt = 10),
            ConversationItem.agent("AGENT-1", "", createdAt = 20),
            newTurnBoundary("TURN-next"),
            ConversationItem.agent("AGENT-2", "next answer", createdAt = 30),
        )

        assertEquals(0..1, droppedTurnRange(items, userItemId = "USER-1", turnStartMs = 5))
    }

    @Test
    fun `recovery keeps failed error card but removes interrupted shells`() {
        val interrupted = ConversationItem.agent(
            id = "interrupted",
            text = "",
            state = AssistantContentState.Interrupted(),
            createdAt = 10,
        )
        val failed = ConversationItem.agent(
            id = "failed",
            text = "",
            state = AssistantContentState.Failed("boom"),
            createdAt = 10,
        )

        assertTrue(isAbortedAgentShell(interrupted, 1))
        assertFalse(isAbortedAgentShell(failed, 1))
    }

    private fun settled(result: ActivityResult, dispatched: Boolean = false, refined: Boolean = false) =
        TurnEvent.Settled(
            sessionId = "session",
            activityId = "activity",
            result = result,
            userMessageId = null,
            dispatched = dispatched,
            submittedFromComposer = true,
            refined = refined,
        )
}
