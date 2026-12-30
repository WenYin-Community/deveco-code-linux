package org.deveco.code.session.panel

import org.deveco.code.acp.DevEcoHttpApi

/** False only for the three VCS-only ranges in a project without Git. */
internal fun changeReadsRepository(filter: ChangesFilter, vcsAvailable: Boolean?): Boolean =
    !filter.isVcs || filter.sessionFallback || vcsAvailable != false

/** 「未提交 / 未暂存」 fall back to the session window when Git is absent. */
internal fun changeUsesSessionFallback(filter: ChangesFilter, vcsAvailable: Boolean?): Boolean =
    filter.isVcs && filter.sessionFallback && vcsAvailable == false

/** A selected summary row still needs one detail read. */
internal fun ChangeEntry.needsDetailRead(): Boolean =
    !binary && !truncated && !noTextDiff && beforeText == null && afterText == null

/**
 * Whether a cached summary may be painted into the visible list. A fresh entry
 * always may. A stale worktree snapshot may only stay on screen when it is
 * already the visible content of the active range: repainting it after a range
 * switch, or after the rows were cleared for a read, would flash files from a
 * different branch or worktree state until the refresh lands. Stale OID-keyed
 * ranges keep their rows because the commits themselves cannot move.
 */
internal fun cachedSummaryPublishable(
    stale: Boolean,
    keyChanged: Boolean,
    worktree: Boolean,
    visible: Boolean,
): Boolean = !stale || !worktree || (!keyChanged && visible)

/** Repository identity drives invalidation of branch metadata and moving ranges. */
internal fun vcsIdentityChanged(previous: DevEcoHttpApi.VcsInfo?, next: DevEcoHttpApi.VcsInfo): Boolean =
    previous == null ||
        previous.isGit != next.isGit ||
        previous.branch != next.branch ||
        previous.defaultBranch != next.defaultBranch ||
        previous.headOid != next.headOid

internal fun changesRefreshNeedsResolution(filter: ChangesFilter, selection: ChangesSelection): Boolean =
    filter == ChangesFilter.BRANCH ||
        (filter == ChangesFilter.COMMITTED && selection.commit == CommitChoice.FollowHead)

/** Maps the patch-free summary without reading text or running an LCS pass. */
internal fun summaryChangeEntries(
    summary: DevEcoHttpApi.VcsDiffSummary,
    details: Map<String, DevEcoHttpApi.FileEditDiff> = emptyMap(),
    alreadySorted: Boolean = false,
): List<ChangeEntry> {
    val entries = summary.files.map { diff ->
        val entry = ChangeEntry(
            path = diff.path,
            status = when (diff.status) {
                "added" -> ChangeStatus.ADDED
                "deleted" -> ChangeStatus.DELETED
                else -> ChangeStatus.MODIFIED
            },
            additions = diff.additions,
            deletions = diff.deletions,
            beforeText = null,
            afterText = null,
            binary = diff.binary,
            truncated = diff.truncated,
            noTextDiff = diff.noTextDiff,
        )
        details[diff.path]?.let(entry::withDetail) ?: entry
    }
    return if (alreadySorted) entries else entries.sortedBy { it.path }
}

internal fun ChangeEntry.withDetail(diff: DevEcoHttpApi.FileEditDiff): ChangeEntry = copy(
    beforeText = diff.beforeText,
    afterText = diff.afterText,
    additions = if (additions >= 0) {
        additions
    } else if (diff.additions >= 0) {
        diff.additions
    } else {
        additions
    },
    deletions = if (deletions >= 0) {
        deletions
    } else if (diff.deletions >= 0) {
        diff.deletions
    } else {
        deletions
    },
    binary = diff.binary,
    truncated = diff.truncated,
    noTextDiff = diff.noTextDiff,
)

internal data class SummaryApplication(val entries: List<ChangeEntry>, val materialChange: Boolean)

/**
 * Applies a patch-free summary to the rows already on screen. Besides the
 * range base, the resolved commit identity must match: two commits can share
 * the same `VcsBase` and file structure while their diff text differs.
 */
internal fun applySummaryToEntries(
    current: List<ChangeEntry>,
    currentBase: DevEcoHttpApi.VcsBase?,
    currentResolution: DevEcoHttpApi.VcsResolution?,
    summary: DevEcoHttpApi.VcsDiffSummary,
    preparedEntries: List<ChangeEntry> = summaryChangeEntries(summary),
): SummaryApplication {
    val baseChanged = currentBase != summary.base || currentResolution != summary.resolution
    val next = if (baseChanged) preparedEntries else mergeSummaryChangeEntries(current, preparedEntries)
    val currentByPath = current.associateBy { it.path }
    val material =
        baseChanged ||
            current.size != next.size ||
            next.any { replacement -> currentByPath[replacement.path]?.sameStructureAs(replacement) != true }
    return SummaryApplication(next, materialChange = material)
}

private fun mergeSummaryChangeEntries(
    current: List<ChangeEntry>,
    entries: List<ChangeEntry>,
): List<ChangeEntry> {
    val previous = current.associateBy { it.path }
    return entries.map { next ->
        val old = previous[next.path] ?: return@map next
        if (!old.sameStructureAs(next)) return@map next
        old.copy(
            additions = if (next.additions >= 0) next.additions else old.additions,
            deletions = if (next.deletions >= 0) next.deletions else old.deletions,
            binary = if (next.additions >= 0) next.binary else old.binary,
        )
    }
}

private fun ChangeEntry.sameStructureAs(other: ChangeEntry): Boolean = path == other.path &&
    status == other.status

/** Late counts never replace diff text or trigger a detail reload. */
internal fun applyCountChanges(
    current: List<ChangeEntry>,
    counts: List<DevEcoHttpApi.FileEditDiff>,
): List<ChangeEntry> {
    val byPath = counts.associateBy { it.path }
    return current.map { entry ->
        val next = byPath[entry.path] ?: return@map entry
        if (!entry.binary && next.binary) {
            return@map entry.copy(additions = 0, deletions = 0, binary = true)
        }
        entry.copy(
            additions = if (next.additions >= 0) next.additions else entry.additions,
            deletions = if (next.deletions >= 0) next.deletions else entry.deletions,
        )
    }
}

internal fun changeCountsComplete(changes: List<ChangeEntry>): Boolean = changes.all { entry ->
    entry.binary || entry.noTextDiff || (entry.additions >= 0 && entry.deletions >= 0)
}
