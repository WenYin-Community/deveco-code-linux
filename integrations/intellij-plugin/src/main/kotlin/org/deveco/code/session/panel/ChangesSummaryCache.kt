package org.deveco.code.session.panel

import org.deveco.code.acp.DevEcoHttpApi

/**
 * Per-range summary cache guarded by an invalidation epoch.
 *
 * A response can only be published when the epoch it was requested under is
 * still current. This closes the race where an invalidation lands while a read
 * is in flight and the old response would otherwise put stale data back into
 * the cache.
 */
internal class ChangesSummaryCache {
    internal data class Entry(
        val summary: DevEcoHttpApi.VcsDiffSummary,
        val stale: Boolean,
        val countsPending: Boolean = false,
    )

    private val lock = Any()
    private val summaries =
        object : LinkedHashMap<Pair<ChangesFilter, String?>, Entry>(MAX_ENTRIES, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<Pair<ChangesFilter, String?>, Entry>?,
            ): Boolean = size > MAX_ENTRIES
        }
    private val epochs = HashMap<ChangesFilter, Long>()

    fun get(filter: ChangesFilter, base: String? = null): Entry? = synchronized(lock) {
        summaries[filter to base]
    }

    fun getWithEpoch(filter: ChangesFilter, base: String? = null): Pair<Entry, Long>? = synchronized(lock) {
        val entry = summaries[filter to base] ?: return@synchronized null
        entry to (epochs[filter] ?: 0L)
    }

    fun epoch(filter: ChangesFilter): Long = synchronized(lock) {
        epochs[filter] ?: 0L
    }

    /** Publishes [summary] only when no invalidation happened since [epoch]. */
    fun putIfCurrent(
        filter: ChangesFilter,
        epoch: Long,
        summary: DevEcoHttpApi.VcsDiffSummary,
        base: String? = null,
    ): Boolean = synchronized(lock) {
        if ((epochs[filter] ?: 0L) != epoch) return@synchronized false
        summaries[filter to base] =
            Entry(summary, stale = false, countsPending = summary.counts == "deferred")
        true
    }

    fun invalidate(vararg filters: ChangesFilter) = synchronized(lock) {
        filters.forEach { filter ->
            summaries.keys.removeIf { it.first == filter }
            epochs[filter] = (epochs[filter] ?: 0L) + 1L
        }
    }

    /** Keeps the last successful result visible while preventing old requests from publishing. */
    fun markStale(vararg filters: ChangesFilter) = synchronized(lock) {
        filters.forEach { filter ->
            summaries.keys.filter { it.first == filter }.forEach { key ->
                val entry = summaries[key] ?: return@forEach
                summaries[key] = entry.copy(stale = true)
            }
            epochs[filter] = (epochs[filter] ?: 0L) + 1L
        }
    }

    fun applyCountsIfCurrent(
        filter: ChangesFilter,
        base: String?,
        epoch: Long,
        counts: List<DevEcoHttpApi.FileEditDiff>,
    ): Boolean = synchronized(lock) {
        if ((epochs[filter] ?: 0L) != epoch) return@synchronized false
        val key = filter to base
        val entry = summaries[key] ?: return@synchronized false
        val byPath = counts.associateBy { it.path }
        val files =
            entry.summary.files.map { file ->
                val next = byPath[file.path] ?: return@map file
                if (!file.binary && next.binary) return@map file.copy(additions = 0, deletions = 0, binary = true)
                file.copy(
                    additions = if (next.additions >= 0) next.additions else file.additions,
                    deletions = if (next.deletions >= 0) next.deletions else file.deletions,
                )
            }
        summaries[key] = entry.copy(summary = entry.summary.copy(files = files))
        true
    }

    fun settleCountsIfCurrent(filter: ChangesFilter, base: String?, epoch: Long): Boolean = synchronized(lock) {
        if ((epochs[filter] ?: 0L) != epoch) return@synchronized false
        val key = filter to base
        val entry = summaries[key] ?: return@synchronized false
        summaries[key] = entry.copy(countsPending = false)
        true
    }

    private companion object {
        const val MAX_ENTRIES = 16
    }
}
