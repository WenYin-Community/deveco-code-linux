package org.deveco.code.session.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Why a turn's change card may not be reverted, as a message key. */
internal class TurnChangeRevertGateTest {
    @Test
    fun `a fully reversible group is allowed`() {
        assertNull(turnChangeRevertBlockedKey(listOf(change("a.txt", "a0", "a1"))))
    }

    @Test
    fun `an empty group cannot be reverted`() {
        assertEquals("session.action.error.turnChangesData", turnChangeRevertBlockedKey(emptyList()))
    }

    @Test
    fun `one move blocks every file of the turn`() {
        val changes = listOf(
            change("a.txt", "a0", "a1"),
            change("b.txt", "b0", "b1").copy(isMove = true),
        )

        assertEquals("session.action.error.turnChangesMove", turnChangeRevertBlockedKey(changes))
    }

    @Test
    fun `one file without two complete sides blocks the turn`() {
        val hunkOnly = ChangeEntry(
            path = "b.txt",
            status = ChangeStatus.MODIFIED,
            additions = 1,
            deletions = 1,
            beforeText = null,
            afterText = null,
        )

        assertEquals(
            "session.action.error.turnChangesData",
            turnChangeRevertBlockedKey(listOf(change("a.txt", "a0", "a1"), hunkOnly)),
        )
    }

    @Test
    fun `identical sides would be a successful no-op and are blocked`() {
        assertEquals(
            "session.action.error.turnChangesData",
            turnChangeRevertBlockedKey(listOf(change("a.txt", "same", "same"))),
        )
    }

    private fun change(path: String, before: String, after: String) = ChangeEntry(
        path = path,
        status = ChangeStatus.MODIFIED,
        additions = 1,
        deletions = 1,
        beforeText = before,
        afterText = after,
        hasFullSnapshot = true,
        beforeExists = true,
        afterExists = true,
    )
}
