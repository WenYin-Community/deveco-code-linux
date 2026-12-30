package org.deveco.code.session.panel

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class TurnChangeRevertGateTest {
    @Test
    fun `only confirmed text rows qualify for the change card`() {
        val text = change("a.txt", "a0", "a1")
        assertTrue(text.isTurnCardEntry())
        assertFalse(text.copy(binary = true, hasFullSnapshot = false).isTurnCardEntry())
        assertFalse(text.copy(historyDiscontinuous = true).isTurnCardEntry())
        assertFalse(text.copy(ledgerManaged = false).isTurnCardEntry())
        assertFalse(text.copy(ledgerReversible = false).isTurnCardEntry())
        assertFalse(text.copy(isMove = true).isTurnCardEntry())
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
        ledgerManaged = true,
        ledgerReversible = true,
    )
}
