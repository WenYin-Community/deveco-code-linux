package org.deveco.code.session.panel

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test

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

    @Test
    fun `dragged tab stays under the pointer after horizontal scrolling`() {
        assertEquals(
            0f,
            tabDragTranslationX(
                pointerViewportXPx = 120f,
                grabOffsetPx = 20f,
                slotXPx = 400f,
                scrollPx = 300,
                viewportWidthPx = 240f,
                tabWidthPx = 88f,
            ),
            0.001f,
        )
        assertEquals(
            20f,
            tabDragTranslationX(
                pointerViewportXPx = 120f,
                grabOffsetPx = 20f,
                slotXPx = 400f,
                scrollPx = 320,
                viewportWidthPx = 240f,
                tabWidthPx = 88f,
            ),
            0.001f,
        )
    }

    @Test
    fun `dragged tab is clamped to the visible viewport`() {
        assertEquals(
            -100f,
            tabDragTranslationX(
                pointerViewportXPx = 5f,
                grabOffsetPx = 20f,
                slotXPx = 400f,
                scrollPx = 300,
                viewportWidthPx = 240f,
                tabWidthPx = 88f,
            ),
            0.001f,
        )
        assertEquals(
            52f,
            tabDragTranslationX(
                pointerViewportXPx = 235f,
                grabOffsetPx = 20f,
                slotXPx = 400f,
                scrollPx = 300,
                viewportWidthPx = 240f,
                tabWidthPx = 88f,
            ),
            0.001f,
        )
    }

    @Test
    fun `drag edge scrolling only activates near viewport edges`() {
        assertEquals(-1, tabDragScrollDirection(pointerXPx = 10f, viewportWidthPx = 240f, edgeZonePx = 24f))
        assertEquals(0, tabDragScrollDirection(pointerXPx = 120f, viewportWidthPx = 240f, edgeZonePx = 24f))
        assertEquals(1, tabDragScrollDirection(pointerXPx = 230f, viewportWidthPx = 240f, edgeZonePx = 24f))
    }

    @Test
    fun `tab list popup right aligns below its anchor`() {
        val bounds = tabListPopupBounds(
            anchor = Rect(left = 500f, top = 20f, right = 540f, bottom = 60f),
            width = 200,
            height = 68,
            anchorGap = 2,
        )

        assertEquals(340, bounds.x)
        assertEquals(62, bounds.y)
        assertEquals(200, bounds.width)
        assertEquals(68, bounds.height)
    }

    @Test
    fun `tab list popup anchor converts device pixels to Swing points`() {
        val anchor = tabListPopupAnchor(
            anchor = Rect(left = 884f, top = 12f, right = 932f, bottom = 60f),
            density = 2f,
        )

        assertEquals(Rect(left = 442f, top = 6f, right = 466f, bottom = 30f), anchor)
    }

    @Test
    fun `tab list search filters titles case insensitively`() {
        val tabs = listOf(
            PanelTab("terminal", PanelTabType.TERMINAL, "Terminal"),
            PanelTab("files", PanelTabType.PROJECT_FILES, "Project Files"),
            PanelTab("chat", PanelTabType.SIDE_CHAT, "Side Chat"),
        )

        assertEquals(listOf("terminal"), filterPanelTabs(tabs, "term").map { it.id })
        assertEquals(listOf("files"), filterPanelTabs(tabs, " FILE ").map { it.id })
        assertEquals(tabs, filterPanelTabs(tabs, ""))
    }
}
