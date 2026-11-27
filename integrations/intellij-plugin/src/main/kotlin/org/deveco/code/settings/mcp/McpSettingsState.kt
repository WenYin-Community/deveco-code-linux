package org.deveco.code.settings.mcp

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.deveco.code.acp.DevEcoHttpApi

/**
 * EDT-confined data state of the MCP settings page (C4 split out of
 * McpSettingsConfigurable): the detail snapshot, the staged server-enable
 * intent and the tool cache, plus the pure derivations on top of them
 * (rows, pending changes). Mutations happen only in the configurable's
 * edtRender blocks, so no synchronization is needed.
 */
internal class McpSettingsState {
    var detail: List<DevEcoHttpApi.McpServerDetail> = emptyList()
    var originalEnabled: Map<String, Boolean> = emptyMap()
    val stagedServerEnabled = mutableMapOf<String, Boolean>()
    val toolCache = mutableMapOf<String, DevEcoHttpApi.McpToolsResponse>()
    val connecting = mutableSetOf<String>()

    fun enabledFromConfig(entry: DevEcoHttpApi.McpServerDetail): Boolean =
        entry.config["enabled"]?.let { (it as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull() } ?: true

    fun globalRows(): List<DevEcoHttpApi.McpServerDetail> = detail.filter { it.scope == "global" }

    /** Adopt a fresh detail snapshot: recompute the file-truth enabled map
     *  and drop staged intents / caches of servers that no longer exist
     *  (delete already applied its own drops, §5). */
    fun applyDetail(loaded: List<DevEcoHttpApi.McpServerDetail>) {
        detail = loaded
        val names = globalRows().map { it.name }.toSet()
        originalEnabled = globalRows().associate { it.name to enabledFromConfig(it) }
        stagedServerEnabled.keys.retainAll(names)
        toolCache.keys.retainAll(names)
    }

    fun buildRows(query: String): List<McpRow> = globalRows()
        .filter { query.isEmpty() || it.name.contains(query, ignoreCase = true) }
        .map { entry ->
            // File truth via the reconciled map — NOT re-derived from the
            // detail config: markApplied updates the map, and a config
            // re-read here would keep rows tagged "pending" until the next
            // reload, defeating the post-Apply immediate refresh.
            val original = originalEnabled[entry.name] ?: enabledFromConfig(entry)
            val staged = stagedServerEnabled[entry.name]
            val cached = toolCache[entry.name]
            McpRow(
                name = entry.name,
                enabled = original,
                checkboxSelected = staged ?: original,
                pendingToggle = staged != null && staged != original,
                connecting = entry.name in connecting,
                status = entry.status,
                statusError = entry.statusError,
                overridden = entry.overridden,
                scope = entry.scope,
                totalToolsCount = cached?.tools?.size,
            )
        }

    fun hasPendingIntent(name: String): Boolean =
        stagedServerEnabled[name]?.let { it != originalEnabled[name] } == true

    fun serverChanges(): List<Pair<String, Boolean>> = stagedServerEnabled.entries
        .filter { (name, intent) -> intent != originalEnabled[name] }
        .map { it.key to it.value }

    /** Reconcile the staged intents with what the batch just submitted, so
     *  isModified() flips false without waiting for the async reload — that
     *  window kept the page "modified" and made OK re-run (and re-pop the
     *  progress for) an already-applied batch. The next reload confirms the
     *  reconciliation with backend truth. */
    fun markApplied(serverOps: List<Pair<String, Boolean>>) {
        originalEnabled = originalEnabled.toMutableMap().apply {
            for ((name, target) in serverOps) put(name, target)
        }
    }
}
