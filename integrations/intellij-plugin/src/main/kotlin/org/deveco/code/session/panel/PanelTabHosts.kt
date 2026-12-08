package org.deveco.code.session.panel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.intellij.openapi.Disposable
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.terminal.ui.TerminalWidget
import org.jetbrains.plugins.terminal.ShellStartupOptions
import org.jetbrains.plugins.terminal.TerminalToolWindowManager
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Container
import javax.swing.JPanel
import javax.swing.SwingUtilities

/** Live platform widgets belong to their tab, not to the currently active composition. */
internal class PanelTabHosts : Disposable {
    private val browsers = LinkedHashMap<String, BrowserHost>()
    private val terminals = LinkedHashMap<String, TerminalHost>()
    private var disposed = false

    fun browser(tabId: String): BrowserHost = browsers.getOrPut(tabId) {
        BrowserHost().also { Disposer.register(this, it) }
    }

    fun terminal(project: Project, tabId: String): TerminalHost = terminals.getOrPut(tabId) {
        TerminalHost(project, tabId).also { Disposer.register(this, it) }
    }

    fun browserUrl(tabId: String): String? =
        browsers[tabId]?.browser?.currentUrl?.takeIf { it.isNotBlank() }

    fun terminalText(tabId: String): String? = terminals[tabId]?.text()

    /** Activation and collapse never enter here; only close/type change destroys a widget. */
    fun retain(tabs: List<PanelTab>) {
        val browserIds = tabs.filter { it.type == PanelTabType.BROWSER }.mapTo(mutableSetOf()) { it.id }
        val terminalIds = tabs.filter { it.type == PanelTabType.TERMINAL }.mapTo(mutableSetOf()) { it.id }
        browsers.keys.filterNot { it in browserIds }.forEach { browsers.remove(it)?.let(Disposer::dispose) }
        terminals.keys.filterNot { it in terminalIds }.forEach { terminals.remove(it)?.let(Disposer::dispose) }
    }

    override fun dispose() {
        if (disposed) return
        disposed = true
        browsers.clear()
        terminals.clear()
    }

    /** The CEF browser survives tab switches; only this host owns its lifecycle. */
    internal class BrowserHost : Disposable {
        var browser by mutableStateOf<JcefBrowser?>(null)
            private set
        var unavailable by mutableStateOf(false)
            private set

        fun ensureBrowser(service: JcefBrowserService?, onNewTab: (String) -> Unit): JcefBrowser {
            browser?.let {
                it.setNewTabHandler(onNewTab)
                return it
            }
            if (service == null || !service.isAvailable()) {
                unavailable = true
                throw IllegalStateException("Embedded browser is unavailable")
            }
            val created = runCatching { JcefBrowser() }.getOrNull()
            if (created == null) {
                unavailable = true
                throw IllegalStateException("Embedded browser is unavailable")
            }
            unavailable = false
            created.setNewTabHandler(onNewTab)
            browser = created
            return created
        }

        override fun dispose() {
            browser?.dispose()
            browser = null
        }
    }

    /** A single shell, mounted only while its tab is visible. */
    internal class TerminalHost(private val project: Project, tabId: String) : Disposable {
        val panel = JPanel(BorderLayout()).apply { isOpaque = true }
        private val anchor = Disposer.newDisposable("DevEco panel terminal $tabId")
        private var widget: TerminalWidget? = null
        private var mounted = false
        private var disposed = false
        var unavailable by mutableStateOf(false)
            private set

        fun attach(): Boolean {
            if (mounted) return true
            if (unavailable || disposed) return false
            mounted = runCatching {
                val manager = TerminalToolWindowManager.getInstance(project)
                val options = ShellStartupOptions.Builder()
                    .workingDirectory(project.basePath ?: System.getProperty("user.home"))
                    .build()
                val terminal = manager.terminalRunner.startShellTerminalWidget(anchor, options, true)
                widget = terminal
                mountPanelWidget(panel, terminal.component)
                true
            }.onFailure { log.warn("panel: terminal widget creation failed", it) }.getOrDefault(false)
            unavailable = !mounted
            return mounted
        }

        fun focus() {
            SwingUtilities.invokeLater {
                if (mounted && !disposed) widget?.requestFocus()
            }
        }

        fun text(): String? =
            if (mounted && !disposed) widget?.getText()?.toString()?.trim()?.takeIf { it.isNotEmpty() } else null

        override fun dispose() {
            if (disposed) return
            disposed = true
            panel.removeAll()
            widget = null
            Disposer.dispose(anchor)
        }
    }
}

/** Compose owns the host parent; only attach the platform widget inside that host. */
internal fun mountPanelWidget(panel: JPanel, widget: Component) {
    if (widget.parent !== panel) {
        (widget.parent as? Container)?.remove(widget)
    }
    panel.add(widget, BorderLayout.CENTER)
    panel.revalidate()
    panel.repaint()
}

private val log = Logger.getInstance("org.deveco.code.session.panel.PanelTabHosts")
