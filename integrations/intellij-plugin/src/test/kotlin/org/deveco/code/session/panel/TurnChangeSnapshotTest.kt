package org.deveco.code.session.panel

import org.deveco.code.acp.DevEcoHttpApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Core undo contract: write the exact pre-turn file content, never a hunk. */
internal class TurnChangeSnapshotTest {
    @Test
    fun `modified file exposes complete sides in both directions`() {
        val change = change(ChangeStatus.MODIFIED, before = "line 10\n", after = "line 10\nline 11\n")

        assertEquals(ChangeFileSide(true, "line 10\n"), change.beforeSide())
        assertEquals(ChangeFileSide(true, "line 10\nline 11\n"), change.afterSide())
        assertEquals(change.afterSide(), change.leaveSide(undone = false))
        assertEquals(change.beforeSide(), change.targetSide(undone = false))
        assertEquals(change.beforeSide(), change.leaveSide(undone = true))
        assertEquals(change.afterSide(), change.targetSide(undone = true))
    }

    @Test
    fun `added file has an absent before side not an empty file`() {
        val change = change(ChangeStatus.ADDED, before = null, after = "line 11\n")

        assertEquals(ChangeFileSide(false, null), change.beforeSide())
        assertEquals(ChangeFileSide(true, "line 11\n"), change.afterSide())
        assertEquals(true, change.hasReversibleSides())
    }

    @Test
    fun `old card without a full snapshot is not writable`() {
        val change = change(
            ChangeStatus.ADDED,
            before = null,
            after = null,
            fullSnapshot = false,
        )

        assertNull(change.beforeSide())
        assertNull(change.afterSide())
        assertEquals(false, change.hasReversibleSides())
    }

    @Test
    fun `deleted file is restored on undo`() {
        val change = change(ChangeStatus.DELETED, before = "line 11\n", after = null)

        assertEquals(ChangeFileSide(true, "line 11\n"), change.beforeSide())
        assertEquals(ChangeFileSide(false, null), change.afterSide())
    }

    @Test
    fun `hunk-only card is never writable as a whole file`() {
        val change = change(
            ChangeStatus.MODIFIED,
            before = " line 10",
            after = "+line 11",
            fullSnapshot = false,
        )

        assertNull(change.beforeSide())
        assertNull(change.afterSide())
    }

    @Test
    fun `undone snapshot keeps its persisted counts`() {
        val change = change(
            ChangeStatus.MODIFIED,
            before = "a\n",
            after = "a\nb\n",
            additions = 0,
        )
        val snapshot = TurnChangeSnapshot(listOf(change), fromTools = true, undone = true)

        val repaired = applyTurnDiffCounts(
            snapshot,
            listOf(DevEcoHttpApi.FileEditDiff("note.md", 2, 1, null, null)),
            basePath = "",
        )

        assertEquals(snapshot, repaired)
    }

    @Test
    fun `an added card normalizes counts from its absent before and complete after`() {
        val added = change(
            ChangeStatus.ADDED,
            before = null,
            after = "one\ntwo\nthree\n",
            additions = 1,
            deletions = 1,
        ).copy(beforeExists = false, afterExists = true)

        val normalized = added.normalizedTurnCounts()

        assertEquals(3, normalized.additions)
        assertEquals(0, normalized.deletions)
    }

    private fun change(
        status: ChangeStatus,
        before: String?,
        after: String?,
        fullSnapshot: Boolean = true,
        additions: Int = 1,
        deletions: Int = 0,
        path: String = "note.md",
    ) = ChangeEntry(
        path = path,
        status = status,
        additions = additions,
        deletions = deletions,
        beforeText = before,
        afterText = after,
        hasFullSnapshot = fullSnapshot,
    )
}
