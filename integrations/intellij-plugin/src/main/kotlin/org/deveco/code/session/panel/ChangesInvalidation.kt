package org.deveco.code.session.panel

private val NESTED_GIT_DIR = Regex("^(?:worktrees|modules)/[^/]+/(.+)$")

/**
 * What one VFS event invalidates in the changes view. `null` means the event
 * cannot move any range (other `.git` metadata, ignored objects/logs, ...).
 */
internal data class ChangesInvalidation(
    val filters: Set<ChangesFilter>,
    /** HEAD/refs also change the repository identity and the branch base. */
    val refreshVcsInfo: Boolean,
    /** Index/worktree content only: the previous rows can remain visible while refreshing. */
    val keepStale: Boolean,
)

/** Worktree/index-backed ranges. Commit and branch ranges read immutable OIDs. */
internal val worktreeChangeFilters: Set<ChangesFilter> = setOf(
    ChangesFilter.UNCOMMITTED,
    ChangesFilter.UNSTAGED,
    ChangesFilter.STAGED,
)

/** The IDE's own change-list bookkeeping only moves worktree/index ranges. */
internal val changeListUpdateFilters: Set<ChangesFilter> = worktreeChangeFilters

/** Stage/unstage and file-status callbacks can move the index and worktree ranges. */
internal val fileStatusFilters: Set<ChangesFilter> = setOf(
    ChangesFilter.UNCOMMITTED,
    ChangesFilter.UNSTAGED,
    ChangesFilter.STAGED,
)

/** A tool write reaches the worktree; the index and history do not move. */
internal val toolWriteFilters: Set<ChangesFilter> = setOf(
    ChangesFilter.UNCOMMITTED,
    ChangesFilter.UNSTAGED,
)

internal fun filtersMayChangeArtifacts(filters: Set<ChangesFilter>): Boolean =
    filters.isNotEmpty() && filters.all { it in toolWriteFilters }

internal fun acceptsVfsInvalidation(
    path: String,
    projectRoot: String?,
    inContent: Boolean,
    excluded: Boolean,
    deleted: Boolean,
): Boolean {
    val normalizedPath = path.replace('\\', '/')
    val normalizedRoot = projectRoot?.replace('\\', '/')?.trimEnd('/') ?: return false
    if (normalizedPath != normalizedRoot && !normalizedPath.startsWith("$normalizedRoot/")) return false
    if (normalizedPath.contains("/.git/") || deleted) return true
    return inContent && !excluded
}

/** Path inside a `.git` metadata dir, unwrapping worktree/module git dirs. */
internal fun gitMetadataRelative(path: String): String? {
    val normalized = path.replace('\\', '/')
    val lower = normalized.lowercase()
    val start = when {
        lower.startsWith(".git/") -> ".git/".length

        else -> {
            val marker = lower.indexOf("/.git/")
            if (marker < 0) return null
            marker + "/.git/".length
        }
    }
    var relative = normalized.substring(start)
    while (true) {
        val nested = NESTED_GIT_DIR.find(relative) ?: break
        relative = nested.groupValues[1]
    }
    return relative
}

internal fun changesInvalidation(path: String): ChangesInvalidation? {
    val metadata = gitMetadataRelative(path)
    if (metadata != null) {
        val refs = metadata == "HEAD" || metadata == "packed-refs" || metadata.startsWith("refs/")
        if (refs) {
            // Refs move HEAD and therefore the worktree-relative ranges, but
            // never a pinned commit or a branch read already keyed by OID.
            // The store re-resolves vcsInfo and branch OIDs before refreshing.
            return ChangesInvalidation(
                worktreeChangeFilters,
                refreshVcsInfo = true,
                keepStale = false,
            )
        }
        if (metadata == "index") {
            return ChangesInvalidation(fileStatusFilters, refreshVcsInfo = false, keepStale = true)
        }
        return null
    }
    return ChangesInvalidation(
        toolWriteFilters,
        refreshVcsInfo = false,
        keepStale = true,
    )
}
