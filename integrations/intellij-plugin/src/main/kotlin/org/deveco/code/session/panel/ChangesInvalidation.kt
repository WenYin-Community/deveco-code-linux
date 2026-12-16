package org.deveco.code.session.panel

/**
 * What one VFS event invalidates in the changes view. `null` means the event
 * cannot move any range (other `.git` metadata, ignored objects/logs, ...).
 */
internal data class ChangesInvalidation(
    val filters: Set<ChangesFilter>,
    /** HEAD/refs also change the repository identity and the branch base. */
    val refreshVcsInfo: Boolean,
)

/** Ranges moved by the IDE's own change-list bookkeeping. */
internal val changeListUpdateFilters: Set<ChangesFilter> = setOf(
    ChangesFilter.UNCOMMITTED,
    ChangesFilter.UNSTAGED,
    ChangesFilter.STAGED,
    ChangesFilter.COMMITTED,
    ChangesFilter.BRANCH,
)

/** Stage/unstage and file-status callbacks can move the index and worktree ranges. */
internal val fileStatusFilters: Set<ChangesFilter> = setOf(
    ChangesFilter.UNCOMMITTED,
    ChangesFilter.UNSTAGED,
    ChangesFilter.STAGED,
    ChangesFilter.BRANCH,
)

/** A tool write reaches the worktree; the index and history do not move. */
internal val toolWriteFilters: Set<ChangesFilter> = setOf(
    ChangesFilter.UNCOMMITTED,
    ChangesFilter.UNSTAGED,
    ChangesFilter.BRANCH,
)

internal fun withSelected(filters: Set<ChangesFilter>, selected: ChangesFilter): Set<ChangesFilter> =
    if (selected.isVcs) filters + selected else filters

internal fun changesInvalidation(path: String): ChangesInvalidation? {
    val normalized = path.replace('\\', '/')
    val gitMetadata = normalized.contains("/.git/")
    if (gitMetadata) {
        val refs = normalized.endsWith("/.git/HEAD") ||
            normalized.endsWith("/.git/packed-refs") ||
            normalized.contains("/.git/refs/")
        if (refs) {
            return ChangesInvalidation(ChangesFilter.entries.filter { it.isVcs }.toSet(), refreshVcsInfo = true)
        }
        if (normalized.endsWith("/.git/index")) {
            return ChangesInvalidation(fileStatusFilters, refreshVcsInfo = false)
        }
        return null
    }
    // Branch includes the worktree and untracked files, so a plain edit moves it too.
    return ChangesInvalidation(
        toolWriteFilters,
        refreshVcsInfo = false,
    )
}
