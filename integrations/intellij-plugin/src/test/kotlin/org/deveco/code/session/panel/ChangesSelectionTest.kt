package org.deveco.code.session.panel

import org.deveco.code.acp.DevEcoHttpApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ChangesSelectionTest {
    private val head = "1".repeat(40)
    private val target = "2".repeat(40)
    private val other = "3".repeat(40)

    private fun info(headOid: String? = head) = DevEcoHttpApi.VcsInfo(
        isGit = true,
        branch = "feature",
        defaultBranch = "develop",
        detached = false,
        headOid = headOid,
    )

    private fun branch(name: String, oid: String, kind: String = "local", current: Boolean = false) =
        DevEcoHttpApi.VcsBranchInfo(
            name = name,
            ref = if (kind == "remote") "refs/remotes/$name" else "refs/heads/$name",
            oid = oid,
            kind = kind,
            isCurrent = current,
        )

    private fun branchList(vararg branches: DevEcoHttpApi.VcsBranchInfo) =
        DevEcoHttpApi.VcsBranchList("refs/heads/feature", head, branches.toList(), truncated = false)

    private fun readiness(
        filter: ChangesFilter,
        selection: ChangesSelection,
        info: DevEcoHttpApi.VcsInfo? = info(),
        branches: DevEcoHttpApi.VcsBranchList? = null,
        loading: Boolean = false,
        failed: Boolean = false,
    ) = changesReadiness(filter, selection, info, branches, loading, failed)

    @Test
    fun `non-git and worktree ranges read without picker readiness`() {
        assertNull(readiness(ChangesFilter.UNCOMMITTED, ChangesSelection()))
        assertNull(readiness(ChangesFilter.STAGED, ChangesSelection(), info = null))
        assertNull(
            changesReadiness(
                ChangesFilter.COMMITTED,
                ChangesSelection(),
                info().copy(isGit = false),
                null,
                false,
                false,
            ),
        )
    }

    @Test
    fun `committed follows HEAD and pins the chosen commit OID`() {
        assertEquals(
            ChangesReadiness.Ready(ChangesReadKey(ChangesFilter.COMMITTED, commitOid = head)),
            readiness(ChangesFilter.COMMITTED, ChangesSelection()),
        )
        val pinned =
            readiness(
                ChangesFilter.COMMITTED,
                ChangesSelection(commit = CommitChoice.Pinned(target, "2222222", "fix")),
            )
        assertEquals(
            ChangesReadiness.Ready(ChangesReadKey(ChangesFilter.COMMITTED, commitOid = target)),
            pinned,
        )
    }

    @Test
    fun `missing HEAD is an explicit no-head state instead of loading`() {
        assertEquals(
            ChangesReadiness.NoHead,
            readiness(ChangesFilter.COMMITTED, ChangesSelection(), info(headOid = null)),
        )
    }

    @Test
    fun `branch without a target stays unselected and never resolves a key`() {
        val oldPersistedNull = ChangesSelection(branchTargetRef = null)

        assertEquals(
            ChangesReadiness.BranchTargetUnselected,
            readiness(
                ChangesFilter.BRANCH,
                oldPersistedNull,
                branches = branchList(branch("develop", target)),
            ),
        )
    }

    @Test
    fun `branch refresh failure keeps the last good list while missing endpoints stay explicit`() {
        val selection = ChangesSelection(branchTargetRef = "refs/heads/develop")

        assertEquals(
            ChangesReadiness.BranchesLoading,
            readiness(ChangesFilter.BRANCH, selection, branches = null, loading = true),
        )
        assertEquals(
            ChangesReadiness.BranchesFailed,
            readiness(ChangesFilter.BRANCH, selection, branches = null, failed = true),
        )
        assertEquals(
            ChangesReadiness.Ready(ChangesReadKey(ChangesFilter.BRANCH, sourceOid = head, targetOid = target)),
            readiness(
                ChangesFilter.BRANCH,
                selection,
                branches = branchList(branch("feature", head), branch("develop", target)),
                failed = true,
            ),
        )
        assertEquals(
            ChangesReadiness.EndpointMissing("target", "refs/heads/develop"),
            readiness(
                ChangesFilter.BRANCH,
                selection,
                branches = branchList(branch("feature", head)),
            ),
        )
        val fixedSource = selection.copy(branchSource = BranchEndpoint.Fixed("refs/heads/gone"))
        assertEquals(
            ChangesReadiness.EndpointMissing("source", "refs/heads/gone"),
            readiness(
                ChangesFilter.BRANCH,
                fixedSource,
                branches = branchList(branch("feature", head), branch("develop", target)),
            ),
        )
    }

    @Test
    fun `branch compares the current source to the target OID`() {
        val ready =
            readiness(
                ChangesFilter.BRANCH,
                ChangesSelection(branchTargetRef = "refs/heads/develop"),
                branches = branchList(branch("feature", head), branch("develop", target)),
            )

        assertEquals(
            ChangesReadiness.Ready(
                ChangesReadKey(ChangesFilter.BRANCH, sourceOid = head, targetOid = target),
            ),
            ready,
        )
    }

    @Test
    fun `branch endpoints on the same commit are a same-commit state`() {
        val ready =
            readiness(
                ChangesFilter.BRANCH,
                ChangesSelection(branchTargetRef = "refs/heads/develop"),
                branches = branchList(branch("feature", head), branch("develop", head)),
            )

        assertEquals(ChangesReadiness.SameCommit, ready)
    }

    @Test
    fun `fixed source uses its own OID instead of the checked-out head`() {
        val ready =
            readiness(
                ChangesFilter.BRANCH,
                ChangesSelection(
                    branchSource = BranchEndpoint.Fixed("refs/heads/release"),
                    branchTargetRef = "refs/heads/develop",
                ),
                branches = branchList(
                    branch("feature", head),
                    branch("release", other),
                    branch("develop", target),
                ),
            )

        assertEquals(
            ChangesReadiness.Ready(
                ChangesReadKey(ChangesFilter.BRANCH, sourceOid = other, targetOid = target),
            ),
            ready,
        )
    }

    @Test
    fun `remote full ref target restores without being cleared by the current branch`() {
        val selection = ChangesSelection(branchTargetRef = "refs/remotes/origin/develop")
        val ready =
            readiness(
                ChangesFilter.BRANCH,
                selection,
                branches = branchList(
                    branch("feature", head),
                    branch("origin/develop", target, kind = "remote"),
                ),
            )

        assertTrue(ready is ChangesReadiness.Ready)
        assertEquals(target, (ready as ChangesReadiness.Ready).key.targetOid)
    }

    @Test
    fun `summary identity requires the resolved commit and endpoint OIDs`() {
        val committedKey = ChangesReadKey(ChangesFilter.COMMITTED, commitOid = head)
        val committedResolution =
            DevEcoHttpApi.VcsResolution(
                kind = "committed",
                commitOid = head,
                parentOid = target,
                parentCount = 1,
                subject = "fix",
            )
        val committedSummary =
            DevEcoHttpApi.VcsDiffSummary(
                base = DevEcoHttpApi.VcsBase("ok", null, null, null),
                files = emptyList(),
                resolution = committedResolution,
            )
        assertEquals(SummaryIdentity.Match, summaryIdentity(committedKey, committedSummary))
        assertEquals(
            SummaryIdentity.Stale,
            summaryIdentity(
                committedKey,
                committedSummary.copy(resolution = committedResolution.copy(commitOid = target)),
            ),
        )
        assertEquals(
            SummaryIdentity.Invalid,
            summaryIdentity(committedKey, committedSummary.copy(resolution = null)),
        )
        assertEquals(
            SummaryIdentity.Match,
            summaryIdentity(
                committedKey,
                committedSummary.copy(
                    base = DevEcoHttpApi.VcsBase("missingParent", null, null, null),
                    resolution = null,
                ),
            ),
        )

        val branchKey = ChangesReadKey(ChangesFilter.BRANCH, sourceOid = head, targetOid = target)
        val branchResolution =
            DevEcoHttpApi.VcsResolution(
                kind = "branch",
                sourceOid = head,
                targetOid = target,
                mergeBaseOid = other,
            )
        val branchSummary =
            DevEcoHttpApi.VcsDiffSummary(
                base = DevEcoHttpApi.VcsBase("ok", null, null, null),
                files = emptyList(),
                resolution = branchResolution,
            )
        assertEquals(SummaryIdentity.Match, summaryIdentity(branchKey, branchSummary))
        assertEquals(
            SummaryIdentity.Stale,
            summaryIdentity(branchKey, branchSummary.copy(resolution = branchResolution.copy(sourceOid = other))),
        )
        assertEquals(
            SummaryIdentity.Stale,
            summaryIdentity(branchKey, branchSummary.copy(resolution = branchResolution.copy(targetOid = other))),
        )
        assertEquals(
            SummaryIdentity.Invalid,
            summaryIdentity(branchKey, branchSummary.copy(resolution = branchResolution.copy(kind = "committed"))),
        )
    }

    @Test
    fun `trailing counts only land for the exact base and resolution on screen`() {
        val key = ChangesReadKey(ChangesFilter.COMMITTED, commitOid = head)
        val base = DevEcoHttpApi.VcsBase("ok", null, null, null)
        val resolution = DevEcoHttpApi.VcsResolution(kind = "committed", commitOid = head, subject = "fix")
        val counts =
            DevEcoHttpApi.VcsDiffSummary(
                base = base,
                files = emptyList(),
                counts = "complete",
                resolution = resolution,
            )

        assertTrue(countsMatchIdentity(key, base, resolution, counts))
        assertFalse(
            countsMatchIdentity(key, base, resolution, counts.copy(resolution = resolution.copy(commitOid = target))),
        )
        assertFalse(countsMatchIdentity(key, base, resolution, counts.copy(counts = "deferred")))
        assertFalse(
            countsMatchIdentity(
                key,
                base,
                resolution,
                counts.copy(base = DevEcoHttpApi.VcsBase("ok", "develop", null, null)),
            ),
        )
        assertFalse(countsMatchIdentity(key, base, resolution.copy(subject = "changed"), counts))
        assertFalse(countsMatchIdentity(key, base, resolution, null))
    }

    @Test
    fun `selection payload carries only the explicit OIDs`() {
        assertEquals(
            DevEcoHttpApi.VcsSelection(null, head, target),
            selectionFor(ChangesReadKey(ChangesFilter.BRANCH, sourceOid = head, targetOid = target)),
        )
        assertEquals(
            DevEcoHttpApi.VcsSelection(head, null, null),
            selectionFor(ChangesReadKey(ChangesFilter.COMMITTED, commitOid = head)),
        )
        assertEquals(
            DevEcoHttpApi.VcsSelection(null, null, null),
            selectionFor(ChangesReadKey(ChangesFilter.UNSTAGED)),
        )
    }

    @Test
    fun `branch source label names the checked-out branch or the fixed ref`() {
        assertTrue(branchSourceLabel(BranchEndpoint.Current, info()).contains("feature"))
        assertEquals("release", branchSourceLabel(BranchEndpoint.Fixed("refs/heads/release"), info()))
        assertTrue(
            branchSourceLabel(
                BranchEndpoint.Current,
                info(headOid = null).copy(branch = null),
            ).contains("detached HEAD"),
        )
    }

    @Test
    fun `commit scope summary names the pinned or resolved commit`() {
        val pinned =
            commitScopeSummary(
                ChangesSelection(commit = CommitChoice.Pinned(target, "2222222", "fix bug")),
                resolution = null,
                info = info(),
            )
        assertTrue(pinned.contains("2222222"))
        assertTrue(pinned.contains("fix bug"))

        val resolved =
            commitScopeSummary(
                ChangesSelection(),
                resolution =
                DevEcoHttpApi.VcsResolution(
                    kind = "committed",
                    commitOid = head,
                    parentCount = 2,
                    subject = "merge feature",
                ),
                info = info(),
            )
        assertTrue(resolved.contains("1111111"))
        assertTrue(resolved.contains("merge feature"))
    }
}
