package org.deveco.code.session.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Core tab lifecycle: open, restore, reuse, close, and in-tab navigation. */
internal class PanelStateMachineTest {
    private var counter = 0
    private val newId: () -> String = { "tab-${counter++}" }

    @Test
    fun `first open creates exactly one blank tab`() {
        val state = PanelStateMachine.toggle(PanelState(), newId)

        assertTrue(state.opened)
        assertEquals(1, state.tabs.size)
        assertEquals(PanelTabType.BLANK, state.tabs.single().type)
        assertEquals(state.tabs.single().id, state.activeTabId)
    }

    @Test
    fun `reopening restores tabs order active tab and width`() {
        val first = PanelStateMachine.openView(PanelState(), PanelTabType.CHANGES, newId)
        val second = PanelStateMachine.openView(first, PanelTabType.BROWSER, newId)
        val resized = PanelStateMachine.resize(second, 0.4f)
        val withState = PanelStateMachine.updateTabState(resized, resized.tabs.first().id) {
            it.copy(selectedPath = "src/a.kt")
        }

        val reopened = PanelStateMachine.toggle(PanelStateMachine.toggle(withState, newId), newId)

        assertEquals(withState.tabs, reopened.tabs)
        assertEquals(withState.activeTabId, reopened.activeTabId)
        assertEquals(0.4f, reopened.proportion, 0.0001f)
        assertEquals("src/a.kt", reopened.tabState(reopened.tabs.first().id).selectedPath)
    }

    @Test
    fun `view button reuses its tab without adding a blank tab`() {
        val once = PanelStateMachine.openView(PanelState(), PanelTabType.CHANGES, newId)
        val twice = PanelStateMachine.openView(once, PanelTabType.CHANGES, newId)

        assertTrue(twice.opened)
        assertEquals(1, twice.tabs.size)
        assertEquals(once.tabs.single().id, twice.activeTabId)
    }

    @Test
    fun `closing the active tab activates the right neighbour then the left`() {
        val a = PanelStateMachine.newBlankTab(PanelState(), newId)
        val b = PanelStateMachine.newBlankTab(a, newId)
        val c = PanelStateMachine.newBlankTab(b, newId)
        val middle = PanelStateMachine.activate(c, b.tabs.last().id)

        val afterMiddle = PanelStateMachine.closeTab(middle, middle.activeTabId!!)
        assertEquals(c.tabs.last().id, afterMiddle.activeTabId)

        val lastActive = PanelStateMachine.activate(afterMiddle, afterMiddle.tabs.last().id)
        val afterLast = PanelStateMachine.closeTab(lastActive, lastActive.activeTabId!!)
        assertEquals(afterLast.tabs.last().id, afterLast.activeTabId)
    }

    @Test
    fun `closing the last tab collapses and forgets the tab state`() {
        val opened = PanelStateMachine.openView(PanelState(), PanelTabType.SIDE_CHAT, newId)
        val tabId = opened.tabs.single().id
        val withState = PanelStateMachine.updateTabState(opened, tabId) { it.copy(sideChatSessionId = "ses-side") }

        val closed = PanelStateMachine.closeTab(withState, tabId)

        assertFalse(closed.opened)
        assertTrue(closed.tabs.isEmpty())
        assertNull(closed.activeTabId)
        assertTrue(closed.tabStates.isEmpty())
        assertEquals(PanelTabType.BLANK, PanelStateMachine.toggle(closed, newId).tabs.single().type)
    }

    @Test
    fun `new tab card opens the view inside the same tab`() {
        val blank = PanelStateMachine.toggle(PanelState(), newId)
        val tabId = blank.tabs.single().id
        val opened = PanelStateMachine.openViewInTab(blank, tabId, PanelTabType.CHANGES)

        assertEquals(1, opened.tabs.size)
        assertEquals(tabId, opened.tabs.single().id)
        assertEquals(PanelTabType.CHANGES, opened.tabs.single().type)
        assertEquals(tabId, opened.activeTabId)
    }

    @Test
    fun `dragging a tab moves it to the target index`() {
        val first = PanelStateMachine.newBlankTab(PanelState(), newId)
        val second = PanelStateMachine.newBlankTab(first, newId)
        val third = PanelStateMachine.newBlankTab(second, newId)
        val original = third.tabs.map { it.id }

        val moved = PanelStateMachine.move(third, from = 0, to = 2)

        assertEquals(listOf(original[1], original[2], original[0]), moved.tabs.map { it.id })
        assertEquals(third.activeTabId, moved.activeTabId)
    }
}
