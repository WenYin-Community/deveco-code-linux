package org.deveco.code.session.panel

import com.intellij.openapi.Disposable
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.terminal.JBTerminalWidget
import com.intellij.util.concurrency.AppExecutorUtil
import com.jediterm.core.util.TermSize
import com.jediterm.terminal.RequestOrigin
import com.jediterm.terminal.TtyConnector
import java.awt.Component
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.swing.SwingUtilities

/** Registered by deveco-terminal.xml, so this class is not loaded without the Terminal plugin. */
class IntellijTerminalPlatform(private val project: Project) : TerminalPlatform {
    // Platform-managed executor: never shut it down; sessions stop through their
    // disposed gate and drop queued resize work once they are gone.
    private val resizeExecutor =
        AppExecutorUtil.createBoundedApplicationPoolExecutor("DevEcoTerminalPtyResize", 1)

    override fun start(tabId: String, onTerminated: () -> Unit): TerminalSession {
        val anchor = Disposer.newDisposable("DevEco panel terminal $tabId")
        return try {
            val manager = org.jetbrains.plugins.terminal.TerminalToolWindowManager.getInstance(project)
            val options = org.jetbrains.plugins.terminal.ShellStartupOptions.Builder()
                .workingDirectory(project.basePath ?: System.getProperty("user.home"))
                .build()
            val widget = manager.terminalRunner.startShellTerminalWidget(anchor, options, true)
            val notified = AtomicBoolean(false)
            widget.addTerminationCallback(
                Runnable {
                    if (notified.compareAndSet(false, true)) {
                        SwingUtilities.invokeLater { onTerminated() }
                    }
                },
                anchor,
            )
            IntellijTerminalSession(anchor, widget, resizeExecutor)
        } catch (error: Throwable) {
            Disposer.dispose(anchor)
            throw error
        }
    }
}

private class IntellijTerminalSession(
    private val anchor: Disposable,
    private val widget: com.intellij.terminal.ui.TerminalWidget,
    private val resizeExecutor: Executor,
) : TerminalSession {
    @Volatile
    private var disposed = false
    private var warnedUnsupported = false
    private val pendingPtyResize = AtomicReference<PendingPtyResize?>(null)
    private val resizeWorkerQueued = AtomicBoolean(false)
    private val pendingViewportSync = AtomicBoolean(false)
    private var lastSyncedSize: TermSize? = null

    override val component: Component = widget.component

    override fun focus() {
        if (!disposed) widget.requestFocus()
    }

    override fun syncViewport() {
        if (disposed) return
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater { syncViewport() }
            return
        }
        val terminal = terminalWidget() ?: return
        val ttyConnector = terminal.ttyConnector
        if (ttyConnector == null) {
            scheduleViewportSyncWhenConnectorReady()
            return
        }
        terminal.component.validate()
        val size = terminal.terminalPanel.getTerminalSizeFromComponent() ?: return
        if (size.columns <= 0 || size.rows <= 0) return
        val modelSize = terminal.terminal.size
        val previous = lastSyncedSize
        if (previous != null &&
            previous.columns == size.columns &&
            previous.rows == size.rows &&
            modelSize.columns == size.columns &&
            modelSize.rows == size.rows
        ) {
            return
        }
        lastSyncedSize = size
        terminal.terminal.resize(size, RequestOrigin.User)
        queuePtyResize(ttyConnector, size)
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
        try {
            pendingViewportSync.set(false)
            pendingPtyResize.set(null)
        } finally {
            Disposer.dispose(anchor)
        }
    }

    private fun terminalWidget(): JBTerminalWidget? =
        widget as? JBTerminalWidget ?: JBTerminalWidget.asJediTermWidget(widget)

    private fun scheduleViewportSyncWhenConnectorReady() {
        if (!pendingViewportSync.compareAndSet(false, true)) return
        runCatching {
            widget.ttyConnectorAccessor.executeWithTtyConnector {
                SwingUtilities.invokeLater {
                    if (pendingViewportSync.compareAndSet(true, false) && !disposed) {
                        syncViewport()
                    }
                }
            }
        }.onFailure {
            pendingViewportSync.set(false)
            log.warn("panel: failed to wait for terminal PTY connector", it)
        }
    }

    private fun queuePtyResize(connector: TtyConnector, size: TermSize) {
        // One worker owns PTY writes; newer viewport sizes replace any unread request.
        pendingPtyResize.set(PendingPtyResize(connector, size))
        scheduleQueuedPtyResize()
    }

    private fun scheduleQueuedPtyResize() {
        if (disposed || pendingPtyResize.get() == null) return
        if (!resizeWorkerQueued.compareAndSet(false, true)) return
        try {
            resizeExecutor.execute { flushPtyResize() }
        } catch (error: RejectedExecutionException) {
            resizeWorkerQueued.set(false)
            if (!disposed) log.warn("panel: terminal resize worker rejected a request", error)
        }
    }

    private fun flushPtyResize() {
        val pending = pendingPtyResize.getAndSet(null)
        if (pending != null && !disposed && !Disposer.isDisposed(anchor)) {
            runCatching { pending.connector.resize(pending.size) }
                .onFailure { log.warn("panel: terminal PTY resize failed", it) }
        }
        resizeWorkerQueued.set(false)
        scheduleQueuedPtyResize()
    }
}

private data class PendingPtyResize(val connector: TtyConnector, val size: TermSize)

private val log = Logger.getInstance("org.deveco.code.session.panel.IntellijTerminalPlatform")
