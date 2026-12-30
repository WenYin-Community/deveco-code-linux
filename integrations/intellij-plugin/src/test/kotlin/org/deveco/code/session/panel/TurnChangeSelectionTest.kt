package org.deveco.code.session.panel

import org.deveco.code.session.model.conversation.ConversationItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

internal class TurnChangeSelectionTest {
    @Test
    fun `latest nonempty card is selected unchanged`() {
        val latest = change("latest.md")
        val selected = lastChangedTurnChangeEntries(
            cards = listOf(user("u1"), user("u2")),
            turnActive = false,
            turnChanges = mapOf(
                0 to TurnChangeSnapshot(listOf(change("older.md")), fromTools = true),
                1 to TurnChangeSnapshot(listOf(latest), fromTools = true),
            ),
        )

        assertSame(latest, selected.single())
    }

    @Test
    fun `missing and empty newer cards fall back to the latest nonempty card`() {
        val older = change("older.md")
        val selected = lastChangedTurnChangeEntries(
            cards = listOf(user("u1"), user("u2"), user("u3"), user("u4")),
            turnActive = false,
            turnChanges = mapOf(
                0 to TurnChangeSnapshot(listOf(older), fromTools = true),
                1 to TurnChangeSnapshot(emptyList(), fromTools = true),
                2 to TurnChangeSnapshot(
                    listOf(change("not-a-card.md").copy(ledgerManaged = false)),
                    fromTools = true,
                ),
            ),
        )

        assertSame(older, selected.single())
    }

    @Test
    fun `conversation without cards returns no changes`() {
        val selected = lastChangedTurnChangeEntries(
            cards = listOf(user("u1"), user("u2")),
            turnActive = false,
            turnChanges = mapOf(
                0 to TurnChangeSnapshot(emptyList(), fromTools = true),
            ),
        )

        assertEquals(emptyList<ChangeEntry>(), selected)
    }

    @Test
    fun `undone card is returned exactly as the card shows it`() {
        val undone = change("undone.md")
        val selected = lastChangedTurnChangeEntries(
            cards = listOf(user("u1")),
            turnActive = false,
            turnChanges = mapOf(
                0 to TurnChangeSnapshot(listOf(undone), fromTools = true, undone = true),
            ),
        )

        assertSame(undone, selected.single())
    }

    private fun user(id: String) = ConversationItem.user(id = id, text = id)

    private fun change(path: String) = ChangeEntry(
        path = path,
        status = ChangeStatus.MODIFIED,
        additions = 1,
        deletions = 1,
        beforeText = "before\n",
        afterText = "after\n",
        hasFullSnapshot = true,
        beforeExists = true,
        afterExists = true,
        ledgerManaged = true,
        ledgerReversible = true,
    )
}
