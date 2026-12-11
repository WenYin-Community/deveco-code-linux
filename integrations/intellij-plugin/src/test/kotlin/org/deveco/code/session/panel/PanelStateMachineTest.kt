package org.deveco.code.session.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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
    fun `changes tabs are scoped to their owner session`() {
        val main = PanelStateMachine.openChangesView(PanelState(), newId)
        val mainTabId = main.activeTabId!!
        assertNull(main.tabState(mainTabId).changesOwnerSessionId)

        // A side chat opening Changes gets its own tab, never the main chat's.
        val side = PanelStateMachine.openChangesView(main, newId, owner = "ses-side")
        assertEquals(2, side.tabs.size)
        assertEquals("ses-side", side.tabState(side.activeTabId!!).changesOwnerSessionId)

        // Reopening for the same owner activates the existing tab.
        val again = PanelStateMachine.openChangesView(side, newId, owner = "ses-side")
        assertEquals(2, again.tabs.size)
        assertEquals(side.activeTabId, again.activeTabId)

        // The main chat's button still lands on its own tab.
        val backToMain = PanelStateMachine.openChangesView(again, newId)
        assertEquals(2, backToMain.tabs.size)
        assertEquals(mainTabId, backToMain.activeTabId)
    }

    @Test
    fun `routing changes through a side chat carries the owner`() {
        val state = PanelState(opened = true, tabs = listOf(PanelTab("t1", PanelTabType.SIDE_CHAT, "Side")))
        val routed = routePanelView(state, PanelTabType.CHANGES, "src/a.kt", newId, owner = "ses-side")

        assertEquals("ses-side", routed.tabState(routed.activeTabId!!).changesOwnerSessionId)
        assertEquals(PanelTabType.CHANGES, routed.tabs.last().type)
    }

    @Test
    fun `failed close restores the tab and keeps a present tab untouched`() {
        val tab = PanelTab("side-tab", PanelTabType.SIDE_CHAT, "Side")
        val tabState = PanelTabState(sideChatSessionId = "ses-side")
        val closed = PanelState(opened = false)

        val restored = restoreClosedSideChatTab(closed, tab, tabState)
        assertTrue(restored.opened)
        assertEquals(listOf(tab), restored.tabs)
        assertEquals("side-tab", restored.activeTabId)
        assertEquals("ses-side", restored.tabState("side-tab").sideChatSessionId)

        // A retry that races a restored tab must not duplicate it.
        assertSame(restored, restoreClosedSideChatTab(restored, tab, tabState))

        // Restoring into a panel that moved on keeps the current activation.
        val other =
            PanelState(
                opened = true,
                tabs = listOf(PanelTab("browser", PanelTabType.BROWSER, "Web")),
                activeTabId = "browser",
            )
        val merged = restoreClosedSideChatTab(other, tab, tabState)
        assertEquals("browser", merged.activeTabId)
        assertEquals(2, merged.tabs.size)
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

    @Test
    fun `subagent detail flips the list tab in place and appends only beside details`() {
        val list = PanelStateMachine.openSubagentList(PanelState(), newId)
        val listTabId = list.activeTabId!!

        val detail = PanelStateMachine.openSubagentView(list, "ses-a", newId)
        assertEquals(1, detail.tabs.size)
        assertEquals(listTabId, detail.activeTabId)
        assertEquals("ses-a", detail.tabState(listTabId).subagentSessionId)

        val second = PanelStateMachine.openSubagentView(detail, "ses-b", newId)
        assertEquals(2, second.tabs.size)
        assertEquals("ses-b", second.tabState(second.activeTabId!!).subagentSessionId)

        val backToA = PanelStateMachine.openSubagentView(second, "ses-a", newId)
        assertEquals(2, backToA.tabs.size)
        assertEquals(listTabId, backToA.activeTabId)
    }

    @Test
    fun `back then reopen reuses the reverted tab instead of appending`() {
        val list = PanelStateMachine.openSubagentList(PanelState(), newId)
        val tabId = list.activeTabId!!
        val detail = PanelStateMachine.openSubagentView(list, "ses-a", newId)
        val back = PanelStateMachine.backSubagentView(detail, tabId)
        assertNull(back.tabState(tabId).subagentSessionId)

        val reopen = PanelStateMachine.openSubagentView(back, "ses-a", newId)

        assertEquals(1, reopen.tabs.size)
        assertEquals(tabId, reopen.activeTabId)
        assertEquals("ses-a", reopen.tabState(tabId).subagentSessionId)
    }

    @Test
    fun `reopening a backed-out child reuses its tab even after another child took the slot`() {
        val list = PanelStateMachine.openSubagentList(PanelState(), newId)
        val tabId = list.activeTabId!!
        val back = PanelStateMachine.backSubagentView(
            PanelStateMachine.openSubagentView(list, "ses-1", newId),
            tabId,
        )
        assertNull(back.tabState(tabId).subagentSessionId)
        assertEquals("ses-1", back.tabState(tabId).subagentLastSessionId)

        // The freed slot is taken over by another child.
        val second = PanelStateMachine.openSubagentView(back, "ses-2", newId)
        assertEquals(1, second.tabs.size)
        assertEquals("ses-2", second.tabState(tabId).subagentSessionId)

        // Reopening the first child takes the very tab back, not a new one.
        val again = PanelStateMachine.openSubagentView(second, "ses-1", newId)
        assertEquals(1, again.tabs.size)
        assertEquals(tabId, again.activeTabId)
        assertEquals("ses-1", again.tabState(tabId).subagentSessionId)
        assertEquals(PanelTitles.of(PanelTabType.SUBAGENTS), again.tabs.single().title)
    }

    @Test
    fun `a reverted tab is only reused within its owner session`() {
        val list = PanelStateMachine.openSubagentList(PanelState(), newId)
        val tabId = list.activeTabId!!
        val back = PanelStateMachine.backSubagentView(
            PanelStateMachine.openSubagentView(list, "ses-1", newId),
            tabId,
        )

        // A side chat opening the same child id gets its own tab.
        val side = PanelStateMachine.openSubagentView(back, "ses-1", newId, owner = "ses-side")
        assertEquals(2, side.tabs.size)
        assertEquals("ses-1", side.tabState(side.activeTabId!!).subagentSessionId)
        assertEquals("ses-side", side.tabState(side.activeTabId!!).subagentOwnerSessionId)

        // The main chat's reverted tab was not touched.
        assertNull(side.tabState(tabId).subagentSessionId)
    }

    @Test
    fun `closing a subagent detail tab activates the remaining tab`() {
        val list = PanelStateMachine.openSubagentList(PanelState(), newId)
        val detail = PanelStateMachine.openSubagentView(list, "ses-a", newId)
        val second = PanelStateMachine.openSubagentView(detail, "ses-b", newId)

        val closed = PanelStateMachine.closeTab(second, second.activeTabId!!)

        assertEquals(1, closed.tabs.size)
        assertEquals("ses-a", closed.tabState(closed.activeTabId!!).subagentSessionId)
    }

    @Test
    fun `back reverts the detail tab to the list in place`() {
        val detail = PanelStateMachine.openSubagentView(PanelState(), "ses-child", newId)
        val tabId = detail.activeTabId!!
        val renamed = PanelStateMachine.renameTab(detail, tabId, "Subagent1 每秒打日志10s")

        val back = PanelStateMachine.backSubagentView(renamed, tabId)

        assertEquals(1, back.tabs.size)
        assertEquals(tabId, back.activeTabId)
        assertNull(back.tabState(tabId).subagentSessionId)
        assertEquals(PanelTitles.of(PanelTabType.SUBAGENTS), back.tabs.single().title)

        val noop = PanelStateMachine.backSubagentView(back, tabId)
        assertEquals(back, noop)
    }

    @Test
    fun `subagent tabs are scoped to their owner session`() {
        val main = PanelStateMachine.openSubagentView(PanelState(), "ses-child", newId)
        val mainTabId = main.activeTabId!!

        val side = PanelStateMachine.openSubagentView(main, "ses-child", newId, owner = "ses-side")
        assertEquals(2, side.tabs.size)
        val sideTabId = side.activeTabId!!
        assertEquals("ses-side", side.tabState(sideTabId).subagentOwnerSessionId)

        // The side chat's list is its own tab; the main chat's tabs stay put.
        val sideList = PanelStateMachine.openSubagentList(side, newId, owner = "ses-side")
        assertEquals(3, sideList.tabs.size)
        assertEquals("ses-side", sideList.tabState(sideList.activeTabId!!).subagentOwnerSessionId)

        // Reopening the child inside its owner reuses that owner's tab, and a
        // main-chat open never flips a side-chat list tab in place.
        val again = PanelStateMachine.openSubagentView(sideList, "ses-child", newId, owner = "ses-side")
        assertEquals(3, again.tabs.size)
        assertEquals(sideTabId, again.activeTabId)
        assertEquals(mainTabId, again.tabs.first().id)
    }

    @Test
    fun `file link preview reuses one files tab and replaces its target`() {
        val first = PanelStateMachine.previewProjectFile(
            PanelState(),
            "C:\\project\\entry\\A.ets",
            newId,
            line = 10,
            limit = 3,
        )
        val firstTab = first.tabs.single()

        assertTrue(first.opened)
        assertEquals(PanelTabType.PROJECT_FILES, firstTab.type)
        assertEquals(firstTab.id, first.activeTabId)
        assertEquals("C:\\project\\entry\\A.ets", first.tabState(firstTab.id).previewPath)
        assertEquals(10, first.tabState(firstTab.id).previewLine)
        assertEquals(3, first.tabState(firstTab.id).previewLimit)

        val withBrowser = PanelStateMachine.openView(first, PanelTabType.BROWSER, newId)
        val second = PanelStateMachine.previewProjectFile(
            withBrowser,
            "C:\\project\\entry\\B.ets",
            newId,
            line = 2,
        )

        assertEquals(2, second.tabs.size)
        assertEquals(firstTab.id, second.activeTabId)
        assertEquals("C:\\project\\entry\\B.ets", second.tabState(firstTab.id).previewPath)
        assertEquals(2, second.tabState(firstTab.id).previewLine)
        assertNull(second.tabState(firstTab.id).previewLimit)
    }

    @Test
    fun `non link preview navigation clears stale line range`() {
        val linked = PanelStateMachine.previewProjectFile(
            PanelState(),
            "C:\\project\\entry\\A.ets",
            newId,
            line = 10,
            limit = 3,
        )
        val tabId = linked.activeTabId!!

        val replaced = PanelStateMachine.replacePreviewFile(linked, tabId, "C:\\project\\entry\\B.ets")
        assertEquals("C:\\project\\entry\\B.ets", replaced.tabState(tabId).previewPath)
        assertNull(replaced.tabState(tabId).previewLine)
        assertNull(replaced.tabState(tabId).previewLimit)

        val searched = PanelStateMachine.previewFile(replaced, tabId, "C:\\project\\entry\\C.ets")
        assertEquals("C:\\project\\entry\\C.ets", searched.tabState(tabId).previewPath)
        assertNull(searched.tabState(tabId).previewLine)
        assertNull(searched.tabState(tabId).previewLimit)

        val closed = PanelStateMachine.closeFilePreview(searched, tabId)
        assertNull(closed.tabState(tabId).previewPath)
        assertNull(closed.tabState(tabId).previewLine)
        assertNull(closed.tabState(tabId).previewLimit)
    }
}
