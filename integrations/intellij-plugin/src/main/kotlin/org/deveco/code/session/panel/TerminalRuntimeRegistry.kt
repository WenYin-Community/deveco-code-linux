package org.deveco.code.session.panel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.intellij.openapi.Disposable
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import org.deveco.code.MyMessageBundle
import java.awt.BorderLayout
import java.awt.Component
import javax.swing.JPanel
import javax.swing.SwingUtilities

enum class TerminalHostStatus {
    Idle,
    Starting,
    Ready,
    Exited,
    Unavailable,
    StartFailed,
    CapacityExceeded,
}

internal data class ActiveTerminalSummary(val sessionId: String, val tabId: String, val title: String)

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

    @Volatile
    private var disposed = false

    /** Compose-observable revision of the live runtime set (capacity page). */
    internal var runtimeVersion by mutableIntStateOf(0)
        private set

    private fun notifyRuntimeChanged() {
        if (!disposed) runtimeVersion++
    }

    internal fun terminal(sessionId: String, tabId: String): TerminalHost = synchronized(terminals) {
        check(!disposed) { "Terminal runtime registry is disposed" }
        val key = TerminalKey(sessionId, tabId)
        val existing = terminals[key]
        if (existing != null) return@synchronized existing
        TerminalHost(
            tabId = tabId,
            platform = { project.getService(TerminalPlatform::class.java) },
            canStart = {
                synchronized(terminals) {
                    terminals.values.count { it.hasRuntime } < MAX_TERMINALS
                }
            },
            onRuntimeChanged = ::notifyRuntimeChanged,
        ).also {
            terminals[key] = it
            Disposer.register(this, it)
        }
    }

    internal fun snapshot(sessionId: String, tabId: String): String? {
        val host = synchronized(terminals) {
            if (disposed) null else terminals[TerminalKey(sessionId, tabId)]
        }
        return host?.snapshot()
    }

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
        val key = TerminalKey(sessionId, tabId)
        disposeHosts(takeHosts { candidate, _ -> candidate == key })
    }

    internal fun releaseSession(sessionId: String) {
        // Remove the old instances before dispatching disposal so a newer host with the same id stays live.
        disposeHosts(takeHosts { key, _ -> key.sessionId == sessionId })
    }

    /**
     * Capacity page "close": stop the shell and free its slot, but keep the host
     * (and any mounted view) alive so it shows the Exited/restart page instead
     * of a misleading "terminal unavailable" state.
     */
    internal fun stop(sessionId: String, tabId: String) {
        val host = synchronized(terminals) {
            if (disposed) null else terminals[TerminalKey(sessionId, tabId)]
        } ?: return
        runOnEdt { host.stopRuntime() }
    }

    internal fun stopOtherSessions(currentSessionId: String) {
        val targets = synchronized(terminals) {
            if (disposed) {
                emptyList()
            } else {
                terminals.entries
                    .filter { it.key.sessionId != currentSessionId && it.value.hasRuntime }
                    .map { it.value }
            }
        }
        if (targets.isEmpty()) return
        runOnEdt { targets.forEach(TerminalHost::stopRuntime) }
    }

    private fun runOnEdt(action: () -> Unit) {
        if (SwingUtilities.isEventDispatchThread()) action() else SwingUtilities.invokeLater(action)
    }

    internal fun activeRuntimeSummaries(): List<ActiveTerminalSummary> {
        val active: List<Pair<TerminalKey, TerminalHost>> = synchronized(terminals) {
            if (disposed) {
                emptyList()
            } else {
                terminals.entries
                    .asSequence()
                    .filter { it.value.hasRuntime }
                    .map { it.key to it.value }
                    .toList()
            }
        }
        return active.map { (key, host) ->
            ActiveTerminalSummary(
                sessionId = key.sessionId,
                tabId = key.tabId,
                title = host.title.ifBlank {
                    MyMessageBundle.message("panel.terminal.fallback.title", key.tabId.take(6))
                },
            )
        }
    }

    private fun takeHosts(predicate: (TerminalKey, TerminalHost) -> Boolean): List<TerminalHost> =
        synchronized(terminals) {
            if (disposed) {
                emptyList()
            } else {
                val removed = ArrayList<TerminalHost>()
                val iterator = terminals.entries.iterator()
                while (iterator.hasNext()) {
                    val entry = iterator.next()
                    if (predicate(entry.key, entry.value)) {
                        iterator.remove()
                        removed += entry.value
                    }
                }
                removed
            }
        }

    private fun disposeHosts(hosts: List<TerminalHost>) {
        if (hosts.isEmpty()) return
        val dispose = Runnable {
            hosts.forEach { host ->
                runCatching { Disposer.dispose(host) }
                    .onFailure { log.warn("panel: terminal host disposal failed", it) }
            }
            notifyRuntimeChanged()
        }
        if (SwingUtilities.isEventDispatchThread()) {
            dispose.run()
        } else {
            SwingUtilities.invokeLater(dispose)
        }
    }

    override fun dispose() {
        if (disposed) return
        val hosts = synchronized(terminals) {
            if (disposed) return
            disposed = true
            terminals.values.toList().also { terminals.clear() }
        }
        hosts.forEach(Disposer::dispose)
    }
}

/** A shell and its bounded snapshot survive every presentation container. */
internal class TerminalHost(
    private val tabId: String,
    private val platform: () -> TerminalPlatform?,
    private val canStart: () -> Boolean,
    private val onRuntimeChanged: () -> Unit = {},
    private val dispatchTermination: ((() -> Unit) -> Unit) = { SwingUtilities.invokeLater(it) },
) : Disposable {
    val panel = JPanel(BorderLayout()).apply { isOpaque = true }

    var status by mutableStateOf(TerminalHostStatus.Idle)
        private set

    var activeMountOwner by mutableStateOf<Any?>(null)
        private set

    @Volatile
    private var session: TerminalSession? = null

    @Volatile
    private var disposed = false
    private var runtimeGeneration = 0L
    private var terminatedGeneration = Long.MIN_VALUE
    private var snapshotText = ""

    @Volatile
    private var lastKnownTitle = ""

    internal val hasRuntime: Boolean
        get() = session != null

    internal val title: String
        get() = lastKnownTitle

    fun updateTitle(title: String) {
        lastKnownTitle = title
    }

    fun claimMount(owner: Any) {
        if (!disposed) activeMountOwner = owner
    }

    fun releaseMount(owner: Any) {
        if (activeMountOwner === owner) activeMountOwner = null
    }

    fun attachWhenReady(): Boolean = attachIfViewportReady(panel.isShowing, panel.width, panel.height)

    internal fun attachIfViewportReady(showing: Boolean, width: Int, height: Int): Boolean {
        if (!showing || width <= 0 || height <= 0) return false
        return when (status) {
            TerminalHostStatus.Ready -> {
                panel.doLayout()
                session?.syncViewport()
                true
            }

            TerminalHostStatus.Idle -> attach()

            else -> false
        }
    }

    fun retry(): Boolean {
        if (disposed) return false
        if (status == TerminalHostStatus.StartFailed ||
            status == TerminalHostStatus.CapacityExceeded ||
            status == TerminalHostStatus.Exited
        ) {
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

        val generation = clearRuntime()
        status = TerminalHostStatus.Starting
        val created = runCatching {
            bridge.start(tabId) { processTerminated(generation) }
        }
            .onFailure { log.warn("panel: terminal widget creation failed for $tabId", it) }
            .getOrNull()
        if (created == null) {
            runtimeGeneration++
            terminatedGeneration = Long.MIN_VALUE
            status = TerminalHostStatus.StartFailed
            return false
        }

        return runCatching {
            mountPanelWidget(panel, created.component)
            session = created
            created.syncViewport()
            if (terminatedGeneration == generation) {
                finishProcessTermination(created, generation)
                false
            } else if (session !== created || generation != runtimeGeneration) {
                false
            } else {
                snapshotText = ""
                status = TerminalHostStatus.Ready
                onRuntimeChanged()
                true
            }
        }.onFailure {
            log.warn("panel: terminal widget mounting failed for $tabId", it)
            runtimeGeneration++
            terminatedGeneration = Long.MIN_VALUE
            if (session === created) session = null
            panel.removeAll()
            runCatching { created.dispose() }
                .onFailure { error -> log.warn("panel: terminal cleanup failed", error) }
            panel.revalidate()
            panel.repaint()
            status = TerminalHostStatus.StartFailed
        }.getOrDefault(false)
    }

    fun focus() {
        SwingUtilities.invokeLater {
            if (!disposed && status == TerminalHostStatus.Ready) session?.focus()
        }
    }

    /** Stop the running shell but keep this host, snapshot and tab restartable. */
    fun stopRuntime() {
        if (disposed) return
        val current = session ?: return
        captureSnapshot(current)
        clearRuntime()
        status = TerminalHostStatus.Exited
        onRuntimeChanged()
    }

    fun snapshot(): String? {
        if (disposed) return null
        session?.let(::captureSnapshot)
        return snapshotText.takeIf { it.isNotEmpty() }
    }

    override fun dispose() {
        if (disposed) return
        disposed = true
        activeMountOwner = null
        clearRuntime()
        status = TerminalHostStatus.Unavailable
    }

    private fun clearRuntime(): Long {
        runtimeGeneration++
        terminatedGeneration = Long.MIN_VALUE
        panel.removeAll()
        val current = session
        session = null
        current?.let {
            runCatching { it.dispose() }.onFailure { error -> log.warn("panel: terminal disposal failed", error) }
        }
        panel.revalidate()
        panel.repaint()
        return runtimeGeneration
    }

    private fun processTerminated(generation: Long) {
        dispatchTermination {
            if (disposed || generation != runtimeGeneration) return@dispatchTermination
            terminatedGeneration = generation
            val current = session ?: return@dispatchTermination
            finishProcessTermination(current, generation)
        }
    }

    private fun finishProcessTermination(current: TerminalSession, generation: Long) {
        if (disposed || generation != runtimeGeneration || session !== current) return
        captureSnapshot(current)
        session = null
        runtimeGeneration++
        terminatedGeneration = Long.MIN_VALUE
        panel.removeAll()
        runCatching { current.dispose() }
            .onFailure { error -> log.warn("panel: terminal disposal failed after exit", error) }
        panel.revalidate()
        panel.repaint()
        status = TerminalHostStatus.Exited
        onRuntimeChanged()
    }

    private fun captureSnapshot(current: TerminalSession) {
        val captured = runCatching {
            current.captureOutput(
                TerminalRuntimeRegistry.MAX_OUTPUT_CHARS,
                TerminalRuntimeRegistry.MAX_OUTPUT_LINES,
            )
        }.onFailure {
            log.warn("panel: terminal output snapshot failed for $tabId", it)
        }.getOrNull()
        if (captured != null) snapshotText = captured.text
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
