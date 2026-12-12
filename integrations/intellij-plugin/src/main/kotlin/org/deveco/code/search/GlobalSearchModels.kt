package org.deveco.code.search

internal enum class GlobalSearchKind(val wire: String, val titleKey: String) {
    ALL("all", "search.global.tab.all"),
    SESSION("session", "search.global.tab.sessions"),
    ARTIFACT("artifact", "search.global.tab.artifacts"),
    SETTINGS("settings", "search.global.tab.settings"),
}

internal enum class SearchArtifactKind(val wire: String) {
    WORD("word"),
    PDF("pdf"),
    PPT("ppt"),
    HTML("html"),
    MARKDOWN("markdown"),
    CODE("code"),
    IMAGE("image"),
    VIDEO("video"),
    TABLE("table"),
    OTHER("other"),
}

internal data class GlobalSearchScope(
    val projectID: String,
    val workspaceID: String?,
    val directory: String,
    val displayName: String,
) {
    val key: String get() = workspaceID?.let { "$projectID:$it" } ?: "$projectID:dir:$directory"
}

internal data class GlobalSearchSessionHit(
    val sessionID: String,
    val title: String,
    val scope: GlobalSearchScope,
    val snippet: String,
    val updatedAt: Long,
    val archived: Boolean,
    val matchCount: Int,
)

internal data class GlobalSearchGroupHit(
    val scope: GlobalSearchScope,
    val name: String,
    val sessionCount: Int,
    val updatedAt: Long,
)

internal data class GlobalSearchArtifactHit(
    val scope: GlobalSearchScope,
    val sessionID: String,
    val path: String,
    val relativePath: String,
    val name: String,
    val kind: SearchArtifactKind,
    val sizeBytes: Long?,
    val updatedAt: Long,
)

internal data class GlobalSearchFileHit(val name: String, val path: String, val relativePath: String)

internal data class GlobalSearchTotals(
    val all: Int = 0,
    val sessions: Int = 0,
    val groups: Int = 0,
    val artifacts: Int = 0,
)

internal data class GlobalSearchResult(
    val sessions: List<GlobalSearchSessionHit> = emptyList(),
    val groups: List<GlobalSearchGroupHit> = emptyList(),
    val artifacts: List<GlobalSearchArtifactHit> = emptyList(),
    val totals: GlobalSearchTotals = GlobalSearchTotals(),
)
