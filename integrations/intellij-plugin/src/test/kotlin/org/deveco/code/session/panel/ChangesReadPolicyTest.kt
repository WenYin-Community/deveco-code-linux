package org.deveco.code.session.panel

import org.deveco.code.acp.DevEcoHttpApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ChangesReadPolicyTest {
    @Test
    fun `non-git staged committed and branch never read the repository`() {
        for (filter in listOf(ChangesFilter.STAGED, ChangesFilter.COMMITTED, ChangesFilter.BRANCH)) {
            assertFalse(filter.name, changeReadsRepository(filter, vcsAvailable = false))
        }
        assertTrue(changeReadsRepository(ChangesFilter.UNCOMMITTED, vcsAvailable = false))
        assertTrue(changeReadsRepository(ChangesFilter.UNSTAGED, vcsAvailable = false))
    }

    @Test
    fun `session fallback is limited to uncommitted and unstaged without git`() {
        assertTrue(changeUsesSessionFallback(ChangesFilter.UNCOMMITTED, false))
        assertTrue(changeUsesSessionFallback(ChangesFilter.UNSTAGED, false))
        assertFalse(changeUsesSessionFallback(ChangesFilter.STAGED, false))
        assertFalse(changeUsesSessionFallback(ChangesFilter.UNCOMMITTED, true))
    }

    @Test
    fun `summary mapping keeps counts without text or LCS input`() {
        val summary = DevEcoHttpApi.VcsDiffSummary(
            base = null,
            files = listOf(
                DevEcoHttpApi.FileEditDiff("b.txt", 4, 2, null, null, status = "modified"),
                DevEcoHttpApi.FileEditDiff("a.txt", 1, 0, null, null, status = "added"),
            ),
        )

        val entries = summaryChangeEntries(summary)

        assertEquals(listOf("a.txt", "b.txt"), entries.map { it.path })
        assertEquals(4, entries.last().additions)
        assertEquals(2, entries.last().deletions)
        assertEquals(null, entries.last().beforeText)
        assertEquals(null, entries.last().afterText)
    }

    @Test
    fun `detail read and response gates reject terminal or superseded entries`() {
        val entry = ChangeEntry("a.txt", ChangeStatus.MODIFIED, 1, 1, null, null)
        assertTrue(entry.needsDetailRead())
        assertFalse(entry.copy(binary = true).needsDetailRead())
        assertFalse(entry.copy(truncated = true).needsDetailRead())
        assertFalse(entry.copy(noTextDiff = true).needsDetailRead())
        assertFalse(entry.copy(beforeText = "old", afterText = "new").needsDetailRead())

        assertTrue(changeDetailResponseIsCurrent(3, 3, ChangesFilter.UNSTAGED, ChangesFilter.UNSTAGED))
        assertFalse(changeDetailResponseIsCurrent(2, 3, ChangesFilter.UNSTAGED, ChangesFilter.UNSTAGED))
        assertFalse(changeDetailResponseIsCurrent(3, 3, ChangesFilter.UNSTAGED, ChangesFilter.STAGED))
        assertFalse(
            changeDetailResponseIsCurrent(
                3,
                3,
                ChangesFilter.BRANCH,
                ChangesFilter.BRANCH,
                "refs/heads/a",
                "refs/heads/b",
            ),
        )
    }
}
