package org.deveco.code.session.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Core new-tab entry points and in-tab browser navigation. */
internal class NewTabViewTest {
    @Test
    fun `new tab cards show every action in reference order`() {
        assertEquals(
            listOf(
                NewTabIcon.TERMINAL,
                NewTabIcon.SIDE_CHAT,
                NewTabIcon.PROJECT_FILES,
                NewTabIcon.CHANGES,
                NewTabIcon.ARTIFACTS,
                NewTabIcon.SUBAGENTS,
            ),
            newTabCards().map { it.icon },
        )
    }

    @Test
    fun `new tab layout reflows by width and height`() {
        assertEquals(1, newTabLayout(widthDp = 200f, heightDp = 700f).columns)
        assertEquals(2, newTabLayout(widthDp = 360f, heightDp = 700f).columns)
        assertEquals(5, newTabLayout(widthDp = 760f, heightDp = 700f).columns)
        assertEquals(6, newTabLayout(widthDp = 1200f, heightDp = 700f).columns)
        assertEquals(5, newTabLayout(widthDp = 760f, heightDp = 320f).columns)
        assertEquals(56, newTabLayout(widthDp = 760f, heightDp = 320f).cardHeightDp)
        assertEquals(72, newTabLayout(widthDp = 760f, heightDp = 700f).cardHeightDp)
        assertEquals(137, newTabLayout(widthDp = 760f, heightDp = 700f).cardWidthDp)
        assertEquals(151, newTabLayout(widthDp = 1200f, heightDp = 700f).cardWidthDp)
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
