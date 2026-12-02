package org.deveco.code.session.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Core new-tab entry points and in-tab browser navigation. */
internal class NewTabViewTest {
    @Test
    fun `new tab has six cards in panel order`() {
        assertEquals(
            listOf(
                NewTabIcon.TERMINAL,
                NewTabIcon.CHANGES,
                NewTabIcon.SUBAGENTS,
                NewTabIcon.SIDE_CHAT,
                NewTabIcon.PROJECT_FILES,
                NewTabIcon.ARTIFACTS,
            ),
            newTabCards().map { it.icon },
        )
    }

    @Test
    fun `URL entry opens the browser in the same tab with the normalized address`() {
        val blank = PanelStateMachine.newBlankTab(PanelState()) { "tab" }
        val browser = PanelStateMachine.openViewInTab(blank, "tab", PanelTabType.BROWSER, "example.com")

        assertEquals("tab", browser.activeTabId)
        assertEquals("https://example.com", browser.tabState("tab").url)
        assertNull(PanelStateMachine.openViewInTab(blank, "tab", PanelTabType.TERMINAL, "ignored").tabState("tab").url)
    }
}
