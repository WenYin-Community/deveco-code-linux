package org.deveco.code.session.panel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import java.awt.BorderLayout
import java.awt.Component
import javax.swing.JPanel
import javax.swing.SwingUtilities

enum class TerminalHostStatus {
    Idle,
    Starting,
    Ready,
    Unavailable,
    StartFailed,
    CapacityExceeded,
}

/**
 * Project-owned terminal resources. Editor disposal and session switching only
 * detach presentation; explicit close, confirmed deletion, archive and project
 * disposal release shells.
 */
class TerminalRuntimeRegistry(private val project: Project) : Disposable {
    companion object {
        const val MAX_TERMINALS = 20
        const val MAX_OUTPUT_CHARS = 16_000
        const val MAX_OUTPUT_LINES = 200

        fun getInstance(project: Project): TerminalRuntimeRegistry =
            project.getService(TerminalRuntimeRegistry::class.java)
    }

    private data class TerminalKey(val sessionId: String, val tabId: String)

    private val terminals = LinkedHashMap<TerminalKey, TerminalHost>()
    private var disposed = false

    internal fun terminal(sessionId: String, tabId: String): TerminalHost {
        check(!disposed) { "Terminal runtime registry is disposed" }
        val key = TerminalKey(sessionId, tabId)
        return terminals.getOrPut(key) {
            TerminalHost(
                tabId = tabId,
                platform = { project.getService(TerminalPlatform::class.java) },
                canStart = { terminals.values.count { it.hasRuntime } < MAX_TERMINALS },
            ).also { Disposer.register(this, it) }
        }
    }

    internal fun snapshot(sessionId: String, tabId: String): String? =
        terminals[TerminalKey(sessionId, tabId)]?.snapshot()

    /** Explicit tab close/type change is the only panel transition that releases a terminal. */
    internal fun releaseRemoved(sessionId: String, previous: List<PanelTab>, next: List<PanelTab>) {
        if (disposed) return
        val remaining = next.asSequence()
            .filter { it.type == PanelTabType.TERMINAL }
            .mapTo(mutableSetOf()) { it.id }
        previous.asSequence()
            .filter { it.type == PanelTabType.TERMINAL && it.id !in remaining }
            .forEach { tab -> release(sessionId, tab.id) }
    }

    internal fun release(sessionId: String, tabId: String) {
        if (disposed) return
        terminals.remove(TerminalKey(sessionId, tabId))?.let(Disposer::dispose)
    }

    internal fun releaseSession(sessionId: String) {
        if (disposed) return
        if (ApplicationManager.getApplication().isDispatchThread) {
            releaseSessionOnEdt(sessionId)
        } else {
            ApplicationManager.getApplication().invokeLater {
                if (!project.isDisposed) releaseSessionOnEdt(sessionId)
            }
        }
    }

    private fun releaseSessionOnEdt(sessionId: String) {
        if (disposed) return
        terminals.keys.filter { it.sessionId == sessionId }
            .forEach { key -> terminals.remove(key)?.let(Disposer::dispose) }
    }

    override fun dispose() {
        if (disposed) return
        disposed = true
        val hosts = terminals.values.toList()
        terminals.clear()
        hosts.forEach(Disposer::dispose)
    }
}

/** A shell and its bounded snapshot survive every presentation container. */
internal class TerminalHost(
    private val tabId: String,
    private val platform: () -> TerminalPlatform?,
    private val canStart: () -> Boolean,
) : Disposable {
    val panel = JPanel(BorderLayout()).apply { isOpaque = true }

    var status by mutableStateOf(TerminalHostStatus.Idle)
        private set

    private var session: TerminalSession? = null
    private var disposed = false
    private var snapshotText = ""

    internal val hasRuntime: Boolean
        get() = session != null

    fun attachWhenReady(): Boolean = attachIfViewportReady(panel.isShowing, panel.width, panel.height)

    internal fun attachIfViewportReady(showing: Boolean, width: Int, height: Int): Boolean {
        if (!showing || width <= 0 || height <= 0) return false
        if (status == TerminalHostStatus.Ready) {
            panel.doLayout()
            session?.syncViewport()
            return true
        }
        return attach()
    }

    fun retry(): Boolean {
        if (disposed) return false
        if (status == TerminalHostStatus.StartFailed || status == TerminalHostStatus.CapacityExceeded) {
            status = TerminalHostStatus.Idle
        }
        return attachWhenReady()
    }

    fun attach(): Boolean {
        if (disposed) return false
        if (status == TerminalHostStatus.Ready ||
            status == TerminalHostStatus.Starting
        ) {
            return status == TerminalHostStatus.Ready
        }

        val platformResult = runCatching { platform() }
            .onFailure { log.warn("panel: Terminal platform lookup failed for $tabId", it) }
        val bridge = platformResult.getOrNull()
        if (bridge == null) {
            status = if (platformResult.isSuccess) {
                TerminalHostStatus.Unavailable
            } else {
                TerminalHostStatus.StartFailed
            }
            return false
        }
        if (!canStart()) {
            status = TerminalHostStatus.CapacityExceeded
            return false
        }

        clearRuntime()
        status = TerminalHostStatus.Starting
        val created = runCatching { bridge.start(tabId) }
            .onFailure { log.warn("panel: terminal widget creation failed for $tabId", it) }
            .getOrNull()
        if (created == null) {
            status = TerminalHostStatus.StartFailed
            return false
        }

        return runCatching {
            mountPanelWidget(panel, created.component)
            session = created
            created.syncViewport()
            snapshotText = ""
            status = TerminalHostStatus.Ready
            true
        }.onFailure {
            log.warn("panel: terminal widget mounting failed for $tabId", it)
            runCatching { created.dispose() }
            panel.removeAll()
            status = TerminalHostStatus.StartFailed
        }.getOrDefault(false)
    }

    fun focus() {
        SwingUtilities.invokeLater {
            if (!disposed && status == TerminalHostStatus.Ready) session?.focus()
        }
    }

    fun snapshot(): String? {
        if (disposed || session == null) return null
        val captured = runCatching {
            session!!.captureOutput(
                TerminalRuntimeRegistry.MAX_OUTPUT_CHARS,
                TerminalRuntimeRegistry.MAX_OUTPUT_LINES,
            )
        }.onFailure {
            log.warn("panel: terminal output snapshot failed for $tabId", it)
        }.getOrNull()
        if (captured != null) snapshotText = captured.text
        return snapshotText.takeIf { it.isNotEmpty() }
    }

    override fun dispose() {
        if (disposed) return
        disposed = true
        clearRuntime()
        status = TerminalHostStatus.Unavailable
    }

    private fun clearRuntime() {
        panel.removeAll()
        session?.let {
            runCatching { it.dispose() }.onFailure { error -> log.warn("panel: terminal disposal failed", error) }
        }
        session = null
        panel.revalidate()
        panel.repaint()
    }
}

/** Compose owns the host parent; only attach the platform widget inside that host. */
internal fun mountPanelWidget(panel: JPanel, widget: Component) {
    if (widget.parent !== panel) {
        widget.parent?.remove(widget)
    }
    panel.add(widget, BorderLayout.CENTER)
    panel.doLayout()
    panel.revalidate()
    panel.repaint()
}

private val log = Logger.getInstance("org.deveco.code.session.panel.TerminalRuntimeRegistry")
