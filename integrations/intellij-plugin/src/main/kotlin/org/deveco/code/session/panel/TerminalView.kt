package org.deveco.code.session.panel

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.SwingPanel
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowManager
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.jetbrains.jewel.ui.component.Text
import java.awt.BorderLayout
import java.awt.AWTEvent
import java.awt.Toolkit
import java.awt.event.AWTEventListener
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.MouseEvent
import javax.swing.JPanel
import javax.swing.SwingUtilities

/** Detaching this composition never ends the shell; the project registry owns that lifecycle. */
@Composable
internal fun TerminalView(
    project: Project,
    host: TerminalHost,
    registry: TerminalRuntimeRegistry,
    currentSessionId: String,
    visible: Boolean,
    title: String,
) {
    LaunchedEffect(host, title) {
        host.updateTitle(title)
    }
    val hasSwingHost = when (host.status) {
        TerminalHostStatus.Idle,
        TerminalHostStatus.Starting,
        TerminalHostStatus.Ready,
        -> true
        else -> false
    }
    if (hasSwingHost) {
        TerminalSwingSurface(host, visible)
        return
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

            TerminalHostStatus.CapacityExceeded -> TerminalCapacityPage(
                host = host,
                registry = registry,
                currentSessionId = currentSessionId,
                activeTerminals = remember(registry.runtimeVersion) {
                    registry.activeRuntimeSummaries()
                },
            )

            else -> Unit
        }
    }
}

/**
 * Claims [host]'s single viewport for this composition. The Swing host lives in
 * [TerminalMountedHost], so re-entering ownership (retry after exit, tab switch,
 * "move here") gets a fresh SwingPanel interop component instead of reusing
 * one that a previous panel has already torn down.
 */
@Composable
private fun TerminalSwingSurface(host: TerminalHost, visible: Boolean) {
    val mountToken = remember(host) { Any() }
    val activeMountOwner = host.activeMountOwner
    val isOwnedHere = activeMountOwner === mountToken
    LaunchedEffect(host, visible, activeMountOwner) {
        if (visible && host.activeMountOwner == null) {
            host.claimMount(mountToken)
        } else if (!visible && host.activeMountOwner === mountToken) {
            host.releaseMount(mountToken)
        }
    }
    DisposableEffect(host, mountToken) {
        onDispose { host.releaseMount(mountToken) }
    }
    if (!isOwnedHere) {
        if (activeMountOwner != null) {
            UnsupportedPage(
                "panel.terminal.elsewhere.title",
                "panel.terminal.elsewhere.hint",
                actionKey = "panel.terminal.move.here",
                onAction = { host.claimMount(mountToken) },
            )
        } else {
            Box(Modifier.fillMaxSize())
        }
        return
    }
    TerminalMountedHost(host, visible)
}

@Composable
private fun TerminalMountedHost(host: TerminalHost, visible: Boolean) {
    val swingHost = remember(host) { JPanel(BorderLayout()) }
    DisposableEffect(host, swingHost, visible) {
        if (visible) {
            mountPanelWidget(swingHost, host.panel)
        }
        onDispose {
            if (host.panel.parent === swingHost) {
                swingHost.remove(host.panel)
                swingHost.revalidate()
                swingHost.repaint()
            }
        }
    }
    DisposableEffect(host, swingHost, visible) {
        if (visible) {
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
            // Compose can take focus while forwarding a terminal press. Refocus
            // only when that left-button gesture started and ended in this terminal.
            var pressedInTerminal = false
            val clickFocusListener = AWTEventListener { event ->
                val mouse = event as? MouseEvent ?: return@AWTEventListener
                val panel = host.panel
                if (mouse.id == MouseEvent.MOUSE_PRESSED) {
                    if (SwingUtilities.isLeftMouseButton(mouse) &&
                        panel.isShowing &&
                        SwingUtilities.isDescendingFrom(mouse.component, panel)
                    ) {
                        pressedInTerminal = true
                    }
                    return@AWTEventListener
                }
                if (mouse.id != MouseEvent.MOUSE_RELEASED) return@AWTEventListener
                val terminalPress = pressedInTerminal
                pressedInTerminal = false
                if (!terminalPress || !SwingUtilities.isLeftMouseButton(mouse) || !panel.isShowing) {
                    return@AWTEventListener
                }
                val source = mouse.component ?: return@AWTEventListener
                val panelWindow = SwingUtilities.getWindowAncestor(panel) ?: return@AWTEventListener
                if (SwingUtilities.getWindowAncestor(source) !== panelWindow) return@AWTEventListener
                val releasePoint = SwingUtilities.convertPoint(source, mouse.point, panel)
                if (panel.contains(releasePoint)) host.focus()
            }
            Toolkit.getDefaultToolkit().addAWTEventListener(clickFocusListener, AWTEvent.MOUSE_EVENT_MASK)
            updateViewport()
            onDispose {
                active = false
                swingHost.removeComponentListener(viewportListener)
                host.panel.removeComponentListener(viewportListener)
                Toolkit.getDefaultToolkit().removeAWTEventListener(clickFocusListener)
            }
        } else {
            onDispose { }
        }
    }
    SwingPanel(
        modifier = Modifier.fillMaxSize(),
        background = DevEcoTheme.messageBackground,
        factory = { swingHost },
    )
}

@Composable
private fun TerminalCapacityPage(
    host: TerminalHost,
    registry: TerminalRuntimeRegistry,
    currentSessionId: String,
    activeTerminals: List<ActiveTerminalSummary>,
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            MyMessageBundle.message("panel.terminal.limit.title"),
            color = DevEcoTheme.foreground,
            fontSize = 13.sp,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            MyMessageBundle.message("panel.terminal.limit.hint"),
            color = DevEcoTheme.muted,
            fontSize = 12.sp,
        )
        if (activeTerminals.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            val orderedTerminals = activeTerminals.sortedBy { if (it.sessionId == currentSessionId) 1 else 0 }
            orderedTerminals.forEach { terminal ->
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        terminal.title,
                        modifier = Modifier.weight(1f),
                        color = DevEcoTheme.foreground,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        MyMessageBundle.message(
                            if (terminal.sessionId == currentSessionId) {
                                "panel.terminal.session.current"
                            } else {
                                "panel.terminal.session.other"
                            },
                        ),
                        color = DevEcoTheme.muted,
                        fontSize = 11.sp,
                        maxLines = 1,
                    )
                    Spacer(Modifier.width(8.dp))
                    PanelTextButton(MyMessageBundle.message("panel.terminal.close")) {
                        registry.closeTerminal(terminal.sessionId, terminal.tabId)
                        host.retry()
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        PanelTextButton(
            MyMessageBundle.message("panel.terminal.close.other.sessions"),
            enabled = activeTerminals.any { it.sessionId != currentSessionId },
        ) {
            registry.closeOtherSessions(currentSessionId)
            host.retry()
        }
        Spacer(Modifier.height(8.dp))
        PanelTextButton(MyMessageBundle.message("panel.terminal.retry"), onClick = { host.retry() })
    }
}

private val log = Logger.getInstance("org.deveco.code.session.panel.TerminalView")
