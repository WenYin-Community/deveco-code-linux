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
import org.deveco.code.MyMessageBundle
import java.awt.BorderLayout
import javax.swing.JPanel

/** Detaching this composition never ends the shell; the tab host owns that lifecycle. */
@Composable
internal fun TerminalView(project: Project, host: PanelTabHosts.TerminalHost, visible: Boolean, onTitle: (String) -> Unit) {
    val swingHost = remember(host) { JPanel(BorderLayout()).apply { add(host.panel, BorderLayout.CENTER) } }
    DisposableEffect(host, visible) {
        if (visible) {
            host.attach()
            host.focus()
            onTitle(MyMessageBundle.message("panel.tab.terminal"))
        }
        onDispose { }
    }
    Column(Modifier.fillMaxSize()) {
        if (host.unavailable) {
            UnsupportedPage(
                "panel.terminal.unsupported",
                "panel.terminal.unsupported.hint",
                actionKey = "panel.terminal.open.ide",
                onAction = {
                    runCatching { ToolWindowManager.getInstance(project).getToolWindow("Terminal")?.activate(null) }
                        .onFailure { log.warn("panel: IDE terminal activation failed", it) }
                },
            )
        } else {
            SwingPanel(
                modifier = Modifier.fillMaxSize(),
                background = DevEcoTheme.messageBackground,
                factory = { swingHost },
            )
        }
    }
}

private val log = Logger.getInstance("org.deveco.code.session.panel.TerminalView")
