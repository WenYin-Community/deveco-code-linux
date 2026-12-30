package org.deveco.code.session.panel

import org.deveco.code.session.model.ToolFileLocation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Paths

/** Core tab lifecycle: open, restore, reuse, close, and in-tab navigation. */
internal class PanelStateMachineTest {
    private var counter = 0
    private val newId: () -> String = { "tab-${counter++}" }
    private val projectRoot: String = Paths.get("project").toAbsolutePath().normalize().toString()

    private fun projectPath(vararg parts: String): String = Paths.get(projectRoot, *parts).toString()

    @Test
    fun `conversation minimum width takes precedence over proportion when space allows`() {
        assertEquals(0.32f, PanelStateMachine.minimumConversationProportion(1000, 320))
        assertEquals(1f, PanelStateMachine.minimumConversationProportion(300, 320))
        assertEquals(0.8f, PanelStateMachine.minimumConversationProportion(400, 320))
        assertEquals(0.25f, PanelStateMachine.minimumConversationProportion(0, 320))
        assertEquals(0.5f, PanelStateMachine.resize(PanelState(), 0.25f, 640).proportion)
    }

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
        assertEquals("src/a.kt", routed.tabState(routed.activeTabId!!).selectedPath)
        assertEquals(PanelTabType.CHANGES, routed.tabs.last().type)
    }

    @Test
    fun `activating a side chat from a notification reveals the collapsed panel`() {
        val side = PanelStateMachine.openView(PanelState(), PanelTabType.SIDE_CHAT, newId)
        val sideTabId = side.tabs.single().id
        val withId = PanelStateMachine.updateTabState(side, sideTabId) { it.copy(sideChatSessionId = "ses-side") }
        val collapsed = withId.copy(opened = false)

        val bySession = PanelStateMachine.activateSideChatBySessionId(collapsed, "ses-side")
        assertTrue(bySession.opened)
        assertEquals(sideTabId, bySession.activeTabId)

        val byTab = PanelStateMachine.activateAndReveal(collapsed, sideTabId)
        assertTrue(byTab.opened)
        assertEquals(sideTabId, byTab.activeTabId)
        assertEquals(collapsed, PanelStateMachine.activateSideChatBySessionId(collapsed, "ses-missing"))
    }

    @Test
    fun `closing a side chat removes owned tabs and activates the original right neighbour`() {
        val side = PanelStateMachine.openView(PanelState(), PanelTabType.SIDE_CHAT, newId)
        val sideTabId = side.tabs.single().id
        val owned = PanelStateMachine.updateTabState(side, sideTabId) { it.copy(sideChatSessionId = "ses-side") }
        val withSideChanges = PanelStateMachine.openChangesView(owned, newId, owner = "ses-side")
        val sideChangesId = withSideChanges.activeTabId!!
        val withSideSubagents = PanelStateMachine.openSubagentList(withSideChanges, newId, owner = "ses-side")
        val sideSubagentsId = withSideSubagents.activeTabId!!
        val withTerminal = PanelStateMachine.openView(withSideSubagents, PanelTabType.TERMINAL, newId)
        val terminalId = withTerminal.activeTabId!!
        val withMain = PanelStateMachine.openChangesView(withTerminal, newId)
        val mainChangesId = withMain.activeTabId!!
        val withOtherSide = PanelStateMachine.openSubagentList(withMain, newId, owner = "ses-other")
        val otherSideTabId = withOtherSide.activeTabId!!
        val reordered = withOtherSide.copy(
            tabs = listOf(
                withOtherSide.tabs.first { it.id == sideChangesId },
                withOtherSide.tabs.first { it.id == sideTabId },
                withOtherSide.tabs.first { it.id == terminalId },
                withOtherSide.tabs.first { it.id == mainChangesId },
                withOtherSide.tabs.first { it.id == sideSubagentsId },
                withOtherSide.tabs.first { it.id == otherSideTabId },
            ),
        )

        val closed = PanelStateMachine.closeTab(
            PanelStateMachine.activate(reordered, sideChangesId),
            sideTabId,
        )

        assertEquals(listOf(terminalId, mainChangesId, otherSideTabId), closed.tabs.map { it.id })
        assertEquals(terminalId, closed.activeTabId)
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
    fun `closing an earlier terminal keeps remaining titles stable`() {
        val firstBlank = PanelStateMachine.newBlankTab(PanelState(), newId)
        val firstId = firstBlank.activeTabId!!
        val first = PanelStateMachine.openViewInTab(
            firstBlank,
            firstId,
            PanelTabType.TERMINAL,
            projectName = "demo",
        )
        val firstTitle = first.tabs.single().title

        val secondBlank = PanelStateMachine.newBlankTab(first, newId)
        val secondId = secondBlank.activeTabId!!
        val second = PanelStateMachine.openViewInTab(
            secondBlank,
            secondId,
            PanelTabType.TERMINAL,
            projectName = "demo",
        )
        val secondTitle = second.tabs.first { it.id == secondId }.title
        assertTrue(firstTitle != secondTitle)

        val afterClose = PanelStateMachine.closeTab(second, firstId)
        assertEquals(secondTitle, afterClose.tabs.single().title)

        val thirdBlank = PanelStateMachine.newBlankTab(afterClose, newId)
        val thirdId = thirdBlank.activeTabId!!
        val third = PanelStateMachine.openViewInTab(
            thirdBlank,
            thirdId,
            PanelTabType.TERMINAL,
            projectName = "demo",
        )
        val thirdTitle = third.tabs.first { it.id == thirdId }.title
        assertTrue(thirdTitle != firstTitle && thirdTitle != secondTitle)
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
    fun `file links reuse the project files tab without resetting its directory tree`() {
        val first = PanelStateMachine.openFileTab(PanelState(), projectPath("entry", "A.ets"), newId, line = 10)
        val firstTab = first.tabs.single()

        assertTrue(first.opened)
        assertEquals(PanelTabType.PROJECT_FILES, firstTab.type)
        assertNull(first.tabState(firstTab.id).projectTreeVisible)
        assertEquals(firstTab.id, first.activeTabId)
        assertEquals(projectPath("entry", "A.ets"), first.tabState(firstTab.id).previewPath)
        assertEquals(10, first.tabState(firstTab.id).previewLine)

        // A second file replaces the preview in the same files tab.
        val second = PanelStateMachine.openFileTab(first, projectPath("entry", "B.ets"), newId)
        assertEquals(1, second.tabs.size)
        assertEquals(firstTab.id, second.activeTabId)
        assertEquals(projectPath("entry", "B.ets"), second.tabState(firstTab.id).previewPath)

        // Clicking the first file again reuses its tab instead of stacking a
        // duplicate, and refreshes the line to jump to the new match.
        val again = PanelStateMachine.openFileTab(second, projectPath("entry", "A.ets"), newId, line = 42)
        assertEquals(1, again.tabs.size)
        assertEquals(firstTab.id, again.activeTabId)
        assertEquals(projectPath("entry", "A.ets"), again.tabState(firstTab.id).previewPath)
        assertEquals(42, again.tabState(firstTab.id).previewLine)
    }

    @Test
    fun `local html reports open in browser tabs while retaining their source`() {
        val source = projectPath("reports", "report.html")
        val url = localFileBrowserUrl(source)!!

        val state = PanelStateMachine.newLocalBrowserTab(PanelState(), source, url, newId)
        val tab = state.tabs.single()

        assertEquals(PanelTabType.BROWSER, tab.type)
        assertEquals("report.html", tab.title)
        assertEquals(url, state.tabState(tab.id).url)
        assertEquals(source, state.tabState(tab.id).previewPath)
        assertEquals(listOf(tab.id), state.browserHistory)

        val renamed = PanelStateMachine.renameTab(state, tab.id, "HTML report")
        assertEquals("HTML report", renamed.tabs.single().title)
    }

    @Test
    fun `reopening a file tab with unchanged line and limit still re-reads the preview`() {
        val opened = PanelStateMachine.openFileTab(PanelState(), projectPath("entry", "A.ets"), newId, line = 10)

        // Identical path, line and limit must not turn the click into a no-op:
        // the nonce change re-runs the preview's read effect.
        val again = PanelStateMachine.openFileTab(opened, projectPath("entry", "A.ets"), newId, line = 10)

        assertEquals(opened.tabs, again.tabs)
        assertEquals(opened.activeTabId, again.activeTabId)
        val tabId = again.activeTabId!!
        assertEquals(2, again.tabState(tabId).previewNonce)
        assertEquals(10, again.tabState(tabId).previewLine)

        val hidden = PanelStateMachine.updateTabState(again, tabId) {
            it.copy(projectTreeVisible = false)
        }
        val reopened = PanelStateMachine.openFileTab(hidden, projectPath("entry", "A.ets"), newId, line = 10)
        assertFalse(reopened.tabState(tabId).projectTreeVisible!!)
    }

    @Test
    fun `openFilePanelTab converts a read offset into the tab line`() {
        val state = openFilePanelTab(
            PanelState(),
            projectRoot,
            ToolFileLocation(path = "entry/A.ets", offset = 9, limit = 5),
            newId,
        )
        val tab = state.tabs.single()

        assertEquals(PanelTabType.PROJECT_FILES, tab.type)
        assertEquals(10, state.tabState(tab.id).previewLine)
        assertEquals(5, state.tabState(tab.id).previewLimit)

        // An explicit line wins over the offset: mutation cards carry both.
        val line = openFilePanelTab(
            PanelState(),
            projectRoot,
            ToolFileLocation(path = "entry/A.ets", line = 7, offset = 9),
            newId,
        )
        assertEquals(7, line.tabState(line.tabs.single().id).previewLine)
    }

    @Test
    fun `directory navigation reveals the project tree and repeats the reveal request`() {
        val first = PanelStateMachine.openProjectDirectory(PanelState(), projectPath("entry"), newId)
        val tab = first.tabs.single()
        val firstState = first.tabState(tab.id)

        assertEquals(PanelTabType.PROJECT_FILES, tab.type)
        assertEquals(true, firstState.projectTreeVisible)
        assertEquals(projectPath("entry"), firstState.projectTreeTargetPath)
        assertEquals(1, firstState.projectTreeTargetNonce)

        val hidden = PanelStateMachine.updateTabState(first, tab.id) { it.copy(projectTreeVisible = false) }
        val again = PanelStateMachine.openProjectDirectory(hidden, projectPath("entry", "src"), newId)
        assertEquals(1, again.tabs.size)
        assertEquals(true, again.tabState(tab.id).projectTreeVisible)
        assertEquals(projectPath("entry", "src"), again.tabState(tab.id).projectTreeTargetPath)
        assertEquals(2, again.tabState(tab.id).projectTreeTargetNonce)
    }

    @Test
    fun `openFilePanelTab reuses one tab across absolute path spellings`() {
        val base = Paths.get("").toAbsolutePath().normalize().toString()
        val canonical = Paths.get(base, "src", "A.kt")
        val spellings = listOf(
            canonical.toString(),
            canonical.toString().replace('\\', '/'),
            Paths.get(base, "src", ".", "..", "src", "A.kt").toString(),
            "src/A.kt",
        )

        var state = PanelState()
        for (spelling in spellings) {
            state = openFilePanelTab(state, base, ToolFileLocation(path = spelling), newId)
        }

        assertEquals(1, state.tabs.size)
        assertEquals(canonical.normalize().toString(), state.tabState(state.tabs.single().id).previewPath)
    }

    @Test
    fun `non link preview navigation clears stale line range`() {
        val tabId = newId()
        val linked = PanelState(
            opened = true,
            tabs = listOf(PanelTab(tabId, PanelTabType.ARTIFACTS, "A.ets")),
            activeTabId = tabId,
            tabStates = mapOf(
                tabId to PanelTabState(previewPath = projectPath("entry", "A.ets"), previewLine = 10, previewLimit = 3),
            ),
        )

        val replaced = PanelStateMachine.replacePreviewFile(linked, tabId, projectPath("entry", "B.ets"))
        assertEquals(projectPath("entry", "B.ets"), replaced.tabState(tabId).previewPath)
        assertNull(replaced.tabState(tabId).previewLine)
        assertNull(replaced.tabState(tabId).previewLimit)

        val searched = PanelStateMachine.previewFile(replaced, tabId, projectPath("entry", "C.ets"))
        assertEquals(projectPath("entry", "C.ets"), searched.tabState(tabId).previewPath)
        assertNull(searched.tabState(tabId).previewLine)
        assertNull(searched.tabState(tabId).previewLimit)

        val closed = PanelStateMachine.closeFilePreview(searched, tabId)
        assertNull(closed.tabState(tabId).previewPath)
        assertNull(closed.tabState(tabId).previewLine)
        assertNull(closed.tabState(tabId).previewLimit)
    }
}
