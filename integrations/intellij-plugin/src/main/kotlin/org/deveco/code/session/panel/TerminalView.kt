package org.deveco.code.session.panel

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.SwingPanel
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowManager
import org.deveco.code.DevEcoTheme
import java.awt.BorderLayout
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import javax.swing.JPanel
import javax.swing.SwingUtilities

/** Detaching this composition never ends the shell; the project registry owns that lifecycle. */
@Composable
internal fun TerminalView(
    project: Project,
    host: TerminalHost,
    visible: Boolean,
    title: String,
    onTitle: (String) -> Unit,
) {
    val swingHost = remember(host) { JPanel(BorderLayout()).apply { add(host.panel, BorderLayout.CENTER) } }
    val viewportVisible = visible && when (host.status) {
        TerminalHostStatus.Idle,
        TerminalHostStatus.Starting,
        TerminalHostStatus.Ready,
        -> true
        else -> false
    }
    DisposableEffect(host, viewportVisible) {
        if (viewportVisible) {
            var active = true
            var focused = false
            var sampledWidth = -1
            var sampledHeight = -1
            var attachScheduled = false

            fun scheduleAttachWhenSettled() {
                if (!active || attachScheduled) return
                attachScheduled = true
                SwingUtilities.invokeLater {
                    attachScheduled = false
                    if (!active) return@invokeLater
                    val panel = host.panel
                    if (!panel.isShowing || panel.width <= 0 || panel.height <= 0) return@invokeLater
                    if (panel.width != sampledWidth || panel.height != sampledHeight) {
                        sampledWidth = panel.width
                        sampledHeight = panel.height
                        scheduleAttachWhenSettled()
                        return@invokeLater
                    }
                    if (!host.attachWhenReady() || focused) return@invokeLater
                    focused = true
                    host.focus()
                }
            }

            fun updateViewport() {
                if (!active) return
                val panel = host.panel
                if (!panel.isShowing || panel.width <= 0 || panel.height <= 0) return
                if (host.status == TerminalHostStatus.Ready) {
                    host.attachWhenReady()
                    return
                }
                scheduleAttachWhenSettled()
            }

            val viewportListener = object : ComponentAdapter() {
                override fun componentResized(event: ComponentEvent) {
                    if (event.component === swingHost) swingHost.doLayout()
                    updateViewport()
                }

                override fun componentShown(event: ComponentEvent) {
                    updateViewport()
                }
            }
            swingHost.addComponentListener(viewportListener)
            host.panel.addComponentListener(viewportListener)
            updateViewport()
            onDispose {
                active = false
                swingHost.removeComponentListener(viewportListener)
                host.panel.removeComponentListener(viewportListener)
            }
        } else {
            onDispose { }
        }
    }
    DisposableEffect(title, visible) {
        if (visible) onTitle(title)
        onDispose { }
    }
    Column(Modifier.fillMaxSize()) {
        when (host.status) {
            TerminalHostStatus.Unavailable -> UnsupportedPage(
                "panel.terminal.unsupported",
                "panel.terminal.unsupported.hint",
                actionKey = "panel.terminal.open.ide",
                onAction = {
                    runCatching { ToolWindowManager.getInstance(project).getToolWindow("Terminal")?.activate(null) }
                        .onFailure { log.warn("panel: IDE terminal activation failed", it) }
                },
            )

            TerminalHostStatus.StartFailed -> UnsupportedPage(
                "panel.terminal.start.failed",
                "panel.terminal.start.failed.hint",
                actionKey = "panel.terminal.retry",
                onAction = { host.retry() },
            )

            TerminalHostStatus.CapacityExceeded -> UnsupportedPage(
                "panel.terminal.limit.title",
                "panel.terminal.limit.hint",
                actionKey = "panel.terminal.retry",
                onAction = { host.retry() },
            )

            TerminalHostStatus.Idle,
            TerminalHostStatus.Starting,
            TerminalHostStatus.Ready,
            -> SwingPanel(
                modifier = Modifier.fillMaxSize(),
                background = DevEcoTheme.messageBackground,
                factory = { swingHost },
            )
        }
    }
}

private val log = Logger.getInstance("org.deveco.code.session.panel.TerminalView")
