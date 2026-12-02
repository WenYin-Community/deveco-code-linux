package org.deveco.code.session.panel

import org.deveco.code.acp.DevEcoHttpApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Core undo contract: write the exact pre-turn file content, never a hunk. */
internal class TurnChangeSnapshotTest {
    @Test
    fun `modified file is reverted to complete before text`() {
        val change = change(ChangeStatus.MODIFIED, before = "line 10\n", after = "line 10\nline 11\n")

        assertEquals("line 10\n", change.undoText())
    }

    @Test
    fun `added file is removed on undo`() {
        val change = change(ChangeStatus.ADDED, before = "", after = "line 11\n")

        assertEquals("", change.undoText())
    }

    @Test
    fun `deleted file is restored on undo`() {
        val change = change(ChangeStatus.DELETED, before = "line 11\n", after = "")

        assertEquals("line 11\n", change.undoText())
    }

    @Test
    fun `hunk-only card is never writable as a whole file`() {
        val change = change(
            ChangeStatus.MODIFIED,
            before = " line 10",
            after = "+line 11",
            fullSnapshot = false,
        )

        assertNull(change.undoText())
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
