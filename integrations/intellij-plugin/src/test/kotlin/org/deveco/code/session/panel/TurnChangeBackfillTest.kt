package org.deveco.code.session.panel

import org.deveco.code.session.model.conversation.ConversationItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class TurnChangeBackfillTest {
    @Test
    fun `healthy existing card does not hide a missing newest turn`() {
        val persisted = mapOf(0 to snapshot("first.md"))

        assertTrue(turnChangeSnapshotsNeedBackfill(persisted, completedTurns = 2))
    }

    @Test
    fun `all completed turn cards present needs no backfill`() {
        val persisted = mapOf(
            0 to snapshot("first.md"),
            1 to snapshot("second.md"),
        )

        assertFalse(turnChangeSnapshotsNeedBackfill(persisted, completedTurns = 2))
    }

    @Test
    fun `empty or unhealthy card still needs backfill`() {
        assertTrue(turnChangeSnapshotsNeedBackfill(emptyMap(), completedTurns = 1))
        assertTrue(
            turnChangeSnapshotsNeedBackfill(
                mapOf(0 to snapshot("first.md").copy(changes = emptyList())),
                completedTurns = 1,
            ),
        )
    }

    @Test
    fun `active prompt is excluded from completed cards`() {
        val cards = listOf(
            ConversationItem.user(id = "u1", text = "first"),
            ConversationItem.user(id = "u2", text = "second"),
        )

        assertEquals(listOf("u1"), completedTurnCards(cards, turnActive = true).map { it.id })
        assertEquals(listOf("u1", "u2"), completedTurnCards(cards, turnActive = false).map { it.id })
    }

    private fun snapshot(path: String) = TurnChangeSnapshot(
        changes = listOf(
            ChangeEntry(
                path = path,
                status = ChangeStatus.ADDED,
                additions = 1,
                deletions = 0,
                beforeText = null,
                afterText = "line\n",
                hasFullSnapshot = true,
                beforeExists = false,
                afterExists = true,
            ),
        ),
        fromTools = true,
    )
}
