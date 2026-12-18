package org.deveco.code.session.ui.markdown

import androidx.compose.ui.graphics.Color
import com.intellij.testFramework.LightPlatformTestCase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

class MarkdownCodeRenderingTest : LightPlatformTestCase() {
    fun testHighlightsFencedCodeWithIdeColorScheme() {
        val code = "fun main() {\n    println(\"hello\")\n}\n"
        val highlighted = highlightMarkdownCode(code, "kotlin", null)

        assertEquals(code, highlighted.text)
        assertTrue(highlighted.spanStyles.isNotEmpty())
        assertTrue(highlighted.spanStyles.any { it.item.color != Color.Unspecified })
    }
}
