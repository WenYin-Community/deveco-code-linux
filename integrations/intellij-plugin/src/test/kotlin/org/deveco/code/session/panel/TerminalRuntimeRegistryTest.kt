package org.deveco.code.session.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.BorderLayout
import java.awt.Component
import javax.swing.JPanel

internal class TerminalRuntimeRegistryTest {
    @Test
    fun `missing platform is unavailable`() {
        val host = host(platform = { null })

        assertFalse(host.attach())
        assertEquals(TerminalHostStatus.Unavailable, host.status)
    }

    @Test
    fun `ui retry waits for the restored terminal viewport`() {
        var attempts = 0
        val host = host(platform = {
            object : TerminalPlatform {
                override fun start(tabId: String, onTerminated: () -> Unit): TerminalSession {
                    attempts++
                    if (attempts == 1) error("shell failed")
                    return FakeSession()
                }
            }
        })

        assertFalse(host.attachIfViewportReady(showing = true, width = 400, height = 500))
        assertEquals(TerminalHostStatus.StartFailed, host.status)
        assertFalse(host.retry())
        assertEquals(TerminalHostStatus.Idle, host.status)
        assertEquals(1, attempts)

        assertTrue(host.attachIfViewportReady(showing = true, width = 400, height = 500))
        assertEquals(TerminalHostStatus.Ready, host.status)
        assertEquals(2, attempts)
    }

    @Test
    fun `capacity can be retried after another terminal closes`() {
        var allowed = false
        var attempts = 0
        val host = host(
            platform = {
                object : TerminalPlatform {
                    override fun start(tabId: String, onTerminated: () -> Unit): TerminalSession {
                        attempts++
                        return FakeSession()
                    }
                }
            },
            canStart = { allowed },
        )

        assertFalse(host.attach())
        assertEquals(TerminalHostStatus.CapacityExceeded, host.status)
        assertEquals(0, attempts)
        allowed = true
        assertTrue(host.attach())
        assertEquals(1, attempts)
    }

    @Test
    fun `terminal does not start until its viewport is showing and sized`() {
        var attempts = 0
        val host = host(platform = {
            object : TerminalPlatform {
                override fun start(tabId: String, onTerminated: () -> Unit): TerminalSession {
                    attempts++
                    return FakeSession()
                }
            }
        })

        assertFalse(host.attachIfViewportReady(showing = true, width = 0, height = 500))
        assertFalse(host.attachIfViewportReady(showing = false, width = 400, height = 500))
        assertEquals(0, attempts)
        assertEquals(TerminalHostStatus.Idle, host.status)

        assertTrue(host.attachIfViewportReady(showing = true, width = 400, height = 500))
        assertEquals(1, attempts)
        assertEquals(TerminalHostStatus.Ready, host.status)
        assertTrue(host.attachIfViewportReady(showing = true, width = 400, height = 500))
        assertEquals(1, attempts)
    }

    @Test
    fun `mounting a terminal lays it out at its host size`() {
        val hostPanel = JPanel(BorderLayout())
        hostPanel.setSize(400, 500)
        val widget = JPanel()

        mountPanelWidget(hostPanel, widget)

        assertEquals(400, widget.width)
        assertEquals(500, widget.height)
    }

    @Test
    fun `ready terminal syncs its viewport without restarting`() {
        var attempts = 0
        val session = FakeSession()
        val host = host(platform = {
            object : TerminalPlatform {
                override fun start(tabId: String, onTerminated: () -> Unit): TerminalSession {
                    attempts++
                    return session
                }
            }
        })

        assertTrue(host.attachIfViewportReady(showing = true, width = 400, height = 500))
        assertEquals(1, attempts)
        assertEquals(1, session.viewportSyncs)

        assertTrue(host.attachIfViewportReady(showing = true, width = 650, height = 500))
        assertEquals(1, attempts)
        assertEquals(2, session.viewportSyncs)

        assertFalse(host.attachIfViewportReady(showing = false, width = 650, height = 500))
        assertEquals(2, session.viewportSyncs)
    }

    @Test
    fun `process exit disposes runtime and notifies the owner`() {
        var terminate: (() -> Unit)? = null
        var attempts = 0
        var exited = 0
        val session = FakeSession("last output")
        val host = host(
            platform = {
                object : TerminalPlatform {
                    override fun start(tabId: String, onTerminated: () -> Unit): TerminalSession {
                        attempts++
                        terminate = onTerminated
                        return session
                    }
                }
            },
            onProcessExited = { exited++ },
        )

        assertTrue(host.attachIfViewportReady(showing = true, width = 400, height = 500))
        assertEquals("last output", host.snapshot())
        terminate!!()

        assertEquals(1, exited)
        assertFalse(host.hasRuntime)
        assertTrue(session.disposed)
        assertFalse(host.retry())
        assertFalse(host.attachIfViewportReady(showing = true, width = 400, height = 500))
        assertEquals(1, attempts)
    }

    private fun host(
        platform: () -> TerminalPlatform?,
        canStart: () -> Boolean = { true },
        onRuntimeChanged: () -> Unit = {},
        onProcessExited: (TerminalHost) -> Unit = {},
    ): TerminalHost = TerminalHost(
        tabId = "tab",
        platform = platform,
        canStart = canStart,
        onRuntimeChanged = onRuntimeChanged,
        onProcessExited = onProcessExited,
        dispatchTermination = { it() },
    )
}

private class FakeSession(var text: String = "") : TerminalSession {
    private val content = JPanel()
    var viewportSyncs = 0
    var disposed = false

    override val component: Component get() = content

    override fun focus() = Unit

    override fun syncViewport() {
        viewportSyncs++
    }

    override fun captureOutput(maxChars: Int, maxLines: Int): CapturedTerminalOutput =
        CapturedTerminalOutput(text.takeLast(maxChars), text.length > maxChars)

    override fun dispose() {
        disposed = true
    }
}
