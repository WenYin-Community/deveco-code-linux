package org.deveco.code.session.turn

import org.deveco.code.session.model.conversation.ActivityError
import org.deveco.code.session.model.conversation.ActivityResult
import org.deveco.code.session.model.conversation.IncompleteReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

internal class PromptTurnTest {
    @Test
    fun `watchdog timeout completes the active turn once`() {
        val claimed = AtomicBoolean(false)
        val completions = mutableListOf<ActivityResult>()
        val handler = timeoutCompletionHandler("turn-1") { result ->
            if (claimCompletion(isCurrentTurn = true, claimed = claimed)) {
                completions.add(result)
            }
        }

        handler("other-turn", "ignored")
        handler("turn-1", "Session prompt timed out")
        handler("turn-1", "late timeout")

        assertEquals(
            listOf(ActivityResult.Failed(ActivityError(message = "Session prompt timed out"))),
            completions,
        )
        assertFalse(claimCompletion(isCurrentTurn = true, claimed = claimed))
        assertTrue(claimCompletion(isCurrentTurn = true, claimed = AtomicBoolean(false)))
        assertFalse(claimCompletion(isCurrentTurn = false, claimed = AtomicBoolean(false)))
    }

    @Test
    fun `canonical failure supplies the reason without changing acp terminal kind`() {
        val acp = ActivityResult.Failed(ActivityError(message = "send failed"))
        val canonical = ActivityResult.Failed(
            ActivityError(name = "APIError", message = "login failed", statusCode = 401),
        )

        assertEquals(canonical, acp.withCanonicalFailureReason(canonical))
        assertEquals(acp, acp.withCanonicalFailureReason(ActivityResult.Completed))
        assertEquals(
            ActivityResult.Incomplete(IncompleteReason.REFUSED),
            ActivityResult.Incomplete(IncompleteReason.REFUSED).withCanonicalFailureReason(canonical),
        )
    }
}
