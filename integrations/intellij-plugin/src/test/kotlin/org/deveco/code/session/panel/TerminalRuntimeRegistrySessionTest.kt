package org.deveco.code.session.panel

import com.intellij.serviceContainer.ComponentManagerImpl
import com.intellij.testFramework.LightPlatformTestCase
import com.intellij.util.ui.UIUtil
import org.deveco.code.session.SessionViewStateStore
import org.deveco.code.session.model.SessionViewState
import java.awt.Component
import javax.swing.JPanel

class TerminalRuntimeRegistrySessionTest : LightPlatformTestCase() {
    fun testReleaseSessionDisposesOnlyThatSessionsTerminals() {
        val registry = TerminalRuntimeRegistry(getProject())
        try {
            val first = registry.terminal("s1", "t1")
            val second = registry.terminal("s1", "t2")
            val other = registry.terminal("s2", "t1")

            registry.releaseSession("s1")
            UIUtil.dispatchAllInvocationEvents()

            assertNotSame(first, registry.terminal("s1", "t1"))
            assertNotSame(second, registry.terminal("s1", "t2"))
            assertSame(other, registry.terminal("s2", "t1"))
        } finally {
            registry.dispose()
        }
    }

    fun testReleasedSessionRestoresAsIdleTerminalWithoutRuntime() {
        val registry = TerminalRuntimeRegistry(getProject())
        try {
            val original = registry.terminal("s1", "t1")

            registry.releaseSession("s1")
            UIUtil.dispatchAllInvocationEvents()
            registry.releaseSession("s1")
            UIUtil.dispatchAllInvocationEvents()
            val restored = registry.terminal("s1", "t1")

            assertNotSame(original, restored)
            assertEquals(TerminalHostStatus.Idle, restored.status)
            assertFalse(restored.hasRuntime)
        } finally {
            registry.dispose()
        }
    }

    fun testCloseTerminalNotifiesAndRemovesBackgroundTab() {
        val project = getProject()
        val store = SessionViewStateStore(project)
        (project as ComponentManagerImpl).replaceServiceInstance(
            SessionViewStateStore::class.java,
            store,
            testRootDisposable,
        )
        val registry = TerminalRuntimeRegistry(project)
        val tab = PanelTab("t1", PanelTabType.TERMINAL, "Terminal")
        store.save(
            "s1",
            SessionViewState.initial().copy(
                panel = PanelState(opened = true, tabs = listOf(tab), activeTabId = tab.id),
            ),
        )
        var closed: Pair<String, String>? = null
        registry.addTabCloseListener("test") { sessionId, tabId -> closed = sessionId to tabId }
        try {
            val original = registry.terminal("s1", "t1")

            registry.closeTerminal("s1", "t1")
            UIUtil.dispatchAllInvocationEvents()

            assertEquals("s1" to "t1", closed)
            assertNotSame(original, registry.terminal("s1", "t1"))
            val panel = store.get("s1")!!.panel!!
            assertFalse(panel.opened)
            assertTrue(panel.tabs.isEmpty())
        } finally {
            store.remove("s1")
            registry.dispose()
            store.dispose()
        }
    }

    fun testProcessExitDisposesHostAndClosesItsTab() {
        val project = getProject()
        val store = SessionViewStateStore(project)
        (project as ComponentManagerImpl).replaceServiceInstance(
            SessionViewStateStore::class.java,
            store,
            testRootDisposable,
        )
        val tab = PanelTab("t1", PanelTabType.TERMINAL, "Terminal")
        store.save(
            "s1",
            SessionViewState.initial().copy(
                panel = PanelState(opened = true, tabs = listOf(tab), activeTabId = tab.id),
            ),
        )
        val session = RegistryFakeSession()
        var terminate: (() -> Unit)? = null
        val platform = object : TerminalPlatform {
            override fun start(tabId: String, onTerminated: () -> Unit): TerminalSession {
                terminate = onTerminated
                return session
            }
        }
        (project as ComponentManagerImpl).replaceServiceInstance(
            TerminalPlatform::class.java,
            platform,
            testRootDisposable,
        )
        val registry = TerminalRuntimeRegistry(project)
        var closed: Pair<String, String>? = null
        registry.addTabCloseListener("test") { sessionId, tabId -> closed = sessionId to tabId }
        try {
            val host = registry.terminal("s1", "t1")
            assertTrue(host.attachIfViewportReady(showing = true, width = 400, height = 500))

            terminate!!()
            UIUtil.dispatchAllInvocationEvents()

            assertEquals("s1" to "t1", closed)
            assertFalse(host.hasRuntime)
            assertTrue(session.disposed)
            assertTrue(registry.activeRuntimeSummaries().isEmpty())
            assertTrue(store.get("s1")!!.panel!!.tabs.isEmpty())
        } finally {
            store.remove("s1")
            registry.dispose()
            store.dispose()
        }
    }
}

private class RegistryFakeSession : TerminalSession {
    private val content = JPanel()
    var disposed = false

    override val component: Component get() = content

    override fun focus() = Unit

    override fun syncViewport() = Unit

    override fun captureOutput(maxChars: Int, maxLines: Int): CapturedTerminalOutput = CapturedTerminalOutput("", false)

    override fun dispose() {
        disposed = true
    }
}
