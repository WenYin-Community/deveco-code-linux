package org.deveco.code.session.panel

import org.deveco.code.acp.DevEcoHttpApi

/** Which commit the committed range reads. */
internal sealed interface CommitChoice {
    /** Follows HEAD; the controller resolves HEAD to an immutable OID per read. */
    data object FollowHead : CommitChoice

    /** One immutable commit chosen from the commit list. */
    data class Pinned(val oid: String, val shortOid: String, val subject: String) : CommitChoice
}

/** Left endpoint of the branch range. */
internal sealed interface BranchEndpoint {
    data object Current : BranchEndpoint
    data class Fixed(val ref: String) : BranchEndpoint
}

/**
 * Runtime-only selection of one changes tab. The branch target is also stored
 * in the existing persisted [PanelTabState.branchBaseRef]; nothing else is
 * persisted.
 */
internal data class ChangesSelection(
    val commit: CommitChoice = CommitChoice.FollowHead,
    val branchSource: BranchEndpoint = BranchEndpoint.Current,
    val branchTargetRef: String? = null,
)

/** Immutable identity of one VCS read; every OID is resolved before requesting. */
internal data class ChangesReadKey(
    val filter: ChangesFilter,
    val commitOid: String? = null,
    val sourceOid: String? = null,
    val targetOid: String? = null,
)

/** State a range shows instead of starting a read. */
internal sealed interface ChangesReadiness {
    data class Ready(val key: ChangesReadKey) : ChangesReadiness
    data object BranchTargetUnselected : ChangesReadiness
    data object BranchesLoading : ChangesReadiness
    data object BranchesFailed : ChangesReadiness
    data object SameCommit : ChangesReadiness
    data object NoHead : ChangesReadiness
    data class EndpointMissing(val side: String, val ref: String) : ChangesReadiness
}

/**
 * Resolves the UI selection against the latest repository metadata. `null`
 * means the normal VCS read path applies (or the VCS probe has not landed yet).
 */
internal fun changesReadiness(
    filter: ChangesFilter,
    selection: ChangesSelection,
    info: DevEcoHttpApi.VcsInfo?,
    branches: DevEcoHttpApi.VcsBranchList?,
    branchesLoading: Boolean,
    branchesFailed: Boolean,
): ChangesReadiness? {
    if (!filter.isVcs) return null
    if (info == null || !info.isGit) return null
    if (filter == ChangesFilter.COMMITTED) {
        val oid = when (val commit = selection.commit) {
            is CommitChoice.Pinned -> commit.oid
            CommitChoice.FollowHead -> info.headOid
        }
        return if (oid.isNullOrBlank()) {
            ChangesReadiness.NoHead
        } else {
            ChangesReadiness.Ready(ChangesReadKey(ChangesFilter.COMMITTED, commitOid = oid))
        }
    }
    if (filter != ChangesFilter.BRANCH) return null
    val targetRef = selection.branchTargetRef ?: return ChangesReadiness.BranchTargetUnselected
    val list =
        branches ?: return if (branchesFailed) ChangesReadiness.BranchesFailed else ChangesReadiness.BranchesLoading
    val target = list.branches.firstOrNull { it.ref == targetRef }
        ?: return ChangesReadiness.EndpointMissing("target", targetRef)
    val sourceOid = when (val source = selection.branchSource) {
        BranchEndpoint.Current -> info.headOid ?: return ChangesReadiness.NoHead

        is BranchEndpoint.Fixed -> list.branches.firstOrNull { it.ref == source.ref }?.oid
            ?: return ChangesReadiness.EndpointMissing("source", source.ref)
    }
    if (sourceOid == target.oid) return ChangesReadiness.SameCommit
    return ChangesReadiness.Ready(
        ChangesReadKey(ChangesFilter.BRANCH, sourceOid = sourceOid, targetOid = target.oid),
    )
}

/** How a response relates to the immutable key its request was built from. */
internal enum class SummaryIdentity {
    Match,

    /** The branch or HEAD moved between resolution and response; re-resolve and retry. */
    Stale,

    /** The backend answered without the resolution needed to trust the result. */
    Invalid,
}

internal fun summaryIdentity(key: ChangesReadKey, summary: DevEcoHttpApi.VcsDiffSummary): SummaryIdentity {
    if (key.filter != ChangesFilter.COMMITTED && key.filter != ChangesFilter.BRANCH) return SummaryIdentity.Match
    val state = summary.base?.state
    if (state != null && state != "ok") {
        // Structured non-ok states (missingParent, invalidCommit, ...)
        // are complete answers; they cannot be confused across commits.
        return SummaryIdentity.Match
    }
    val resolution = summary.resolution ?: return SummaryIdentity.Invalid
    return when (key.filter) {
        ChangesFilter.COMMITTED -> when {
            resolution.kind != "committed" || resolution.commitOid == null -> SummaryIdentity.Invalid
            key.commitOid == null -> SummaryIdentity.Invalid
            resolution.commitOid != key.commitOid -> SummaryIdentity.Stale
            else -> SummaryIdentity.Match
        }

        ChangesFilter.BRANCH -> when {
            resolution.kind != "branch" || resolution.sourceOid == null || resolution.targetOid == null ->
                SummaryIdentity.Invalid

            key.sourceOid == null || key.targetOid == null -> SummaryIdentity.Invalid

            resolution.sourceOid != key.sourceOid || resolution.targetOid != key.targetOid -> SummaryIdentity.Stale

            else -> SummaryIdentity.Match
        }
    }
}

/** Late counts may only land for the exact resolution and base already on screen. */
internal fun countsMatchIdentity(
    key: ChangesReadKey,
    base: DevEcoHttpApi.VcsBase?,
    resolution: DevEcoHttpApi.VcsResolution?,
    counts: DevEcoHttpApi.VcsDiffSummary?,
): Boolean {
    if (counts == null || counts.counts != "complete") return false
    if (summaryIdentity(key, counts) != SummaryIdentity.Match) return false
    return counts.base == base && counts.resolution == resolution
}

internal fun selectionFor(key: ChangesReadKey): DevEcoHttpApi.VcsSelection = DevEcoHttpApi.VcsSelection(
    commitOid = key.commitOid,
    sourceOid = key.sourceOid,
    targetOid = key.targetOid,
)
