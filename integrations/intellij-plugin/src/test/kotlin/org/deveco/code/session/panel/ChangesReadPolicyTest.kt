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
    fun `unchanged summary keeps loaded detail and reports no material change`() {
        val base = DevEcoHttpApi.VcsBase("ok", "develop", "refs/heads/develop", null)
        val summary = DevEcoHttpApi.VcsDiffSummary(
            base = base,
            files = listOf(DevEcoHttpApi.FileEditDiff("a.txt", 1, 0, null, null, status = "added")),
        )
        val loaded = listOf(ChangeEntry("a.txt", ChangeStatus.ADDED, 1, 0, "old", "new"))

        val applied = applySummaryToEntries(loaded, base, summary)

        assertFalse(applied.materialChange)
        assertEquals("old", applied.entries.single().beforeText)
        assertEquals("new", applied.entries.single().afterText)
    }

    @Test
    fun `summary change keeps unchanged rows and clears detail only on changed rows`() {
        val base = DevEcoHttpApi.VcsBase("ok", "develop", "refs/heads/develop", null)
        val loaded = listOf(
            ChangeEntry("same.txt", ChangeStatus.MODIFIED, 1, 1, "same-old", "same-new"),
            ChangeEntry("changed.txt", ChangeStatus.MODIFIED, 1, 1, "old", "new"),
        )
        val summary = DevEcoHttpApi.VcsDiffSummary(
            base = base,
            files = listOf(
                DevEcoHttpApi.FileEditDiff("same.txt", 1, 1, null, null, status = "modified"),
                DevEcoHttpApi.FileEditDiff("changed.txt", 2, 1, null, null, status = "modified"),
            ),
        )

        val applied = applySummaryToEntries(loaded, base, summary)

        assertTrue(applied.materialChange)
        val same = applied.entries.first { it.path == "same.txt" }
        val changed = applied.entries.first { it.path == "changed.txt" }
        assertEquals("same-old", same.beforeText)
        assertEquals("same-new", same.afterText)
        assertEquals(null, changed.beforeText)
        assertEquals(null, changed.afterText)
    }

    @Test
    fun `base change drops loaded detail even when the file list is unchanged`() {
        val oldBase = DevEcoHttpApi.VcsBase("ok", "develop", "refs/heads/develop", "a")
        val newBase = oldBase.copy(mergeBase = "b")
        val loaded = listOf(ChangeEntry("a.txt", ChangeStatus.MODIFIED, 1, 1, "old", "new"))
        val summary = DevEcoHttpApi.VcsDiffSummary(
            base = newBase,
            files = listOf(DevEcoHttpApi.FileEditDiff("a.txt", 1, 1, null, null, status = "modified")),
        )

        val applied = applySummaryToEntries(loaded, oldBase, summary)

        assertTrue(applied.materialChange)
        assertEquals(null, applied.entries.single().beforeText)
    }

    @Test
    fun `base options are only invalidated when the repository identity changes`() {
        val info = DevEcoHttpApi.VcsInfo(isGit = true, branch = "main", defaultBranch = "main", detached = false)

        assertFalse(vcsIdentityChanged(info, info.copy()))
        assertTrue(vcsIdentityChanged(info, info.copy(branch = "feature")))
        assertTrue(vcsIdentityChanged(info, info.copy(defaultBranch = "develop")))
        assertTrue(vcsIdentityChanged(info, info.copy(isGit = false)))
        assertTrue(vcsIdentityChanged(null, info))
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

    @Test
    fun `artifacts keep every added session file and no other status`() {
        val diffs = listOf(
            DevEcoHttpApi.FileEditDiff("b.txt", 2, 0, null, null, status = "added"),
            DevEcoHttpApi.FileEditDiff("edit.txt", 1, 1, null, null, status = "modified"),
            DevEcoHttpApi.FileEditDiff("a.txt", 1, 0, null, null, status = "added"),
            DevEcoHttpApi.FileEditDiff("gone.txt", 0, 2, null, null, status = "deleted"),
        )

        val artifacts = artifactEntries(diffs, fallback = emptyList())

        assertEquals(listOf("a.txt", "b.txt"), artifacts.map { it.path })
        assertTrue(artifacts.all { it.status == ChangeStatus.ADDED })
    }

    @Test
    fun `artifacts use the non-git session fallback without being limited to one turn`() {
        val fallback = listOf(
            ChangeEntry("second.txt", ChangeStatus.ADDED, 1, 0, null, null),
            ChangeEntry("edited.txt", ChangeStatus.MODIFIED, 1, 1, null, null),
            ChangeEntry("first.txt", ChangeStatus.ADDED, 2, 0, null, null),
        )

        val artifacts = artifactEntries(emptyList(), fallback)

        assertEquals(listOf("first.txt", "second.txt"), artifacts.map { it.path })
    }
}
