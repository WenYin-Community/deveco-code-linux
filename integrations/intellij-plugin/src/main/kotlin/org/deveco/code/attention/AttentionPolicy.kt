package org.deveco.code.attention

internal sealed interface AttentionDecision {
    /** Stable, greppable form used by the one-line gate log. */
    val label: String

    data object Deliver : AttentionDecision {
        override val label: String = "deliver"
    }

    data class Skip(val reason: String) : AttentionDecision {
        override val label: String = "skip:$reason"
    }
}

/**
 * Notification rules kept free of IntelliJ APIs so they can be unit tested:
 * the caller supplies the already-combined suppression flag (master switch and
 * whether that exact session is on screen) and the clock.
 *
 * The rules mirror the TUI pipeline without its focus probes:
 * - when the caller passes `watchingSession = true` (the suppress switch is on
 *   and that exact session is selected), the notification is skipped; when the
 *   switch is off, watching the session does not suppress it;
 * - the same (session, event, detail) is delivered at most once per second.
 */
internal class AttentionPolicy(
    private val enabled: () -> Boolean = { true },
    private val now: () -> Long = System::currentTimeMillis,
    private val dedupeMillis: Long = DEFAULT_DEDUPE_MS,
) {
    private val recent = LinkedHashMap<String, Long>()
    private val lock = Any()

    fun decide(request: AttentionRequest, watchingSession: Boolean): AttentionDecision {
        if (!enabled()) return AttentionDecision.Skip("disabled")
        if (watchingSession) return AttentionDecision.Skip("focused")

        val at = now()
        val key =
            "${request.sessionId}\u0000${request.event}\u0000${request.requestId ?: request.detail.orEmpty()}"
        synchronized(lock) {
            val last = recent[key]
            if (last != null && at - last < dedupeMillis) return AttentionDecision.Skip("duplicate")
            recent[key] = at
            if (recent.size > MAX_TRACKED) {
                val cutoff = at - dedupeMillis
                recent.keys.filter { (recent[it] ?: 0) < cutoff }.forEach(recent::remove)
            }
        }
        return AttentionDecision.Deliver
    }

    companion object {
        const val DEFAULT_DEDUPE_MS: Long = 1_000L
        private const val MAX_TRACKED = 64
    }
}
