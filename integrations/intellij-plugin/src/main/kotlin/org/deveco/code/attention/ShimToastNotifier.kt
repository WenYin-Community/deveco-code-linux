package org.deveco.code.attention

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.logger

private val log = logger<ShimToastNotifier>()

/**
 * In-process Windows toast delivery through `notify_shim.dll`.
 *
 * [notify] only enqueues: the shim runs WinRT on its own thread, so a failure is
 * reported through `onFailure` and surfaced in the delivery log. There is no
 * shell fallback; an unavailable shim drops the toast.
 */
internal class ShimToastNotifier(
    private val sinkFactory: () -> ToastSink?,
    /**
     * Runs one background retry after the shim failed to resolve. Returns false
     * when no pool is available (unit tests, application shutdown), which leaves
     * the notifier in its disabled state instead of queueing a retry forever.
     */
    private val scheduleRetry: (Runnable) -> Boolean = { runnable ->
        val application = ApplicationManager.getApplication()
        if (application == null) {
            false
        } else {
            application.executeOnPooledThread(runnable)
            true
        }
    },
    private val clock: () -> Long = System::currentTimeMillis,
) : DesktopNotifier,
    AutoCloseable {

    /** Seam for tests; production routes straight into [AttentionRouter]. */
    internal var dispatch: (AttentionTarget, AttentionAction) -> Unit = AttentionRouter::dispatch

    private val lock = Any()

    @Volatile
    private var sink: ToastSink? = null
    private var sinkResolved = false
    private var retryAttempts = 0
    private var nextRetryAt = 0L
    private var retryPending = false

    @Volatile
    private var closed = false

    override fun notify(
        title: String,
        text: String,
        target: AttentionTarget?,
        event: AttentionEvent,
        choices: List<AttentionChoice>,
    ): Boolean {
        val active = sink()
        if (active == null) {
            log.warn("attention ${deliveryContext(target, event)} backend=shim result=failed reason=unavailable")
            return false
        }
        // A muted app is a user setting, not a shim failure. The check runs on
        // the shim thread (ShimToast.show) so WinRT is never initialized from
        // the EDT; see the note there about re-reading it per delivery.
        val key = notificationKey(target, event)
        // The rule title stays the headline; the concrete command/path renders as
        // a smaller, dimmer block so the toast reads as "what this means" then
        // "what you are authorizing".
        val (body, secondary) = splitToastBody(text)
        val xml =
            buildWindowsToastXml(
                title,
                body,
                event.name.lowercase(),
                target?.let(AttentionActivation::uri),
                choices,
                secondary = secondary,
            )
        // `show` returns false only when the work could not even be queued
        // (shutdown race), which produces no callback — report it here.
        val enqueued =
            runCatching {
                active.show(
                    xml = xml,
                    tag = key,
                    key = key,
                    onActivated = ::onActivated,
                    onFailure = { onSinkFailure(target, event) },
                )
            }.getOrElse {
                log.warn("attention ${deliveryContext(target, event)} backend=shim show-call-threw", it)
                false
            }
        if (enqueued) {
            log.info("attention ${deliveryContext(target, event)} backend=shim result=enqueued")
            return true
        }
        onSinkFailure(target, event)
        return false
    }

    /**
     * Closes only when the shim was already resolved: this runs on the EDT for
     * every answered permission, including requests whose toast the policy
     * skipped, so it must never trigger DLL extraction or JNA loading.
     */
    override fun close(key: String) {
        sink?.close(clampNotificationKey(key))
    }

    /** Resolves the shim off the EDT; safe to call more than once. */
    fun prepare() {
        sink()
    }

    override fun close() {
        closed = true
        (sink as? AutoCloseable)?.let { runCatching { it.close() } }
    }

    /**
     * Resolution is cached in both directions: a working shim is reused for the
     * rest of the session, and a failed one is cached as "disabled" so the EDT
     * never pays for another extraction or JNA load. A failure is retried at most
     * [RETRY_DELAYS_MS].size times, off the EDT: the delivery that triggers the
     * retry is already lost, but the next one can succeed without an IDE restart.
     */
    private fun sink(): ToastSink? {
        synchronized(lock) {
            val current = sink
            if (current != null) return current
            if (!sinkResolved) {
                sink = resolve()
                sinkResolved = true
                // First retry no earlier than the shortest backoff: a shim that
                // failed during startup is usually blocked by a scanner or a
                // half-written file, not by a permanently broken install.
                nextRetryAt = clock() + RETRY_DELAYS_MS[0]
                return sink
            }
            scheduleRetryIfDue()
            return null
        }
    }

    private fun resolve(): ToastSink? =
        runCatching { sinkFactory() }.onFailure { log.warn("toast shim unavailable", it) }.getOrNull()

    /** Caller holds [lock]. */
    private fun scheduleRetryIfDue() {
        if (closed || retryPending || retryAttempts >= RETRY_DELAYS_MS.size) return
        val now = clock()
        if (now < nextRetryAt) return
        val attempt = ++retryAttempts
        nextRetryAt = now + RETRY_DELAYS_MS[attempt.coerceAtMost(RETRY_DELAYS_MS.size - 1)]
        retryPending = true
        if (!runCatching { scheduleRetry { retry(attempt) } }.getOrDefault(false)) {
            retryPending = false
        }
    }

    private fun retry(attempt: Int) {
        val resolved = resolve()
        synchronized(lock) {
            retryPending = false
            if (resolved == null) {
                log.warn("toast shim retry $attempt failed")
                return
            }
            sink = resolved
            sinkResolved = true
            retryAttempts = 0
            nextRetryAt = 0
            // close() can land while the retry is resolving. Publish first and
            // undo afterwards: either we see the flag, or close() sees the sink.
            if (closed) {
                sink = null
                (resolved as? AutoCloseable)?.let { runCatching { it.close() } }
                return
            }
            log.info("toast shim recovered on retry $attempt")
        }
    }

    private fun onActivated(activated: ActivatedToast) {
        val parsed = AttentionActivation.parseAction(activated.arguments)
        if (parsed == null) {
            log.warn("toast activation ignored: unparsable arguments length=${activated.arguments.length}")
            return
        }
        log.info("toast activation action=${parsed.second::class.simpleName} session=${parsed.first.sessionId}")
        dispatch(parsed.first, parsed.second)
    }

    private fun onSinkFailure(target: AttentionTarget?, event: AttentionEvent) {
        // No failure threshold: every notification tries the shim again, so a
        // transient WinRT failure recovers without waiting or restarting.
        log.warn(
            "attention ${deliveryContext(target, event)} backend=shim " +
                "result=failed reason=show-failed",
        )
    }
}

/**
 * Delays before the 1st, 2nd and 3rd background retry after the shim failed to
 * resolve. After the last one the shim stays disabled until the IDE restarts;
 * resolution itself is expensive (DLL extraction + JNA load), so retries are
 * bounded instead of running on every notification.
 */
internal val RETRY_DELAYS_MS = longArrayOf(15_000, 60_000, 300_000)
