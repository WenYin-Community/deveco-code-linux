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

/** A detail response may only land for the request, range and filter that opened it. */
internal fun changeDetailResponseIsCurrent(
    request: Long,
    current: Long,
    selected: ChangesFilter,
    active: ChangesFilter,
    selectedBase: String? = null,
    activeBase: String? = null,
): Boolean = request == current && selected == active && selectedBase == activeBase

/**
 * Branch-base options depend on repository presence, the current branch and
 * the default base. An unrelated background probe must keep the loaded list.
 */
internal fun vcsIdentityChanged(previous: DevEcoHttpApi.VcsInfo?, next: DevEcoHttpApi.VcsInfo): Boolean =
    previous == null ||
        previous.isGit != next.isGit ||
        previous.branch != next.branch ||
        previous.defaultBranch != next.defaultBranch

/** Maps the patch-free summary without reading text or running an LCS pass. */
internal fun summaryChangeEntries(summary: DevEcoHttpApi.VcsDiffSummary): List<ChangeEntry> =
    summary.files.map { diff ->
        ChangeEntry(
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
    }.sortedBy { it.path }

internal data class SummaryApplication(val entries: List<ChangeEntry>, val materialChange: Boolean)

/**
 * Applies a patch-free summary to the rows already on screen. A cache hit or a
 * background refresh whose summary is unchanged keeps loaded diff text and
 * reports no material change, so the view neither reloads nor unmounts its
 * diff pane. Only rows whose summary fields or base actually changed lose
 * their loaded text.
 */
internal fun applySummaryToEntries(
    current: List<ChangeEntry>,
    currentBase: DevEcoHttpApi.VcsBase?,
    summary: DevEcoHttpApi.VcsDiffSummary,
): SummaryApplication {
    val baseChanged = currentBase != summary.base
    val next = if (baseChanged) summaryChangeEntries(summary) else mergeSummaryChangeEntries(current, summary)
    return SummaryApplication(next, materialChange = baseChanged || next != current)
}

private fun mergeSummaryChangeEntries(
    current: List<ChangeEntry>,
    summary: DevEcoHttpApi.VcsDiffSummary,
): List<ChangeEntry> {
    val previous = current.associateBy { it.path }
    return summaryChangeEntries(summary).map { next ->
        val old = previous[next.path] ?: return@map next
        if (old.sameSummaryAs(next)) old else next
    }
}

private fun ChangeEntry.sameSummaryAs(other: ChangeEntry): Boolean = path == other.path &&
    status == other.status &&
    additions == other.additions &&
    deletions == other.deletions &&
    binary == other.binary &&
    truncated == other.truncated &&
    noTextDiff == other.noTextDiff

/** Session-scope backend diffs, with tool records as the non-snapshot fallback. */
internal fun sessionChangeEntries(
    diffs: List<DevEcoHttpApi.FileEditDiff>,
    fallback: List<ChangeEntry>,
): List<ChangeEntry> {
    if (fallback.isNotEmpty()) return fallback.sortedBy { it.path }
    return diffs.map { diff ->
        val counts = effectiveDiffCounts(diff)
        ChangeEntry(
            path = diff.path,
            status = when (diff.status) {
                "added" -> ChangeStatus.ADDED
                "deleted" -> ChangeStatus.DELETED
                else -> ChangeStatus.MODIFIED
            },
            additions = counts[0],
            deletions = counts[1],
            beforeText = diff.beforeText,
            afterText = diff.afterText,
        )
    }.sortedBy { it.path }
}

/** Artifacts are the added files from the whole conversation, in path order. */
internal fun artifactEntries(diffs: List<DevEcoHttpApi.FileEditDiff>, fallback: List<ChangeEntry>): List<ChangeEntry> =
    sessionChangeEntries(diffs, fallback)
        .filter { it.status == ChangeStatus.ADDED }
        .sortedBy { it.path }
