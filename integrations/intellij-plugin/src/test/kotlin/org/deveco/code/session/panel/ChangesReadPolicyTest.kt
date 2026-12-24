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
    fun `cached range details restore text with the cached summary`() {
        val summary = DevEcoHttpApi.VcsDiffSummary(
            base = null,
            files = listOf(
                DevEcoHttpApi.FileEditDiff("a.txt", -1, -1, null, null, status = "modified"),
            ),
        )
        val detail = DevEcoHttpApi.FileEditDiff("a.txt", 3, 1, "old", "new", status = "modified")

        val entry = summaryChangeEntries(summary, mapOf("a.txt" to detail)).single()

        assertEquals(3, entry.additions)
        assertEquals(1, entry.deletions)
        assertEquals("old", entry.beforeText)
        assertEquals("new", entry.afterText)
    }

    @Test
    fun `cached detail keeps counts already known from the summary`() {
        val summary = DevEcoHttpApi.VcsDiffSummary(
            base = null,
            files = listOf(
                DevEcoHttpApi.FileEditDiff("a.txt", 5, 2, null, null, status = "modified"),
            ),
        )
        val detail = DevEcoHttpApi.FileEditDiff("a.txt", 0, 0, "old", "new", status = "modified")

        val entry = summaryChangeEntries(summary, mapOf("a.txt" to detail)).single()

        assertEquals(5, entry.additions)
        assertEquals(2, entry.deletions)
        assertEquals("old", entry.beforeText)
        assertEquals("new", entry.afterText)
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
    fun `count change keeps loaded detail and reports no material change`() {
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

        assertFalse(applied.materialChange)
        val same = applied.entries.first { it.path == "same.txt" }
        val changed = applied.entries.first { it.path == "changed.txt" }
        assertEquals("same-old", same.beforeText)
        assertEquals("same-new", same.afterText)
        assertEquals("old", changed.beforeText)
        assertEquals("new", changed.afterText)
        assertEquals(2, changed.additions)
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
    fun `late counts update rows without dropping text or changing structure`() {
        val loaded = listOf(
            ChangeEntry("a.txt", ChangeStatus.MODIFIED, -1, -1, "old", "new"),
            ChangeEntry("binary.bin", ChangeStatus.MODIFIED, 1, 1, null, null),
        )

        val next = applyCountChanges(
            loaded,
            listOf(
                DevEcoHttpApi.FileEditDiff("a.txt", 4, 2, null, null),
                DevEcoHttpApi.FileEditDiff("binary.bin", 0, 0, null, null, binary = true),
            ),
        )

        assertEquals(4, next[0].additions)
        assertEquals(2, next[0].deletions)
        assertEquals("old", next[0].beforeText)
        assertTrue(next[1].binary)
        assertTrue(changeCountsComplete(next))
    }

    @Test
    fun `metadata refresh does not replace a known count with unknown`() {
        val base = DevEcoHttpApi.VcsBase("ok", "develop", "refs/heads/develop", null)
        val loaded = listOf(ChangeEntry("a.txt", ChangeStatus.MODIFIED, 7, 2, "old", "new"))
        val metadata = DevEcoHttpApi.VcsDiffSummary(
            base = base,
            files = listOf(DevEcoHttpApi.FileEditDiff("a.txt", -1, -1, null, null, status = "modified")),
        )

        val applied = applySummaryToEntries(loaded, base, metadata)

        assertFalse(applied.materialChange)
        assertEquals(7, applied.entries.single().additions)
        assertEquals("old", applied.entries.single().beforeText)
    }

    @Test
    fun `status change is material and clears loaded detail`() {
        val base = DevEcoHttpApi.VcsBase("ok", "develop", "refs/heads/develop", null)
        val loaded = listOf(ChangeEntry("a.txt", ChangeStatus.MODIFIED, 1, 1, "old", "new"))
        val summary = DevEcoHttpApi.VcsDiffSummary(
            base = base,
            files = listOf(DevEcoHttpApi.FileEditDiff("a.txt", 1, 1, null, null, status = "added")),
        )

        val applied = applySummaryToEntries(loaded, base, summary)

        assertTrue(applied.materialChange)
        assertEquals(null, applied.entries.single().beforeText)
        assertEquals(null, applied.entries.single().afterText)
    }

    @Test
    fun `late unknown counts keep existing values and ignore missing rows`() {
        val loaded = listOf(ChangeEntry("a.txt", ChangeStatus.MODIFIED, 4, 2, "old", "new"))

        val next = applyCountChanges(
            loaded,
            listOf(
                DevEcoHttpApi.FileEditDiff("a.txt", -1, -1, null, null),
                DevEcoHttpApi.FileEditDiff("missing.txt", 3, 1, null, null),
            ),
        )

        assertEquals(1, next.size)
        assertEquals(4, next.single().additions)
        assertEquals(2, next.single().deletions)
        assertEquals("old", next.single().beforeText)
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
