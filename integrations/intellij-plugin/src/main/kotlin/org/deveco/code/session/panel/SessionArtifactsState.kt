package org.deveco.code.session.panel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import org.deveco.code.acp.AcpClientService
import org.deveco.code.session.model.conversation.ConversationItem
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Whole-conversation added files, independent of the changes tab's selected
 * VCS range. Git reads the backend's session-scope diff; projects without a
 * snapshot use the conversation's local turn and edit records. An empty
 * result is not final while history is loading, and superseded reads are ignored.
 */
internal class SessionArtifactsState(
    private val project: Project,
    private val service: AcpClientService,
    private val sessionId: String,
    private val log: Logger,
    private val cards: () -> List<ConversationItem>,
    private val turnSnapshots: () -> Map<Int, TurnChangeSnapshot>,
    private val historyLoading: () -> Boolean,
    private val vcsAvailable: () -> Boolean?,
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

    fun setVisible(visible: Boolean) {
        if (disposed) return
        active = visible
        if (visible) {
            refresh()
        } else {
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
        val cardSnapshot = cards()
        val snapshots = turnSnapshots()
        val basePath = project.basePath
        val canReadRepository = vcsAvailable() != false
        ApplicationManager.getApplication().executeOnPooledThread {
            val diffs = if (canReadRepository) {
                runCatching { service.sessionScopeDiff(sessionId) }
                    .onFailure { log.debug("panel: session artifacts read failed", it) }
                    .getOrNull()
            } else {
                emptyList()
            }
            val fallback = if (diffs == null || diffs.isEmpty()) {
                runCatching { liveSessionChangeEntries(cardSnapshot, snapshots, basePath) }
                    .onFailure { log.debug("panel: session artifacts fallback failed", it) }
            } else {
                Result.success(emptyList())
            }
            val fallbackEntries = fallback.getOrNull()
            val next = when {
                fallbackEntries == null -> null
                diffs != null -> artifactEntries(diffs, fallbackEntries)
                fallbackEntries.isNotEmpty() -> artifactEntries(emptyList(), fallbackEntries)
                else -> null
            }
            val failedNext = (canReadRepository && diffs == null) || fallback.isFailure
            ApplicationManager.getApplication().invokeLater {
                if (disposed || project.isDisposed) return@invokeLater
                if (request != generation.get()) {
                    val queued = pending.getAndSet(false)
                    inFlight.set(false)
                    if (queued && active) refresh()
                    return@invokeLater
                }
                loading = false
                if (next == null) {
                    failed = true
                } else {
                    entries = next
                    loaded = true
                    failed = failedNext
                }
                val queued = pending.getAndSet(false)
                inFlight.set(false)
                if (queued && active) refresh()
            }
        }
    }

    fun dispose() {
        disposed = true
        active = false
        generation.incrementAndGet()
        pending.set(false)
    }
}
