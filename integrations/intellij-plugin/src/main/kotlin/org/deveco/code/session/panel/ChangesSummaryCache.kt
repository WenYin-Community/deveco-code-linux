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
    private val lock = Any()
    private val summaries = HashMap<ChangesFilter, DevEcoHttpApi.VcsDiffSummary>()
    private val epochs = HashMap<ChangesFilter, Long>()

    fun get(filter: ChangesFilter): DevEcoHttpApi.VcsDiffSummary? = synchronized(lock) {
        summaries[filter]
    }

    fun epoch(filter: ChangesFilter): Long = synchronized(lock) {
        epochs[filter] ?: 0L
    }

    /** Publishes [summary] only when no invalidation happened since [epoch]. */
    fun putIfCurrent(filter: ChangesFilter, epoch: Long, summary: DevEcoHttpApi.VcsDiffSummary): Boolean =
        synchronized(lock) {
            if ((epochs[filter] ?: 0L) != epoch) return@synchronized false
            summaries[filter] = summary
            true
        }

    fun invalidate(vararg filters: ChangesFilter) = synchronized(lock) {
        filters.forEach { filter ->
            summaries.remove(filter)
            epochs[filter] = (epochs[filter] ?: 0L) + 1L
        }
    }
}

/**
 * Coalesces refresh requests while one summary read is in flight. A queued
 * manual refresh keeps its force flag, so it can never be satisfied by the
 * cache entry written by the request it ran behind.
 */
internal class PendingChangesRefresh {
    private val lock = Any()
    private var pending = false
    private var forcePending = false

    fun request(force: Boolean) = synchronized(lock) {
        pending = true
        forcePending = forcePending || force
    }

    fun isPending(): Boolean = synchronized(lock) { pending }

    /** Returns the queued force flag, or null when nothing is queued. */
    fun take(): Boolean? = synchronized(lock) {
        if (!pending) return@synchronized null
        pending = false
        val force = forcePending
        forcePending = false
        force
    }
}
