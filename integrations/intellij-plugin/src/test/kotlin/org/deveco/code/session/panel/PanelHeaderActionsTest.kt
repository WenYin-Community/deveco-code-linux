package org.deveco.code.session.panel

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

internal class PanelHeaderActionsTest {
    private val changes = Rect(left = 300f, top = 0f, right = 324f, bottom = 24f)
    private val subagents = Rect(left = 324f, top = 0f, right = 348f, bottom = 24f)
    private val toggle = Rect(left = 348f, top = 0f, right = 372f, bottom = 24f)

    @Test
    fun `clicks outside action bounds do nothing`() {
        assertNull(panelHeaderActionAt(Offset(40f, 12f), changes, subagents, toggle))
        assertNull(panelHeaderActionAt(Offset(310f, 30f), changes, subagents, toggle))
    }

    @Test
    fun `clicks inside each action bounds select that action`() {
        assertEquals(PanelHeaderAction.CHANGES, panelHeaderActionAt(Offset(300f, 0f), changes, subagents, toggle))
        assertEquals(PanelHeaderAction.SUBAGENTS, panelHeaderActionAt(Offset(336f, 12f), changes, subagents, toggle))
        assertEquals(PanelHeaderAction.TOGGLE, panelHeaderActionAt(Offset(360f, 23f), changes, subagents, toggle))
    }

    @Test
    fun `header action follows the active panel tab only`() {
        val tabs = listOf(
            PanelTab("changes", PanelTabType.CHANGES, "Changes"),
            PanelTab("subagents", PanelTabType.SUBAGENTS, "Subagents"),
        )

        assertEquals(
            PanelHeaderAction.SUBAGENTS,
            activePanelHeaderAction(PanelState(opened = true, tabs = tabs, activeTabId = "subagents")),
        )
        assertNull(
            activePanelHeaderAction(PanelState(opened = false, tabs = tabs, activeTabId = "subagents")),
        )
    }
}
