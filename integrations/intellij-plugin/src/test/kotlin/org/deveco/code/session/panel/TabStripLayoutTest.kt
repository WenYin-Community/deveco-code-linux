package org.deveco.code.session.panel

import org.junit.Assert.assertEquals
import org.junit.Test
import androidx.compose.ui.unit.dp

/** Wheel input is fractional on trackpads, so whole steps must accumulate. */
internal class TabStripLayoutTest {
    @Test
    fun `wheel input accumulates into whole steps`() {
        val first = consumeTabWheel(remainder = 0f, delta = 0.6f)
        assertEquals(0, first.count)
        assertEquals(0.6f, first.remainder, 0.0001f)

        val second = consumeTabWheel(remainder = first.remainder, delta = 0.6f)
        assertEquals(1, second.count)
        assertEquals(0.2f, second.remainder, 0.0001f)
    }

    @Test
    fun `reverse wheel input also accumulates into whole steps`() {
        val first = consumeTabWheel(remainder = 0f, delta = -0.7f)
        assertEquals(0, first.count)
        assertEquals(-0.7f, first.remainder, 0.0001f)

        val second = consumeTabWheel(remainder = first.remainder, delta = -0.7f)
        assertEquals(-1, second.count)
        assertEquals(-0.4f, second.remainder, 0.0001f)
    }

    @Test
    fun `wheel target moves in either direction and clamps to the scroll range`() {
        assertEquals(96, tabWheelScrollTarget(currentPx = 40, steps = 1, stepPx = 56, maxPx = 200))
        assertEquals(0, tabWheelScrollTarget(currentPx = 40, steps = -1, stepPx = 56, maxPx = 200))
        assertEquals(200, tabWheelScrollTarget(currentPx = 180, steps = 1, stepPx = 56, maxPx = 200))
        assertEquals(0, tabWheelScrollTarget(currentPx = 0, steps = 1, stepPx = 56, maxPx = 0))
    }

    @Test
    fun `tabs share the strip width equally`() {
        assertEquals(100f, equalTabWidth(availableWidth = 308.dp, tabCount = 3).value, 0.001f)
    }

    @Test
    fun `tabs scale with the strip width`() {
        assertEquals(133.33f, equalTabWidth(availableWidth = 408.dp, tabCount = 3).value, 0.01f)
    }

    @Test
    fun `tabs keep a minimum width before scrolling`() {
        assertEquals(88f, equalTabWidth(availableWidth = 208.dp, tabCount = 3).value, 0.001f)
    }

    @Test
    fun `a single tab does not grow past the maximum width`() {
        assertEquals(240f, equalTabWidth(availableWidth = 800.dp, tabCount = 1).value, 0.001f)
    }

    @Test
    fun `drag target is the nearest slot center`() {
        assertEquals(0, tabReorderTarget(centerPx = 40f, tabWidthPx = 100f, gapPx = 4f, tabCount = 4))
        assertEquals(1, tabReorderTarget(centerPx = 120f, tabWidthPx = 100f, gapPx = 4f, tabCount = 4))
        assertEquals(2, tabReorderTarget(centerPx = 250f, tabWidthPx = 100f, gapPx = 4f, tabCount = 4))
    }

    @Test
    fun `drag target clamps to the first and last slot`() {
        assertEquals(0, tabReorderTarget(centerPx = -80f, tabWidthPx = 100f, gapPx = 4f, tabCount = 4))
        assertEquals(3, tabReorderTarget(centerPx = 5000f, tabWidthPx = 100f, gapPx = 4f, tabCount = 4))
        assertEquals(0, tabReorderTarget(centerPx = 10f, tabWidthPx = 100f, gapPx = 4f, tabCount = 0))
    }
}
