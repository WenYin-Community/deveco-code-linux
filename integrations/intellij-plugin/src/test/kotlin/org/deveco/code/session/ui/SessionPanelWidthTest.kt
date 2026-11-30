package org.deveco.code.session.ui

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test

internal class SessionPanelWidthTest {

    @Test
    fun `clamps into the preferred range on a normal window`() {
        val max = 700.dp
        assertEquals(400.dp, clampPanelWidth(400.dp, max))
        assertEquals(240.dp, clampPanelWidth(100.dp, max))
        assertEquals(700.dp, clampPanelWidth(999.dp, max))
    }

    @Test
    fun `narrow window never throws and caps at the maximum`() {
        // A window narrower than the preferred minimum (240 / 0.7 ≈ 343dp)
        // must clamp to the maximum instead of throwing min > max; the pane
        // then fills the whole narrow window.
        val max = 200.dp
        assertEquals(200.dp, clampPanelWidth(999.dp, max))
        assertEquals(200.dp, clampPanelWidth(50.dp, max))
    }
}