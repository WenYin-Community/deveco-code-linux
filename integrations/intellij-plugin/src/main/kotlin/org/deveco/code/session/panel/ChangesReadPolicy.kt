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
