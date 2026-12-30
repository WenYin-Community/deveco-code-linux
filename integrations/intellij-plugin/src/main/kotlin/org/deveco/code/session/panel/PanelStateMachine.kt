package org.deveco.code.session.panel

/**
 * Pure tab/open-close rules of the extension panel (§6 R1–R5, §7.5, §8).
 * Every function returns a new [PanelState]; nothing here touches Swing,
 * Compose or the backend, so the acceptance rules are unit-testable.
 */
internal object PanelStateMachine {

    /**
     * Button 4 / tab-strip collapse toggle (R4, Codex semantics): closing keeps
     * the tab set for R2; opening a never-opened session creates one blank tab
     * (R1); reopening restores what was there (R2).
     */
    fun toggle(state: PanelState, newId: () -> String): PanelState {
        // An "opened but empty" snapshot is not a usable panel. Treat the first
        // click as an open instead of collapsing an invisible state, otherwise
        // the click appears to do nothing until the user tries a second time.
        if (state.opened && state.tabs.isNotEmpty()) {
            return state.copy(opened = false, fullscreen = false)
        }
        return open(state, newId)
    }

    /**
     * R1/R2 for the toggle button only: a session that never opened the panel
     * gets exactly one blank tab, a collapsed one restores what it had.
     * View buttons and reference clicks must not go through here, otherwise
     * they would leave a stray blank tab behind (需求规则 1).
     */
    fun open(state: PanelState, newId: () -> String): PanelState {
        if (state.opened && state.tabs.isNotEmpty()) return state
        if (state.tabs.isNotEmpty()) return state.copy(opened = true)
        val tab = PanelTab(newId(), PanelTabType.BLANK, PanelTitles.of(PanelTabType.BLANK))
        return state.copy(opened = true, tabs = listOf(tab), activeTabId = tab.id)
    }

    /** R5: expand a collapsed panel while keeping its remembered tab set. */
    private fun reveal(state: PanelState): PanelState = if (state.opened) state else state.copy(opened = true)

    /**
     * R5: a view button activates an existing tab of that type, otherwise it
     * appends one. The panel opens first when collapsed.
     */
    fun openView(state: PanelState, type: PanelTabType, newId: () -> String): PanelState {
        val openedState = reveal(state)
        val existing = openedState.tabs.firstOrNull { it.type == type }
        if (existing != null) {
            val next = openedState.copy(activeTabId = existing.id)
            return if (type == PanelTabType.BROWSER) recordBrowserTab(next, existing.id) else next
        }
        val title = if (type == PanelTabType.TERMINAL) {
            nextTerminalTitle("", openedState.tabs)
        } else {
            PanelTitles.of(type)
        }
        val tab = PanelTab(newId(), type, title)
        val next = openedState.copy(tabs = openedState.tabs + tab, activeTabId = tab.id)
        return if (type == PanelTabType.BROWSER) recordBrowserTab(next, tab.id) else next
    }

    /**
     * Changes tabs are owner-scoped like subagent tabs: null owner is the main
     * chat's single tab (R5 reuse), a side-chat session id gets its own tab so
     * its ranges and per-turn cards read that side chat's store. Reopening for
     * the same owner activates the existing tab instead of stacking one.
     */
    fun openChangesView(state: PanelState, newId: () -> String, owner: String? = null): PanelState {
        val openedState = reveal(state)
        val existing = openedState.tabs.firstOrNull {
            it.type == PanelTabType.CHANGES && openedState.tabState(it.id).changesOwnerSessionId == owner
        }
        if (existing != null) return openedState.copy(activeTabId = existing.id)
        val tab = PanelTab(newId(), PanelTabType.CHANGES, PanelTitles.of(PanelTabType.CHANGES))
        return openedState.copy(
            tabs = openedState.tabs + tab,
            activeTabId = tab.id,
            tabStates = openedState.tabStates + (tab.id to PanelTabState(changesOwnerSessionId = owner)),
        )
    }

    /** File links use the project-files tab so its directory tree stays available. */
    fun openFileTab(
        state: PanelState,
        path: String,
        newId: () -> String,
        line: Int? = null,
        limit: Int? = null,
        column: Int? = null,
    ): PanelState {
        val opened = openView(state, PanelTabType.PROJECT_FILES, newId)
        val tabId = opened.activeTabId ?: return opened
        return updateTabState(opened, tabId) {
            it.copy(
                previewPath = path,
                previewLine = line,
                previewLimit = limit,
                previewColumn = column,
                previewNonce = it.previewNonce + 1,
            )
        }
    }

    fun openProjectDirectory(state: PanelState, path: String, newId: () -> String): PanelState {
        val opened = openView(state, PanelTabType.PROJECT_FILES, newId)
        val tabId = opened.activeTabId ?: return opened
        return updateTabState(opened, tabId) {
            it.copy(
                projectTreeVisible = true,
                projectTreeTargetPath = path,
                projectTreeTargetNonce = it.projectTreeTargetNonce + 1,
            )
        }
    }

    /**
     * Subagent views are identity-bearing tabs, an exception to R5 in the same
     * spirit as side-chat sessions: the list is the SUBAGENTS tab without a
     * child id, and every opened child transcript gets its own tab. The detail
     * view reports the child title through [renameTab] once mounted.
     * [owner] scopes the tab to the session whose subagents it shows (null =
     * the main chat), so a side chat never lands on the main chat's tabs.
     */
    fun openSubagentList(state: PanelState, newId: () -> String, owner: String? = null): PanelState {
        val openedState = reveal(state)
        val existing = openedState.tabs.firstOrNull {
            it.type == PanelTabType.SUBAGENTS &&
                openedState.tabState(it.id).subagentSessionId == null &&
                openedState.tabState(it.id).subagentOwnerSessionId == owner
        }
        if (existing != null) return openedState.copy(activeTabId = existing.id)
        val tab = PanelTab(newId(), PanelTabType.SUBAGENTS, PanelTitles.of(PanelTabType.SUBAGENTS))
        return openedState.copy(
            tabs = openedState.tabs + tab,
            activeTabId = tab.id,
            tabStates = openedState.tabStates + (tab.id to PanelTabState(subagentOwnerSessionId = owner)),
        )
    }

    /**
     * Activates this child's transcript tab, else appends one (see [openSubagentList]).
     * A tab whose last child this is (it was reverted to the list by Back) takes
     * the child back — even when another child took its slot in between, the
     * reopen reuses the very tab instead of stacking a second one. A list tab
     * of the same owner under the cursor is the home-slot fallback for a child
     * with no remembered tab, so back-then-reopen still round-trips.
     */
    fun openSubagentView(
        state: PanelState,
        childSessionId: String,
        newId: () -> String,
        owner: String? = null,
    ): PanelState {
        val openedState = reveal(state)
        val existing = openedState.tabs.firstOrNull {
            it.type == PanelTabType.SUBAGENTS &&
                openedState.tabState(it.id).subagentSessionId == childSessionId &&
                openedState.tabState(it.id).subagentOwnerSessionId == owner
        }
        if (existing != null) return openedState.copy(activeTabId = existing.id)
        val reverted = openedState.tabs.firstOrNull {
            it.type == PanelTabType.SUBAGENTS &&
                openedState.tabState(it.id).subagentLastSessionId == childSessionId &&
                openedState.tabState(it.id).subagentOwnerSessionId == owner
        }
        if (reverted != null) {
            val index = openedState.tabs.indexOfFirst { it.id == reverted.id }
            val tabs = openedState.tabs.toMutableList()
            tabs[index] = tabs[index].copy(title = PanelTitles.of(PanelTabType.SUBAGENTS))
            return openedState.copy(
                tabs = tabs,
                activeTabId = reverted.id,
                tabStates = openedState.tabStates +
                    (reverted.id to openedState.tabState(reverted.id).copy(subagentSessionId = childSessionId)),
            )
        }
        val activeId = openedState.activeTabId
        val activeIsList = activeId != null &&
            openedState.tabs.firstOrNull { it.id == activeId }?.type == PanelTabType.SUBAGENTS &&
            openedState.tabState(activeId).subagentSessionId == null &&
            openedState.tabState(activeId).subagentOwnerSessionId == owner
        if (activeIsList) {
            val index = openedState.tabs.indexOfFirst { it.id == activeId }
            val tabs = openedState.tabs.toMutableList()
            tabs[index] = tabs[index].copy(title = PanelTitles.of(PanelTabType.SUBAGENTS))
            return openedState.copy(
                tabs = tabs,
                tabStates = openedState.tabStates +
                    (activeId to openedState.tabState(activeId).copy(subagentSessionId = childSessionId)),
            )
        }
        val tab = PanelTab(newId(), PanelTabType.SUBAGENTS, PanelTitles.of(PanelTabType.SUBAGENTS))
        return openedState.copy(
            tabs = openedState.tabs + tab,
            activeTabId = tab.id,
            tabStates = openedState.tabStates +
                (tab.id to PanelTabState(subagentSessionId = childSessionId, subagentOwnerSessionId = owner)),
        )
    }

    /**
     * Back on a subagent detail tab reverts this very tab to the list in place:
     * identity cleared but remembered as the tab's last child (see
     * [openSubagentView]), title reset, activation untouched. A pre-existing
     * list tab may then coexist as a second "Subagent" tab; closing either one
     * is the user's call, like any other duplicate tab.
     */
    fun backSubagentView(state: PanelState, tabId: String): PanelState {
        val index = state.tabs.indexOfFirst { it.id == tabId }
        if (index < 0) return state
        if (state.tabs[index].type != PanelTabType.SUBAGENTS) return state
        val previous = state.tabState(tabId)
        if (previous.subagentSessionId == null) return state
        val tabs = state.tabs.toMutableList()
        tabs[index] = tabs[index].copy(title = PanelTitles.of(PanelTabType.SUBAGENTS))
        return state.copy(
            tabs = tabs,
            tabStates = state.tabStates + (
                tabId to previous.copy(
                    subagentSessionId = null,
                    subagentLastSessionId = previous.subagentSessionId,
                )
                ),
        )
    }

    /** `+` button: a blank tab, always new (§7.5). */
    fun newBlankTab(state: PanelState, newId: () -> String): PanelState {
        val tab = PanelTab(newId(), PanelTabType.BLANK, PanelTitles.of(PanelTabType.BLANK))
        return state.copy(opened = true, tabs = state.tabs + tab, activeTabId = tab.id)
    }

    /**
     * A link the page itself opened (`target=_blank`, `window.open`) becomes a
     * new browser tab in the panel instead of a popup window (v8.3). Appended
     * after the current tab and activated, like a browser's own new tab.
     */
    fun newBrowserTab(state: PanelState, url: String, newId: () -> String, afterTabId: String? = null): PanelState {
        val address = normalizeAddress(url) ?: return state
        val tab = PanelTab(newId(), PanelTabType.BROWSER, PanelTitles.of(PanelTabType.BROWSER))
        return appendBrowserTab(state, tab, PanelTabState(url = address), afterTabId)
    }

    /**
     * A model-linked local HTML report opens in a Browser tab but keeps its
     * source path in the existing preview field, so “view source” and restore
     * reuse the regular file-preview path without adding a second tab model.
     */
    fun newLocalBrowserTab(
        state: PanelState,
        path: String,
        url: String,
        newId: () -> String,
        afterTabId: String? = null,
    ): PanelState {
        val tab = PanelTab(newId(), PanelTabType.BROWSER, panelFileName(path))
        return appendBrowserTab(state, tab, PanelTabState(url = url, previewPath = path), afterTabId)
    }

    private fun appendBrowserTab(
        state: PanelState,
        tab: PanelTab,
        tabState: PanelTabState,
        afterTabId: String?,
    ): PanelState {
        val anchor = state.tabs.indexOfFirst { it.id == afterTabId }.takeIf { it >= 0 }
        val tabs = state.tabs.toMutableList()
        if (anchor != null) tabs.add(anchor + 1, tab) else tabs.add(tab)
        val next = state.copy(
            opened = true,
            tabs = tabs,
            activeTabId = tab.id,
            tabStates = state.tabStates + (tab.id to tabState),
        )
        return recordBrowserTab(next, tab.id)
    }

    /**
     * §8: a new-tab card turns the current tab into that view in place; the
     * tab id survives so its remembered scroll state does not leak into a
     * different view kind.
     */
    fun openViewInTab(
        state: PanelState,
        tabId: String,
        type: PanelTabType,
        target: String? = null,
        projectName: String = "",
    ): PanelState {
        val index = state.tabs.indexOfFirst { it.id == tabId }
        if (index < 0) return state
        val tabs = state.tabs.toMutableList()
        val url = if (type == PanelTabType.BROWSER) target?.let(::normalizeAddress) else null
        val title = if (type == PanelTabType.TERMINAL) {
            nextTerminalTitle(projectName, state.tabs.filterNot { it.id == tabId })
        } else {
            PanelTitles.of(type)
        }
        tabs[index] = tabs[index].copy(type = type, title = title)
        val next = state.copy(
            tabs = tabs,
            activeTabId = tabId,
            tabStates = state.tabStates - tabId + (tabId to PanelTabState(url = url)),
        )
        return if (type == PanelTabType.BROWSER) recordBrowserTab(next, tabId) else next
    }

    private fun nextTerminalTitle(projectName: String, tabs: List<PanelTab>): String {
        val terminal = PanelTitles.of(PanelTabType.TERMINAL)
        val base = projectName.ifBlank { terminal }
        val maxNumber = tabs.asSequence()
            .filter { it.type == PanelTabType.TERMINAL }
            .mapNotNull { tab ->
                tab.title.substringAfterLast(' ', missingDelimiterValue = "").toIntOrNull()
            }
            .maxOrNull() ?: 0
        return "$base · $terminal ${maxNumber + 1}"
    }

    /** Search turns into a file tab but remembers that Back must return to the search page. */
    fun previewFile(state: PanelState, tabId: String, path: String): PanelState {
        val index = state.tabs.indexOfFirst { it.id == tabId }
        if (index < 0) return state
        val previous = state.tabState(tabId)
        val source = previous.previewSource ?: state.tabs[index].type
        val tabs = state.tabs.toMutableList()
        tabs[index] = tabs[index].copy(title = panelFileName(path))
        val nextState = previous.copy(
            previewPath = path,
            previewLine = null,
            previewLimit = null,
            previewColumn = null,
            previewSource = source,
        )
        return state.copy(
            tabs = tabs,
            tabStates = state.tabStates + (tabId to nextState),
        )
    }

    fun closeFilePreview(state: PanelState, tabId: String): PanelState {
        val index = state.tabs.indexOfFirst { it.id == tabId }
        if (index < 0) return state
        val previous = state.tabState(tabId)
        val source = previous.previewSource ?: state.tabs[index].type
        val tabs = state.tabs.toMutableList()
        tabs[index] = tabs[index].copy(type = source, title = PanelTitles.of(source))
        val nextState = previous.copy(
            previewPath = null,
            previewLine = null,
            previewLimit = null,
            previewColumn = null,
            previewSource = null,
        )
        return state.copy(
            tabs = tabs,
            tabStates = state.tabStates + (tabId to nextState),
        )
    }

    /** File pickers replace the preview within the same tab, preserving its source and title. */
    fun replacePreviewFile(state: PanelState, tabId: String, path: String): PanelState {
        if (state.tabs.none { it.id == tabId }) return state
        val nextState = state.tabState(tabId).copy(
            previewPath = path,
            previewLine = null,
            previewLimit = null,
            previewColumn = null,
        )
        return state.copy(
            tabs = state.tabs.map { if (it.id == tabId) it.copy(title = panelFileName(path)) else it },
            tabStates = state.tabStates + (tabId to nextState),
        )
    }

    /** §7.5: closing the active tab activates its right neighbour, else the left one. */
    fun closeTab(state: PanelState, tabId: String): PanelState {
        val index = state.tabs.indexOfFirst { it.id == tabId }
        if (index < 0) return state
        val closed = state.tabs[index]
        val sideChatId = if (closed.type == PanelTabType.SIDE_CHAT) state.tabState(tabId).sideChatSessionId else null
        // Tabs derived from a side chat cannot outlive it: their controller/store
        // is gone with the side chat, so remove them in the same transition.
        val removedIds = if (sideChatId == null) {
            setOf(tabId)
        } else {
            state.tabs.filter { tab ->
                val tabState = state.tabState(tab.id)
                tab.id == tabId ||
                    tabState.changesOwnerSessionId == sideChatId ||
                    tabState.subagentOwnerSessionId == sideChatId
            }.map { it.id }.toSet()
        }
        val tabs = state.tabs.filterNot { it.id in removedIds }
        val states = state.tabStates.filterKeys { it !in removedIds }
        // Last tab out closes the panel and remembers it (§6).
        if (tabs.isEmpty()) {
            return state.copy(
                opened = false,
                fullscreen = false,
                tabs = tabs,
                activeTabId = null,
                tabStates = states,
                browserHistory = emptyList(),
                browserHistoryIndex = -1,
            )
        }
        val activeId = state.activeTabId
        val active = if (activeId != null && activeId in removedIds) {
            // Pick the original right neighbour: tabs removed before the closed
            // one shift the remaining list left by removedBefore positions.
            val removedBefore = state.tabs.take(index).count { it.id in removedIds }
            val adjustedIndex = (index - removedBefore).coerceAtLeast(0)
            tabs.getOrNull(adjustedIndex)?.id ?: tabs.last().id
        } else {
            activeId
        }
        val next = forgetBrowserTab(state.copy(tabs = tabs, activeTabId = active, tabStates = states), tabId)
        val activeTab = next.tabs.firstOrNull { it.id == next.activeTabId }
        return if (activeTab?.type == PanelTabType.BROWSER) recordBrowserTab(next, activeTab.id) else next
    }

    fun activate(state: PanelState, tabId: String): PanelState {
        val tab = state.tabs.firstOrNull { it.id == tabId } ?: return state
        val next = state.copy(activeTabId = tabId)
        return if (tab.type == PanelTabType.BROWSER) recordBrowserTab(next, tabId) else next
    }

    /** Activate [tabId] and expand a collapsed panel, e.g. for notification navigation. */
    fun activateAndReveal(state: PanelState, tabId: String): PanelState = activate(reveal(state), tabId)

    /** Activates the SIDE_CHAT tab that renders [sessionId], so its view reloads the runtime. */
    fun activateSideChatBySessionId(state: PanelState, sessionId: String): PanelState {
        val tab = state.tabs.firstOrNull { candidate ->
            candidate.type == PanelTabType.SIDE_CHAT &&
                state.tabState(candidate.id).sideChatSessionId == sessionId
        } ?: return state
        return activateAndReveal(state, tab.id)
    }

    /** True when Back on [tabId] can switch to the previous browser tab. */
    fun browserCanGoBack(state: PanelState, tabId: String): Boolean = state.activeTabId == tabId &&
        state.browserHistoryIndex > 0 &&
        state.browserHistory.getOrNull(state.browserHistoryIndex) == tabId

    /** True when Forward on [tabId] can switch to the next browser tab. */
    fun browserCanGoForward(state: PanelState, tabId: String): Boolean = state.activeTabId == tabId &&
        state.browserHistoryIndex >= 0 &&
        state.browserHistoryIndex < state.browserHistory.lastIndex &&
        state.browserHistory.getOrNull(state.browserHistoryIndex) == tabId

    /** Switch to the previous browser tab; page-level CEF history is handled by the caller. */
    fun browserBack(state: PanelState, tabId: String): PanelState {
        if (!browserCanGoBack(state, tabId)) return state
        val index = state.browserHistoryIndex - 1
        return state.copy(activeTabId = state.browserHistory[index], browserHistoryIndex = index)
    }

    /** Switch to the next browser tab; the tab stays open. */
    fun browserForward(state: PanelState, tabId: String): PanelState {
        if (!browserCanGoForward(state, tabId)) return state
        val index = state.browserHistoryIndex + 1
        return state.copy(activeTabId = state.browserHistory[index], browserHistoryIndex = index)
    }

    /** A view reports its own title (page title, shell name); identity stays [PanelTab.id]. */
    fun renameTab(state: PanelState, tabId: String, title: String): PanelState {
        val index = state.tabs.indexOfFirst { it.id == tabId }
        if (index < 0 || title.isBlank() || state.tabs[index].title == title) return state
        if (state.tabState(tabId).previewPath != null && state.tabs[index].type != PanelTabType.BROWSER) return state
        val tabs = state.tabs.toMutableList()
        tabs[index] = tabs[index].copy(title = title)
        return state.copy(tabs = tabs)
    }

    /** P1 drag reorder; the order lives in the session's state. */
    fun move(state: PanelState, from: Int, to: Int): PanelState {
        if (from !in state.tabs.indices || to !in state.tabs.indices || from == to) return state
        val tabs = state.tabs.toMutableList()
        tabs.add(to, tabs.removeAt(from))
        return state.copy(tabs = tabs)
    }

    fun updateTabState(state: PanelState, tabId: String, transform: (PanelTabState) -> PanelTabState): PanelState {
        if (state.tabs.none { it.id == tabId }) return state
        return state.copy(tabStates = state.tabStates + (tabId to transform(state.tabState(tabId))))
    }

    /**
     * Records a browser tab as the current history entry. Re-activating a tab
     * already in the stack moves the cursor instead of growing duplicates, so
     * manual tab clicks and popup-opened tabs share the same Back/Forward path.
     */
    private fun recordBrowserTab(state: PanelState, tabId: String): PanelState {
        if (state.tabs.firstOrNull { it.id == tabId }?.type != PanelTabType.BROWSER) return state
        val existing = state.browserHistory.indexOfLast { it == tabId }
        if (existing >= 0) {
            return state.copy(activeTabId = tabId, browserHistoryIndex = existing)
        }
        val current = state.browserHistoryIndex.coerceIn(-1, state.browserHistory.lastIndex)
        val history = state.browserHistory.take(current + 1) + tabId
        return state.copy(
            activeTabId = tabId,
            browserHistory = history,
            browserHistoryIndex = history.lastIndex,
        )
    }

    /** Closing a tab removes its history entry and keeps the cursor on a live neighbour. */
    private fun forgetBrowserTab(state: PanelState, tabId: String): PanelState {
        val removed = state.browserHistory.indexOfLast { it == tabId }
        if (removed < 0) return state
        val history = state.browserHistory.filterNot { it == tabId }
        val index = if (removed <
            state.browserHistoryIndex
        ) {
            state.browserHistoryIndex - 1
        } else {
            state.browserHistoryIndex
        }
        return state.copy(
            browserHistory = history,
            browserHistoryIndex = index.coerceIn(-1, history.lastIndex),
        )
    }

    /** §7.4: dragging is the only writer of the width, clamped to the configured range. */
    fun minimumConversationProportion(totalWidth: Int, minimumConversationWidth: Int): Float {
        val widthProportion = if (totalWidth > 0) minimumConversationWidth.toFloat() / totalWidth else 0f
        return maxOf(PanelMetrics.MIN_PROPORTION, widthProportion).coerceAtMost(1f)
    }

    fun resize(state: PanelState, proportion: Float, totalWidth: Int = 0): PanelState {
        val minimum = minimumConversationProportion(totalWidth, PanelMetrics.CONVERSATION_MIN_WIDTH_DP)
        return state.copy(proportion = proportion.coerceIn(minimum, maxOf(minimum, PanelMetrics.MAX_PROPORTION)))
    }

    fun enterFullscreen(state: PanelState): PanelState = if (state.opened) state.copy(fullscreen = true) else state

    fun exitFullscreen(state: PanelState): PanelState = state.copy(fullscreen = false)
}
