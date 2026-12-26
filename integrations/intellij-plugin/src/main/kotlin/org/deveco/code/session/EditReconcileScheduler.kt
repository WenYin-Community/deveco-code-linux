package org.deveco.code.session

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

internal class EditReconcileScheduler(
    private val schedule: (Long, () -> Unit) -> Unit = { delay, task ->
        CompletableFuture.delayedExecutor(delay, TimeUnit.MILLISECONDS).execute(task)
    },
    private val runOnEdt: (() -> Unit) -> Unit = { it() },
    private val reconcile: (String, () -> Unit) -> Unit,
) {
    private var messageId: String? = null
    private var attempt = 0
    private var timerArmed = false
    private var inFlight = false
    private var wakeAfterCurrent = false
    private var scheduleToken = 0L

    fun start(id: String) = runOnEdt {
        startOnEdt(id)
    }

    private fun startOnEdt(id: String) {
        if (messageId == id) return
        stopOnEdt()
        messageId = id
        arm(delayFor(0))
    }

    fun wake(id: String) = runOnEdt {
        wakeOnEdt(id)
    }

    private fun wakeOnEdt(id: String) {
        if (messageId != id) return
        if (inFlight) {
            wakeAfterCurrent = true
            return
        }
        scheduleToken++
        timerArmed = false
        attempt = 0
        arm(0)
    }

    fun stop() = runOnEdt {
        stopOnEdt()
    }

    private fun stopOnEdt() {
        scheduleToken++
        messageId = null
        attempt = 0
        timerArmed = false
        inFlight = false
        wakeAfterCurrent = false
    }

    private fun arm(delayMillis: Long) {
        val id = messageId ?: return
        if (timerArmed) return
        val token = ++scheduleToken
        timerArmed = true
        schedule(delayMillis) {
            runOnEdt {
                if (messageId != id || scheduleToken != token) return@runOnEdt
                timerArmed = false
                inFlight = true
                reconcile(id) {
                    runOnEdt {
                        if (messageId != id || scheduleToken != token) return@runOnEdt
                        inFlight = false
                        if (wakeAfterCurrent) {
                            wakeAfterCurrent = false
                            attempt = 0
                            arm(0)
                        } else {
                            attempt++
                            arm(delayFor(attempt))
                        }
                    }
                }
            }
        }
    }

    private fun delayFor(attempt: Int): Long {
        if (attempt <= 0) return INITIAL_DELAY_MILLIS
        var delay = INITIAL_DELAY_MILLIS
        repeat(attempt.coerceAtMost(MAX_BACKOFF_STEPS)) {
            delay = (delay * 2).coerceAtMost(MAX_DELAY_MILLIS)
        }
        return delay
    }

    private companion object {
        const val INITIAL_DELAY_MILLIS = 1_000L
        const val MAX_DELAY_MILLIS = 30_000L
        const val MAX_BACKOFF_STEPS = 5
    }
}
