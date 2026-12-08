package org.deveco.code.session.replay

import org.deveco.code.session.model.conversation.ActivityError
import org.deveco.code.session.model.conversation.ActivityResult
import org.deveco.code.session.model.conversation.IncompleteReason
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class CanonicalResultPrecedenceTest {

    private val failed = ActivityResult.Failed(ActivityError(name = "APIError", message = "boom"))
    private val incomplete = ActivityResult.Incomplete(IncompleteReason.OUTPUT_LENGTH)

    @Test
    fun `a delivered reply is never rewritten by a late canonical failure`() {
        assertFalse(ActivityResult.Completed.mayBeRefinedBy(failed))
        assertFalse(ActivityResult.Completed.mayBeRefinedBy(ActivityResult.Cancelled()))
        assertFalse(ActivityResult.Completed.mayBeRefinedBy(incomplete))
    }

    @Test
    fun `a cancelled turn is not revived by a canonical completion`() {
        assertFalse(ActivityResult.Cancelled().mayBeRefinedBy(ActivityResult.Completed))
        assertFalse(ActivityResult.Cancelled().mayBeRefinedBy(failed))
    }

    @Test
    fun `a provisional failure may be corrected by durable success`() {
        assertTrue(failed.mayBeRefinedBy(ActivityResult.Completed))
        assertTrue(incomplete.mayBeRefinedBy(ActivityResult.Completed))
    }

    @Test
    fun `refining to the same terminal keeps richer canonical details`() {
        assertTrue(ActivityResult.Completed.mayBeRefinedBy(ActivityResult.Completed))
        assertTrue(ActivityResult.Cancelled().mayBeRefinedBy(ActivityResult.Cancelled(ActivityError("aborted"))))
        assertTrue(failed.mayBeRefinedBy(ActivityResult.Failed(ActivityError(name = "Other"))))
    }
}
