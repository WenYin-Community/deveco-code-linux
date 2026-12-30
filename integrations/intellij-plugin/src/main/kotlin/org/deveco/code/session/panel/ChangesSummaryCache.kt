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
        val filesSorted: Boolean = false,
    )

    private val lock = Any()
    private val summaries =
        object : LinkedHashMap<ChangesReadKey, Entry>(MAX_ENTRIES, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ChangesReadKey, Entry>?): Boolean =
                size > MAX_ENTRIES
        }
    private val epochs = HashMap<ChangesFilter, Long>()

    fun get(key: ChangesReadKey): Entry? = synchronized(lock) {
        summaries[key]
    }

    fun getWithEpoch(key: ChangesReadKey): Pair<Entry, Long>? = synchronized(lock) {
        val entry = summaries[key] ?: return@synchronized null
        entry to (epochs[key.filter] ?: 0L)
    }

    fun epoch(filter: ChangesFilter): Long = synchronized(lock) {
        epochs[filter] ?: 0L
    }

    /** Publishes [summary] only when no invalidation happened since [epoch]. */
    fun putIfCurrent(
        key: ChangesReadKey,
        epoch: Long,
        summary: DevEcoHttpApi.VcsDiffSummary,
        filesSorted: Boolean = false,
    ): Boolean =
        synchronized(lock) {
            if ((epochs[key.filter] ?: 0L) != epoch) return@synchronized false
            summaries[key] =
                Entry(
                    summary,
                    stale = false,
                    countsPending = summary.counts == "deferred",
                    filesSorted = filesSorted,
                )
            trimFiles(key)
            true
        }

    fun invalidate(vararg filters: ChangesFilter) = synchronized(lock) {
        filters.forEach { filter ->
            summaries.keys.removeIf { it.filter == filter }
            epochs[filter] = (epochs[filter] ?: 0L) + 1L
        }
    }

    /** Marks one resolved key stale without disturbing other commits' caches. */
    fun markKeyStale(key: ChangesReadKey) = synchronized(lock) {
        val entry = summaries[key] ?: return@synchronized
        summaries[key] = entry.copy(stale = true)
    }

    /** Keeps the last successful result visible while preventing old requests from publishing. */
    fun markStale(vararg filters: ChangesFilter) = synchronized(lock) {
        filters.forEach { filter ->
            summaries.keys.filter { it.filter == filter }.forEach { key ->
                val entry = summaries[key] ?: return@forEach
                summaries[key] = entry.copy(stale = true)
            }
            epochs[filter] = (epochs[filter] ?: 0L) + 1L
        }
    }

    fun applyCountsIfCurrent(key: ChangesReadKey, epoch: Long, counts: List<DevEcoHttpApi.FileEditDiff>): Boolean =
        synchronized(lock) {
            if ((epochs[key.filter] ?: 0L) != epoch) return@synchronized false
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

    fun settleCountsIfCurrent(key: ChangesReadKey, epoch: Long): Boolean = synchronized(lock) {
        if ((epochs[key.filter] ?: 0L) != epoch) return@synchronized false
        val entry = summaries[key] ?: return@synchronized false
        summaries[key] = entry.copy(countsPending = false)
        true
    }

    private fun trimFiles(protectedKey: ChangesReadKey) {
        var total = summaries.values.sumOf { it.summary.files.size }
        if (total <= MAX_TOTAL_FILES) return
        val iterator = summaries.entries.iterator()
        while (total > MAX_TOTAL_FILES && iterator.hasNext()) {
            val candidate = iterator.next()
            if (candidate.key == protectedKey) continue
            total -= candidate.value.summary.files.size
            iterator.remove()
        }
    }

    private companion object {
        const val MAX_ENTRIES = 16
        const val MAX_TOTAL_FILES = 10_000
    }
}
