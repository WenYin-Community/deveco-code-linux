package org.deveco.code.session.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Stored card entries against the same turn rebuilt from the transcript. */
internal class TurnChangeUndoMergeTest {
    @Test
    fun `a complete stored card is the authority for its own path`() {
        val stored = listOf(change("a.txt", before = "a0", after = "a1"))
        val rebuilt = listOf(change("a.txt", before = "other-before", after = "other-after"))

        val resolved = resolveTurnChangesForUndo(stored, rebuilt, basePath = null)

        val ready = resolved as TurnChangeUndoResolution.Ready
        assertEquals(listOf("a.txt"), ready.changes.map { it.path })
        assertEquals("a0", ready.changes.single().beforeText)
        assertEquals("a1", ready.changes.single().afterText)
    }

    @Test
    fun `a path only the transcript reports joins the group`() {
        val stored = listOf(change("a.txt", before = "a0", after = "a1"))
        val rebuilt = listOf(
            change("a.txt", before = "a0", after = "a1"),
            change("b.txt", before = "b0", after = "b1"),
        )

        val resolved = resolveTurnChangesForUndo(stored, rebuilt, basePath = null)

        val ready = resolved as TurnChangeUndoResolution.Ready
        assertEquals(listOf("a.txt", "b.txt"), ready.changes.map { it.path })
    }

    @Test
    fun `an extra rebuilt path must be complete and non-move`() {
        val stored = listOf(change("a.txt", before = "a0", after = "a1"))
        val incomplete = change("b.txt", before = "b0", after = null)
        val identical = change("b.txt", before = "same", after = "same")
        val move = change("b.txt", before = "b0", after = "b1", isMove = true)

        listOf(incomplete, identical, move).forEach { rebuilt ->
            assertEquals(
                TurnChangeUndoResolution.Rejected("session.action.error.turnChangesData", "b.txt"),
                resolveTurnChangesForUndo(stored, listOf(rebuilt), basePath = null),
            )
        }
    }

    @Test
    fun `paths are compared in their normalized form`() {
        val stored = listOf(change("entry\\Index.ets", before = "a0", after = "a1"))
        val rebuilt = listOf(change("entry/Index.ets", before = "a0", after = "a1"))

        val resolved = resolveTurnChangesForUndo(stored, rebuilt, basePath = null)

        val ready = resolved as TurnChangeUndoResolution.Ready
        assertEquals(1, ready.changes.size)
        assertTrue(ready.changes.single().hasReversibleSides())
    }

    @Test
    fun `a missing stored side is filled only by a complete rebuild`() {
        val stored = listOf(
            ChangeEntry(
                path = "a.txt",
                status = ChangeStatus.MODIFIED,
                additions = -1,
                deletions = -1,
                beforeText = null,
                afterText = "a1",
                hasFullSnapshot = true,
                beforeExists = true,
                afterExists = true,
            ),
        )
        val rebuilt = listOf(change("a.txt", before = "a0", after = "a1"))

        val resolved = resolveTurnChangesForUndo(stored, rebuilt, basePath = null)

        val ready = resolved as TurnChangeUndoResolution.Ready
        assertEquals("a0", ready.changes.single().beforeText)
        assertTrue(ready.changes.single().hasReversibleSides())
    }

    private fun change(path: String, before: String?, after: String?, isMove: Boolean = false) = ChangeEntry(
        path = path,
        status = ChangeStatus.MODIFIED,
        additions = 1,
        deletions = 1,
        beforeText = before,
        afterText = after,
        hasFullSnapshot = true,
        beforeExists = true,
        afterExists = true,
        isMove = isMove,
    )
}
