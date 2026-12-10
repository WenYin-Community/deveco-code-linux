package org.deveco.code.search

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.project.Project
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

internal data class RecentSearchEntry(
    val query: String,
    val preview: String,
    val kind: GlobalSearchKind,
    val searchedAt: Long,
)

internal object RecentSearchStore {
    private const val KEY = "deveco.globalSearch.recent"
    private const val LIMIT = 8
    private const val PREVIEW_LIMIT = 160

    fun load(project: Project): List<RecentSearchEntry> {
        val raw = PropertiesComponent.getInstance(project).getValue(KEY) ?: return emptyList()
        val entries = runCatching { Json.parseToJsonElement(raw) as? JsonArray }.getOrNull() ?: return emptyList()
        return entries.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val query = (obj["query"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (query.isEmpty()) return@mapNotNull null
            RecentSearchEntry(
                query = query,
                preview = (obj["preview"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                kind = (obj["kind"] as? JsonPrimitive)?.contentOrNull
                    ?.let { wire -> GlobalSearchKind.entries.firstOrNull { it.wire == wire } }
                    ?: GlobalSearchKind.ALL,
                searchedAt = (obj["searchedAt"] as? JsonPrimitive)?.longOrNull ?: 0L,
            )
        }.sortedByDescending { it.searchedAt }
            .groupBy { it.kind }
            .values
            .flatMap { entries -> entries.take(LIMIT) }
            .sortedByDescending { it.searchedAt }
    }

    fun record(project: Project, query: String, preview: String, kind: GlobalSearchKind): List<RecentSearchEntry> {
        val normalized = query.trim()
        if (normalized.isEmpty()) return load(project)
        val next = listOf(
            RecentSearchEntry(
                query = normalized,
                preview = preview.replace(Regex("\\s+"), " ").trim().take(PREVIEW_LIMIT),
                kind = kind,
                searchedAt = System.currentTimeMillis(),
            ),
        ) + load(project).filterNot {
            it.kind == kind && it.query.equals(normalized, ignoreCase = true)
        }
        val limited = next.groupBy { it.kind }
            .values
            .flatMap { entries -> entries.take(LIMIT) }
            .sortedByDescending { it.searchedAt }
        PropertiesComponent.getInstance(project).setValue(KEY, encode(limited))
        return limited
    }

    private fun encode(entries: List<RecentSearchEntry>): String = JsonArray(
        entries.map { entry ->
            JsonObject(
                mapOf(
                    "query" to JsonPrimitive(entry.query),
                    "preview" to JsonPrimitive(entry.preview),
                    "kind" to JsonPrimitive(entry.kind.wire),
                    "searchedAt" to JsonPrimitive(entry.searchedAt),
                ),
            )
        },
    ).toString()
}
