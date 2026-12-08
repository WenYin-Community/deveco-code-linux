package org.deveco.code.session.replay

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Orders durable-snapshot refreshes against the lifecycle they observe.
 *
 * ACP streaming and the HTTP snapshot are independent sources, so an HTTP answer
 * may arrive after newer live output. Only the newest request, still inside the
 * epoch it started in, may commit; anything older is dropped at each stage.
 * Refreshes also serialize: asking while one runs marks one coalesced follow-up
 * instead of starting a second fetch/projection pipeline.
 */
internal class SnapshotRefreshCoordinator {
    data class Request(val sessionId: String, val epoch: Long, val sequence: Long)

    data class Signature(val sessionId: String, val messageCount: Int, val hash: Int)

    private val sequence = AtomicLong(0L)
    private val latest = AtomicLong(0L)
    private val epoch = AtomicLong(0L)
    private val inFlight = AtomicBoolean(false)
    private val running = AtomicLong(0L)
    private val pending = AtomicBoolean(false)

    @Volatile
    private var lastApplied: Signature? = null

    /** Starts a pipeline, or returns null when one is already running. */
    fun begin(sessionId: String): Request? {
        if (!inFlight.compareAndSet(false, true)) {
            pending.set(true)
            return null
        }
        val request = Request(sessionId, epoch.get(), sequence.incrementAndGet())
        latest.set(request.sequence)
        running.set(request.sequence)
        return request
    }

    fun isStale(request: Request, sessionId: String, disposed: Boolean): Boolean = disposed ||
        sessionId != request.sessionId ||
        epoch.get() != request.epoch ||
        latest.get() != request.sequence

    fun isApplied(signature: Signature): Boolean = signature == lastApplied

    fun markApplied(signature: Signature) {
        lastApplied = signature
    }

    /** Releases the pipeline; true when a refresh was requested while it ran. */
    fun finish(request: Request): Boolean {
        if (!running.compareAndSet(request.sequence, 0L)) return false
        inFlight.set(false)
        return pending.getAndSet(false)
    }

    /** Prompts, loads, and resets start a lifecycle that invalidates older requests. */
    fun advanceEpoch() {
        epoch.incrementAndGet()
    }

    fun currentEpoch(): Long = epoch.get()

    /** Forgets applied state so a rebuilt transcript is not skipped as unchanged. */
    fun forgetApplied() {
        lastApplied = null
    }
}
