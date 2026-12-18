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

/**
 * Whole-conversation added files, independent of the changes tab's selected
 * VCS range. Git reads the backend's session-scope diff; projects without a
 * snapshot fall back to the conversation's edit records.
 */
internal class SessionArtifactsState(
    private val project: Project,
    private val service: AcpClientService,
    private val sessionId: String,
    private val log: Logger,
    private val cards: () -> List<ConversationItem>,
    private val turnSnapshots: () -> Map<Int, TurnChangeSnapshot>,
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

    fun setVisible(visible: Boolean) {
        if (disposed) return
        active = visible
        if (visible) refresh()
    }

    fun refreshIfActive() {
        if (active) refresh()
    }

    fun refresh() {
        if (disposed) return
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
        ApplicationManager.getApplication().executeOnPooledThread {
            val diffs = runCatching { service.sessionScopeDiff(sessionId) }
                .onFailure { log.debug("panel: session artifacts read failed", it) }
                .getOrNull()
            val fallback = if (diffs != null && diffs.isEmpty()) {
                runCatching { liveSessionChangeEntries(cardSnapshot, snapshots, basePath) }
                    .onFailure { log.debug("panel: session artifacts fallback failed", it) }
                    .getOrDefault(emptyList())
            } else {
                emptyList()
            }
            val next = diffs?.let { artifactEntries(it, fallback) }
            ApplicationManager.getApplication().invokeLater {
                if (disposed || project.isDisposed) return@invokeLater
                loading = false
                if (next == null) {
                    failed = true
                } else {
                    entries = next
                    loaded = true
                    failed = false
                }
                inFlight.set(false)
                if (pending.getAndSet(false)) refresh()
            }
        }
    }

    fun dispose() {
        disposed = true
        active = false
    }
}
