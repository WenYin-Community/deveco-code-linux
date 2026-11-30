package org.deveco.code.session.turn

import org.deveco.code.session.model.conversation.ActivityError
import org.deveco.code.session.model.conversation.ActivityResult
import org.deveco.code.session.model.conversation.AssistantContentState
import org.deveco.code.session.model.conversation.ConversationItem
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
