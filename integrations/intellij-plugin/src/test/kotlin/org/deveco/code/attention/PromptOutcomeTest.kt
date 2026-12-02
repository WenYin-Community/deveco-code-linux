package org.deveco.code.attention

import org.deveco.code.session.model.conversation.ActivityError
import org.deveco.code.session.model.conversation.ActivityResult
import org.deveco.code.session.model.conversation.IncompleteReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PromptOutcomeTest {

    @Test
    fun `a completed turn is done`() {
        assertEquals(AttentionEvent.DONE, attentionEventFor(ActivityResult.Completed))
    }

    @Test
    fun `a failed turn is an error`() {
        assertEquals(
            AttentionEvent.ERROR,
            attentionEventFor(ActivityResult.Failed(ActivityError(message = "boom"))),
        )
    }

    @Test
    fun `a refusal is an error`() {
        assertEquals(
            AttentionEvent.ERROR,
            attentionEventFor(ActivityResult.Incomplete(IncompleteReason.REFUSED)),
        )
    }

    @Test
    fun `token, request and output limits are errors`() {
        assertEquals(
            AttentionEvent.ERROR,
            attentionEventFor(ActivityResult.Incomplete(IncompleteReason.MAX_TOKENS)),
        )
        assertEquals(
            AttentionEvent.ERROR,
            attentionEventFor(ActivityResult.Incomplete(IncompleteReason.MAX_TURN_REQUESTS)),
        )
        assertEquals(
            AttentionEvent.ERROR,
            attentionEventFor(ActivityResult.Incomplete(IncompleteReason.OUTPUT_LENGTH)),
        )
    }

    @Test
    fun `an unexplained incomplete turn keeps the old done behaviour`() {
        assertEquals(
            AttentionEvent.DONE,
            attentionEventFor(ActivityResult.Incomplete(IncompleteReason.UNKNOWN)),
        )
    }

    @Test
    fun `user cancellation stays silent`() {
        assertNull(attentionEventFor(ActivityResult.Cancelled()))
    }

    @Test
    fun `a running or unknown result never notifies`() {
        assertNull(attentionEventFor(ActivityResult.Running))
        assertNull(attentionEventFor(ActivityResult.Unknown))
    }
}
