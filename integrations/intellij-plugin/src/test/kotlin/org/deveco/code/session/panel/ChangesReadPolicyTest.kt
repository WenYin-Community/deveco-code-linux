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
    fun `pre-sorted summary entries keep their cached order`() {
        val summary = DevEcoHttpApi.VcsDiffSummary(
            base = null,
            files = listOf(
                DevEcoHttpApi.FileEditDiff("b.txt", 1, 0, null, null, status = "modified"),
                DevEcoHttpApi.FileEditDiff("a.txt", 1, 0, null, null, status = "modified"),
            ),
        )

        val entries = summaryChangeEntries(summary, alreadySorted = true)

        assertEquals(listOf("b.txt", "a.txt"), entries.map { it.path })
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

        val applied = applySummaryToEntries(loaded, base, null, summary)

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

        val applied = applySummaryToEntries(loaded, base, null, summary)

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

        val applied = applySummaryToEntries(loaded, oldBase, null, summary)

        assertTrue(applied.materialChange)
        assertEquals(null, applied.entries.single().beforeText)
    }

    @Test
    fun `repository identity changes cover refs and head OID`() {
        val info = DevEcoHttpApi.VcsInfo(isGit = true, branch = "main", defaultBranch = "main", detached = false)
        val withHead = info.copy(headOid = "a".repeat(40))

        assertFalse(vcsIdentityChanged(info, info.copy()))
        assertTrue(vcsIdentityChanged(info, info.copy(branch = "feature")))
        assertTrue(vcsIdentityChanged(info, info.copy(defaultBranch = "develop")))
        assertTrue(vcsIdentityChanged(info, info.copy(isGit = false)))
        assertTrue(vcsIdentityChanged(null, info))
        assertFalse(vcsIdentityChanged(withHead, withHead.copy()))
        assertTrue(vcsIdentityChanged(withHead, withHead.copy(headOid = "b".repeat(40))))
        assertTrue(vcsIdentityChanged(info, withHead))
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

        val applied = applySummaryToEntries(loaded, base, null, metadata)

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

        val applied = applySummaryToEntries(loaded, base, null, summary)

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
    fun `detail read gate rejects terminal entries`() {
        val entry = ChangeEntry("a.txt", ChangeStatus.MODIFIED, 1, 1, null, null)
        assertTrue(entry.needsDetailRead())
        assertFalse(entry.copy(binary = true).needsDetailRead())
        assertFalse(entry.copy(truncated = true).needsDetailRead())
        assertFalse(entry.copy(noTextDiff = true).needsDetailRead())
        assertFalse(entry.copy(beforeText = "old", afterText = "new").needsDetailRead())
    }

    @Test
    fun `resolution changes drop loaded detail even when base and file structure are unchanged`() {
        val committedOld = DevEcoHttpApi.VcsResolution(kind = "committed", commitOid = "a".repeat(40))
        val branchOld =
            DevEcoHttpApi.VcsResolution(
                kind = "branch",
                sourceOid = "a".repeat(40),
                targetOid = "b".repeat(40),
                mergeBaseOid = "m".repeat(40),
            )
        val cases =
            listOf(
                Triple(
                    DevEcoHttpApi.VcsBase("ok", null, null, null),
                    committedOld,
                    committedOld.copy(commitOid = "b".repeat(40)),
                ),
                Triple(
                    DevEcoHttpApi.VcsBase("ok", "develop", "refs/heads/develop", "m"),
                    branchOld,
                    branchOld.copy(sourceOid = "c".repeat(40)),
                ),
            )

        for ((base, oldResolution, newResolution) in cases) {
            val loaded = listOf(ChangeEntry("a.txt", ChangeStatus.MODIFIED, 1, 1, "old", "new"))
            val summary = DevEcoHttpApi.VcsDiffSummary(
                base = base,
                files = listOf(DevEcoHttpApi.FileEditDiff("a.txt", 1, 1, null, null, status = "modified")),
                resolution = newResolution,
            )

            val applied = applySummaryToEntries(loaded, base, oldResolution, summary)

            assertTrue(applied.materialChange)
            assertEquals(null, applied.entries.single().beforeText)
            assertEquals(null, applied.entries.single().afterText)
        }
    }

    @Test
    fun `unchanged resolution keeps loaded detail`() {
        val base = DevEcoHttpApi.VcsBase("ok", null, null, null)
        val resolution = DevEcoHttpApi.VcsResolution(kind = "committed", commitOid = "a".repeat(40))
        val loaded = listOf(ChangeEntry("a.txt", ChangeStatus.ADDED, 1, 0, "old", "new"))
        val summary = DevEcoHttpApi.VcsDiffSummary(
            base = base,
            files = listOf(DevEcoHttpApi.FileEditDiff("a.txt", 1, 0, null, null, status = "added")),
            resolution = resolution,
        )

        val applied = applySummaryToEntries(loaded, base, resolution, summary)

        assertFalse(applied.materialChange)
        assertEquals("old", applied.entries.single().beforeText)
        assertEquals("new", applied.entries.single().afterText)
    }

    @Test
    fun `manual refresh re-resolves moving history selections only`() {
        assertTrue(changesRefreshNeedsResolution(ChangesFilter.COMMITTED, ChangesSelection()))
        assertFalse(
            changesRefreshNeedsResolution(
                ChangesFilter.COMMITTED,
                ChangesSelection(commit = CommitChoice.Pinned("a".repeat(40), "aaaaaaa", "subject")),
            ),
        )
        assertTrue(changesRefreshNeedsResolution(ChangesFilter.BRANCH, ChangesSelection()))
        assertFalse(changesRefreshNeedsResolution(ChangesFilter.UNCOMMITTED, ChangesSelection()))
        assertFalse(changesRefreshNeedsResolution(ChangesFilter.STAGED, ChangesSelection()))
    }

    @Test
    fun `stale worktree snapshot is never repainted after a range switch`() {
        assertEquals(
            setOf(ChangesFilter.UNCOMMITTED, ChangesFilter.UNSTAGED, ChangesFilter.STAGED),
            worktreeChangeFilters,
        )
        assertFalse(
            cachedSummaryPublishable(stale = true, keyChanged = true, worktree = true, visible = false),
        )
        assertFalse(
            cachedSummaryPublishable(stale = true, keyChanged = false, worktree = true, visible = false),
        )
        assertTrue(
            cachedSummaryPublishable(stale = true, keyChanged = false, worktree = true, visible = true),
        )
        assertTrue(
            cachedSummaryPublishable(stale = false, keyChanged = true, worktree = true, visible = false),
        )
        assertTrue(
            cachedSummaryPublishable(stale = true, keyChanged = true, worktree = false, visible = false),
        )
    }
}
