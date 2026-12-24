package org.deveco.code.session.panel

import com.intellij.testFramework.LightPlatformTestCase
import com.intellij.util.ui.UIUtil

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
}
