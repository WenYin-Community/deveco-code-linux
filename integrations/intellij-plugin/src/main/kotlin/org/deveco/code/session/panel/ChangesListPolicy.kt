package org.deveco.code.session.panel

internal const val AUTO_COLLAPSE_DIR_THRESHOLD = 15

/** Name / relative-path fragment match, case-insensitive; "" matches everything. */
internal fun filterChanges(changes: List<ChangeEntry>, fragment: String): List<ChangeEntry> {
    val needle = fragment.trim().lowercase()
    if (needle.isEmpty()) return changes
    return changes.filter { entry ->
        entry.name.lowercase().contains(needle) || entry.path.replace('\\', '/').lowercase().contains(needle)
    }
}

internal data class ChangeGroup(val directory: String, val entries: List<ChangeEntry>)

/** Root-level files land in "."; everything else is grouped by its relative directory. */
internal fun groupChangesByDirectory(changes: List<ChangeEntry>): List<ChangeGroup> = changes
    .groupBy { it.directory.ifEmpty { "." } }
    .map { (directory, entries) -> ChangeGroup(directory, entries.sortedBy { it.name }) }
    .sortedWith(compareBy({ it.directory != "." }, { it.directory.lowercase() }))

/**
 * Auto-collapses non-selected directories when a range spans many directories,
 * keeping initial layout compact without hiding the active file.
 */
internal fun defaultCollapsedDirectories(
    groups: List<ChangeGroup>,
    selectedPath: String?,
    filtering: Boolean,
): Set<String> {
    if (filtering || groups.size <= AUTO_COLLAPSE_DIR_THRESHOLD) return emptySet()
    val keepOpen = groups.firstOrNull { group -> group.entries.any { it.path == selectedPath } }?.directory
        ?: groups.firstOrNull()?.directory
    return groups.mapNotNull { group -> group.directory.takeIf { it != keepOpen } }.toSet()
}
