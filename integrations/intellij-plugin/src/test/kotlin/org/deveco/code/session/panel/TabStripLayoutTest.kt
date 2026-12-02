package org.deveco.code.session.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Critical tab-strip behavior: bounded window, paging, and active-tab reveal. */
internal class TabStripLayoutTest {
    @Test
    fun `the window never holds more than the maximum`() {
        val window = tabScrollWindow(total = 20, requestedFirst = 0)

        assertEquals(TAB_STRIP_MAX_VISIBLE, window.count)
        assertTrue(window.canScrollRight)
        assertFalse(window.canScrollLeft)
    }

    @Test
    fun `scrolling moves a whole page and clamps the last window`() {
        val max = TAB_STRIP_MAX_VISIBLE
        val total = max * 2 + 3

        val first = tabScrollWindow(total, 0)
        val second = tabScrollWindow(total, first.firstIndex + tabScrollStep(first.count))
        val third = tabScrollWindow(total, second.firstIndex + tabScrollStep(second.count))

        assertEquals(0, first.firstIndex)
        assertEquals(max, second.firstIndex)
        assertEquals(total - max, third.firstIndex)
        assertFalse(third.canScrollRight)
        assertTrue(third.canScrollLeft)
    }

    @Test
    fun `only usable scroll directions consume strip width`() {
        assertEquals(2, tabStripActionCount(canScrollLeft = false, canScrollRight = false))
        assertEquals(3, tabStripActionCount(canScrollLeft = false, canScrollRight = true))
        assertEquals(3, tabStripActionCount(canScrollLeft = true, canScrollRight = false))
        assertEquals(4, tabStripActionCount(canScrollLeft = true, canScrollRight = true))
    }

    @Test
    fun `the tail window keeps the final tab visible without blank space`() {
        val widths = listOf(90, 120, 60, 140)
        val tail = tabTailWindow(widths, total = 4, budgetPx = 278, gapPx = 4)

        assertEquals(2, tail.firstIndex)
        assertEquals(2, tail.count)
        assertFalse(tail.canScrollRight)
    }

    @Test
    fun `a newly appended active tab scrolls into view`() {
        val window = tabRevealActive(total = 20, activeIndex = 19, currentFirst = 0, maxVisible = 4)

        assertEquals(16, window.firstIndex)
        assertEquals(4, window.count)
        assertTrue(window.canScrollLeft)
        assertFalse(window.canScrollRight)
    }
}
