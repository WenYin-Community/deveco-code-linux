package org.deveco.code.session.panel

import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Test

internal class ChangesRangeContextTest {
    @Test
    fun `branch menu height follows items and stays bounded`() {
        assertEquals(40, branchBaseMenuHeight(1))
        assertEquals(112, branchBaseMenuHeight(4))
        assertEquals(240, branchBaseMenuHeight(20))
    }

    @Test
    fun `range menu opens below its anchor and keeps room for the commit submenu`() {
        assertEquals(178, changesRangeMenuHeight())

        val bounds = changesRangePopupBounds(
            anchor = Rect(left = 80f, top = 20f, right = 160f, bottom = 48f),
            density = 1f,
            hostWidth = 700,
            hostHeight = 600,
            width = 500,
            height = 320,
        )

        assertEquals(80, bounds.x)
        assertEquals(52, bounds.y)
        assertEquals(500, bounds.width)
        assertEquals(320, bounds.height)
    }

    @Test
    fun `range submenu keeps its width when wider than the host`() {
        val bounds = changesRangePopupBounds(
            anchor = Rect(left = 100f, top = 20f, right = 180f, bottom = 48f),
            density = 1f,
            hostWidth = 450,
            hostHeight = 600,
            width = 500,
            height = 178,
        )

        assertEquals(0, bounds.x)
        assertEquals(500, bounds.width)
    }

    @Test
    fun `branch popup opens below and right aligns to its anchor`() {
        val bounds = branchBasePopupBounds(
            anchor = Rect(left = 900f, top = 20f, right = 940f, bottom = 40f),
            density = 2f,
            hostWidth = 800,
            hostHeight = 600,
            width = 210,
            height = 112,
        )

        assertEquals(260, bounds.x)
        assertEquals(22, bounds.y)
        assertEquals(210, bounds.width)
        assertEquals(112, bounds.height)
    }

    @Test
    fun `branch popup flips above when bottom space is insufficient`() {
        val bounds = branchBasePopupBounds(
            anchor = Rect(left = 900f, top = 1120f, right = 940f, bottom = 1160f),
            density = 2f,
            hostWidth = 800,
            hostHeight = 600,
            width = 210,
            height = 112,
        )

        assertEquals(446, bounds.y)
    }

    @Test
    fun `branch popup stays inside the host horizontally`() {
        val left = branchBasePopupBounds(
            anchor = Rect(left = 60f, top = 20f, right = 100f, bottom = 40f),
            density = 2f,
            hostWidth = 600,
            hostHeight = 600,
            width = 210,
            height = 112,
        )
        val right = branchBasePopupBounds(
            anchor = Rect(left = 1160f, top = 20f, right = 1200f, bottom = 40f),
            density = 2f,
            hostWidth = 500,
            hostHeight = 600,
            width = 210,
            height = 112,
        )

        assertEquals(0, left.x)
        assertEquals(290, right.x)
    }
}
