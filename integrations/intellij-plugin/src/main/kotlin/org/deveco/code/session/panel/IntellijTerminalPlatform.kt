package org.deveco.code.session.panel

import com.intellij.openapi.Disposable
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.terminal.JBTerminalWidget
import com.jediterm.terminal.RequestOrigin
import java.awt.Component

/** Registered by deveco-terminal.xml, so this class is not loaded without the Terminal plugin. */
class IntellijTerminalPlatform(private val project: Project) : TerminalPlatform {
    override fun start(tabId: String): TerminalSession {
        val anchor = Disposer.newDisposable("DevEco panel terminal $tabId")
        return try {
            val manager = org.jetbrains.plugins.terminal.TerminalToolWindowManager.getInstance(project)
            val options = org.jetbrains.plugins.terminal.ShellStartupOptions.Builder()
                .workingDirectory(project.basePath ?: System.getProperty("user.home"))
                .build()
            val widget = manager.terminalRunner.startShellTerminalWidget(anchor, options, true)
            IntellijTerminalSession(anchor, widget)
        } catch (error: Throwable) {
            Disposer.dispose(anchor)
            throw error
        }
    }
}

private class IntellijTerminalSession(
    private val anchor: Disposable,
    private val widget: com.intellij.terminal.ui.TerminalWidget,
) : TerminalSession {
    @Volatile
    private var disposed = false
    private var warnedUnsupported = false

    override val component: Component = widget.component

    override fun focus() {
        if (!disposed) widget.requestFocus()
    }

    override fun syncViewport() {
        if (disposed) return
        val terminal = terminalWidget() ?: return
        val ttyConnector = terminal.ttyConnector ?: return
        terminal.component.validate()
        val size = terminal.terminalPanel.getTerminalSizeFromComponent() ?: return
        if (size.columns <= 0 || size.rows <= 0) return
        // TerminalStarter.postResize queues the model resize and delays the PTY resize by
        // 500ms. Update both sides synchronously so a command started right after a drag
        // cannot format its output with the previous column count.
        terminal.terminal.resize(size, RequestOrigin.User)
        ttyConnector.resize(size)
    }

    override fun captureOutput(maxChars: Int, maxLines: Int): CapturedTerminalOutput {
        if (disposed) return CapturedTerminalOutput("", false)
        // The 261 runner returns a TerminalWidgetBridge; unwrap the delegate through the
        // public bridge helper instead of the old direct cast that always failed.
        val terminal = terminalWidget()
        if (terminal == null) {
            if (!warnedUnsupported) {
                warnedUnsupported = true
                log.warn("panel: terminal widget does not expose a bounded text buffer: ${widget.javaClass.name}")
            }
            return CapturedTerminalOutput("", false)
        }

        val selected = stripTerminalWideCharFillers(terminal.selectedText.orEmpty())
        if (selected.isNotBlank()) {
            return projectTerminalSelection(selected, maxChars, maxLines)
        }

        val buffer = terminal.terminalTextBuffer
        buffer.lock()
        try {
            val screenLines = buffer.screenLinesCount
            val lines = ArrayList<TerminalTextLineView>(minOf(screenLines, maxLines))
            for (screenIndex in maxOf(0, screenLines - maxLines) until screenLines) {
                val line = buffer.getLine(screenIndex)
                // TerminalLine.charAt rebuilds the whole line for every call; materialize each
                // of the (at most maxLines) copied lines once so the copy stays linear.
                val text = stripTerminalWideCharFillers(line.text)
                lines += object : TerminalTextLineView {
                    override val length: Int = text.length
                    override val wrapped: Boolean = line.isWrapped
                    override fun charAt(index: Int): Char = text[index]
                }
            }
            return projectTerminalTail(lines, maxChars, maxLines, hasEarlierLines = screenLines > maxLines)
        } finally {
            buffer.unlock()
        }
    }

    override fun dispose() {
        if (disposed) return
        disposed = true
        Disposer.dispose(anchor)
    }

    private fun terminalWidget(): JBTerminalWidget? =
        widget as? JBTerminalWidget ?: JBTerminalWidget.asJediTermWidget(widget)
}

private val log = Logger.getInstance("org.deveco.code.session.panel.IntellijTerminalPlatform")
