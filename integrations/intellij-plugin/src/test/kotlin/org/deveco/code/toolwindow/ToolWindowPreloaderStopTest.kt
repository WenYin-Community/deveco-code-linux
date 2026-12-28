package org.deveco.code.toolwindow

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolWindowPreloaderStopTest {

    @After
    fun resetStopping() {
        ToolWindowPreloader.resetForTest()
    }

    @Test
    fun `stopping truncates the platform enumeration phase`() {
        ToolWindowPreloader.stop()
        assertTrue(ToolWindowPreloader.platformClassNames(javaClass.classLoader).isEmpty())
    }

    @Test
    fun `stopping skips class predefinition`() {
        ToolWindowPreloader.stop()
        assertEquals(0, ToolWindowPreloader.predefineClasses(listOf("java.lang.String"), javaClass.classLoader))
    }

    @Test
    fun `stopping skips compose font cache initialization`() {
        ToolWindowPreloader.stop()
        val loaded = mutableListOf<String>()
        val loader = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                loaded.add(name)
                return super.loadClass(name, resolve)
            }
        }
        ToolWindowPreloader.initializeComposeFontCache(loader)
        assertTrue(loaded.isEmpty())
    }

    @Test
    fun `stopping during class predefinition leaves remaining classes untouched`() {
        val loaded = mutableListOf<String>()
        val loader = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                loaded.add(name)
                val type = super.loadClass(name, resolve)
                ToolWindowPreloader.stop()
                return type
            }
        }
        assertEquals(1, ToolWindowPreloader.predefineClasses(listOf("java.lang.String", "java.lang.Integer"), loader))
        assertEquals(listOf("java.lang.String"), loaded)
    }
}
