package org.deveco.code.session.ui.messages

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test

class CodeBlockHeightTest {
    private val totalPadding = 24.dp
    private val oneSidePadding = 12.dp
    private val borderInset = 6.dp

    @Test
    fun `short block outer height includes border inset so viewport has no overflow`() {
        val lineHeight = 20.dp
        val contentHeight = lineHeight * 3 + totalPadding

        val heights = codeBlockHeights(contentHeight, lineCount = 3)

        assertEquals((contentHeight + borderInset).value, heights.collapsed.value, 0.001f)
        assertEquals((contentHeight + borderInset).value, heights.expanded.value, 0.001f)
        assertEquals(contentHeight.value, (heights.collapsed - borderInset).value, 0.001f)
    }

    @Test
    fun `long block max heights show only the requested lines`() {
        val lineHeight = 20.dp
        val contentHeight = lineHeight * 60 + totalPadding

        val heights = codeBlockHeights(contentHeight, lineCount = 60)

        val collapsedViewport = lineHeight * 5 + oneSidePadding
        val expandedViewport = lineHeight * 20 + oneSidePadding
        assertEquals((collapsedViewport + borderInset).value, heights.collapsed.value, 0.001f)
        assertEquals((heights.collapsed - borderInset).value, collapsedViewport.value, 0.001f)
        assertEquals((expandedViewport + borderInset).value, heights.expanded.value, 0.001f)
        assertEquals((heights.expanded - borderInset).value, expandedViewport.value, 0.001f)
    }

    @Test
    fun `unmeasured content falls back to 19_5dp line height including border inset`() {
        val fallbackLineHeight = 19.5.dp

        val heights = codeBlockHeights(contentHeight = 0.dp, lineCount = 0)

        assertEquals(
            (fallbackLineHeight * 5 + oneSidePadding + borderInset).value,
            heights.collapsed.value,
            0.001f,
        )
        assertEquals(
            (fallbackLineHeight * 20 + oneSidePadding + borderInset).value,
            heights.expanded.value,
            0.001f,
        )
    }
}
