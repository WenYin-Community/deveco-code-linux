package org.deveco.code.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class EditFailureGuardTest {
    @Test
    fun `ordinary send is blocked while edit state or revert is pending`() {
        assertTrue(
            promptSendBlockedByEditState(
                editSubmitting = true,
                editUncertain = false,
                revertPending = false,
                allowDuringEdit = false,
            ),
        )
        assertTrue(
            promptSendBlockedByEditState(
                editSubmitting = false,
                editUncertain = true,
                revertPending = false,
                allowDuringEdit = false,
            ),
        )
        assertTrue(
            promptSendBlockedByEditState(
                editSubmitting = false,
                editUncertain = false,
                revertPending = true,
                allowDuringEdit = false,
            ),
        )
        assertFalse(
            promptSendBlockedByEditState(
                editSubmitting = true,
                editUncertain = true,
                revertPending = true,
                allowDuringEdit = true,
            ),
        )
    }

    @Test
    fun `pending send is blocked while edit state or revert is pending`() {
        assertTrue(
            pendingPromptSendBlockedByEditState(
                editSubmitting = true,
                editUncertain = false,
                revertPending = false,
            ),
        )
        assertTrue(
            pendingPromptSendBlockedByEditState(
                editSubmitting = false,
                editUncertain = true,
                revertPending = false,
            ),
        )
        assertTrue(
            pendingPromptSendBlockedByEditState(
                editSubmitting = false,
                editUncertain = false,
                revertPending = true,
            ),
        )
        assertFalse(
            pendingPromptSendBlockedByEditState(
                editSubmitting = false,
                editUncertain = false,
                revertPending = false,
            ),
        )
    }

    @Test
    fun `only the same edit may resume a retained revert`() {
        assertTrue(
            retainedEditCanResume(
                editSubmitting = false,
                editUncertain = false,
                revertPending = true,
                sourceServerId = "user-1",
                retainedSourceServerId = "user-1",
            ),
        )
        assertFalse(
            retainedEditCanResume(
                editSubmitting = false,
                editUncertain = false,
                revertPending = true,
                sourceServerId = "user-2",
                retainedSourceServerId = "user-1",
            ),
        )
        assertTrue(
            retainedEditCanResume(
                editSubmitting = false,
                editUncertain = false,
                revertPending = false,
                sourceServerId = "user-2",
                retainedSourceServerId = null,
            ),
        )
        assertFalse(
            retainedEditCanResume(
                editSubmitting = false,
                editUncertain = true,
                revertPending = true,
                sourceServerId = "user-1",
                retainedSourceServerId = "user-1",
            ),
        )
    }

    @Test
    fun `finished edit keeps an unknown revert until cleanup is confirmed`() {
        assertEquals(
            EditRequestFinishedSettlement.RELEASE,
            editRequestFinishedSettlement(accepted = true, hasRevert = null),
        )
        assertEquals(
            EditRequestFinishedSettlement.RELEASE,
            editRequestFinishedSettlement(accepted = false, hasRevert = false),
        )
        assertEquals(
            EditRequestFinishedSettlement.KEEP_REVERT,
            editRequestFinishedSettlement(accepted = false, hasRevert = true),
        )
        assertEquals(
            EditRequestFinishedSettlement.UNKNOWN,
            editRequestFinishedSettlement(accepted = false, hasRevert = null),
        )
        assertEquals(
            EditRequestFinishedSettlement.UNKNOWN,
            editRequestFinishedSettlement(accepted = null, hasRevert = null),
        )
    }
}
