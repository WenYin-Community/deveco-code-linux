package org.deveco.code.session.ui.messages

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MiddleEllipsisPathTest {
    @Test
    fun `long paths keep the complete file name`() {
        val path = "C:/projects/deveco-code/integrations/intellij-plugin/src/main/kotlin/PanelDataStore.kt"

        val display = middleEllipsisPath(path) { it.length <= 48 }

        assertTrue(display.length <= 48)
        assertTrue(display.endsWith("PanelDataStore.kt"))
        assertTrue(display.length - "PanelDataStore.kt".length >= 0)
    }

    @Test
    fun `narrow widths fall back to the untouched file name`() {
        val name = "PanelDataStore.kt"
        val path = "C:/projects/deveco-code/$name"

        assertEquals(name, middleEllipsisPath(path) { it.length <= name.length })
    }

    @Test
    fun `a name wider than the panel is returned whole`() {
        val path = "C:/projects/deveco-code/PanelDataStore.kt"

        assertEquals("PanelDataStore.kt", middleEllipsisPath(path) { it.length <= 4 })
    }
}
