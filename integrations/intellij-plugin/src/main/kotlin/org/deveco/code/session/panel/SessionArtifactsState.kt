package org.deveco.code.session.panel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.intellij.openapi.application.ApplicationManager
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.swing.Timer

private const val ARTIFACTS_POLL_MS = 1_000

private fun startArtifactsPolling(task: () -> Unit): AutoCloseable {
    val timer = Timer(ARTIFACTS_POLL_MS) { task() }.apply {
        isRepeats = true
        start()
    }
    return AutoCloseable { timer.stop() }
}

/**
 * Whole-conversation added files projected from the session ledger,
 * unified across Git and non-Git projects without backend HTTP diff calls.
 */
internal class SessionArtifactsState(
    private val isProjectDisposed: () -> Boolean,
    private val loadArtifacts: () -> List<ChangeEntry>,
    private val historyLoading: () -> Boolean,
    private val onFailure: (Throwable) -> Unit,
    private val executeOnPooledThread: (() -> Unit) -> Unit = { task ->
        ApplicationManager.getApplication().executeOnPooledThread(task)
    },
    private val scheduleEdt: (() -> Unit) -> Unit = { action ->
        ApplicationManager.getApplication().invokeLater(action)
    },
    private val startPolling: (() -> Unit) -> AutoCloseable = ::startArtifactsPolling,
) {
    var entries by mutableStateOf<List<ChangeEntry>>(emptyList())
        private set
    var loading by mutableStateOf(false)
        private set
    var loaded by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set

    private var active = false
    private var disposed = false
    private val inFlight = AtomicBoolean(false)
    private val pending = AtomicBoolean(false)
    private val generation = AtomicLong(0)
    private var pollHandle: AutoCloseable? = null

    fun setVisible(visible: Boolean) {
        if (disposed) return
        active = visible
        if (visible) {
            if (pollHandle == null) {
                pollHandle = startPolling {
                    if (active && !disposed && loaded && !loading && !failed) refresh()
                }
            }
            refresh()
        } else {
            stopPolling()
            generation.incrementAndGet()
            pending.set(false)
        }
    }

    fun refreshIfActive() {
        if (active) refresh()
    }

    fun refresh() {
        if (disposed) return
        val request = generation.incrementAndGet()
        if (historyLoading()) {
            loading = true
            loaded = false
            failed = false
            return
        }
        if (!inFlight.compareAndSet(false, true)) {
            pending.set(true)
            loading = true
            failed = false
            return
        }
        loading = true
        failed = false
        executeOnPooledThread {
            val next = runCatching { loadArtifacts() }
                .onFailure(onFailure)
                .getOrNull()
            scheduleEdt {
                if (!disposed && !isProjectDisposed()) {
                    if (request != generation.get()) {
                        val queued = pending.getAndSet(false)
                        inFlight.set(false)
                        if (queued && active) refresh()
                    } else {
                        loading = false
                        if (next == null) {
                            failed = true
                        } else {
                            entries = next
                            loaded = true
                            failed = false
                        }
                        val queued = pending.getAndSet(false)
                        inFlight.set(false)
                        if (queued && active) refresh()
                    }
                }
            }
        }
    }

    fun dispose() {
        disposed = true
        active = false
        stopPolling()
        generation.incrementAndGet()
        pending.set(false)
    }

    private fun stopPolling() {
        runCatching { pollHandle?.close() }
        pollHandle = null
    }
}
