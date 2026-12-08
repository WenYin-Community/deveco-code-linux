package org.deveco.code.session.panel

import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import com.intellij.openapi.project.Project
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.SessionController
import org.deveco.code.session.model.ToolFileLocation
import org.deveco.code.session.ui.SessionMarkdownTheme
import org.deveco.code.session.model.SubagentStore
import org.deveco.code.session.ui.SubagentPane

internal fun mountedTabTypes(activeTab: PanelTab?): Set<PanelTabType> = when (activeTab?.type) {
    // The browser is a real CEF component now. Both it and the terminal mount a
    // heavyweight Swing widget, and only while their tab is active.
    PanelTabType.BROWSER -> setOf(PanelTabType.BROWSER)
    PanelTabType.TERMINAL -> setOf(PanelTabType.TERMINAL)
    else -> emptySet()
}

/** Platform resources outlive activation; only the visible composition is interactive. */
@Composable
internal fun ExtensionPanel(
    project: Project,
    controller: SessionController,
    store: PanelDataStore,
    sideChats: SideChatControllers,
    hosts: PanelTabHosts,
    state: PanelState,
    onState: ((PanelState) -> PanelState) -> Unit,
    onOpenFile: (ToolFileLocation) -> Unit,
    onOpenUrl: (String) -> Unit,
    newId: () -> String,
    // Whether an OS file drag is over the panel host; only the side-chat
    // composer consumes it (the drop entry rejects drags on other tabs).
    sideChatDragOver: Boolean = false,
    // Fired when a side chat session composes; the host re-claims the panel
    // subtree for its file-drop entry (see SessionFileEditor.sideChatDropRecover).
    onSideChatShown: () -> Unit = {},
) {
    val focus = FocusRequester()
    LaunchedEffect(state.fullscreen) {
        if (state.fullscreen) focus.requestFocus()
    }
    Column(
        Modifier.fillMaxSize().background(panelBackground).focusRequester(focus).focusGroup()
            .onPreviewKeyEvent { event ->
                if (state.fullscreen && event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                    onState(PanelStateMachine::exitFullscreen)
                    true
                } else {
                    false
                }
            },
    ) {
        PanelTabStrip(
            tabs = state.tabs,
            activeTabId = state.activeTab?.id,
            fullscreen = state.fullscreen,
            onActivate = { id -> onState { PanelStateMachine.activate(it, id) } },
            onClose = { id -> closeTab(id, project, sideChats, state, onState) },
            onNewTab = { onState { PanelStateMachine.newBlankTab(it, newId) } },
            onToggleFullscreen = {
                onState { if (it.fullscreen) PanelStateMachine.exitFullscreen(it) else PanelStateMachine.enterFullscreen(it) }
            },
            onTogglePanel = { onState { PanelStateMachine.toggle(it, newId) } },
            onReorder = { from, to -> onState { PanelStateMachine.move(it, from, to) } },
        )
        PanelDivider()
        Box(Modifier.fillMaxSize()) {
            state.tabs.forEach { tab ->
                key(tab.id, tab.type) {
                    PanelTabContent(
                        project = project,
                        controller = controller,
                        store = store,
                        sideChats = sideChats,
                        hosts = hosts,
                        tab = tab,
                        state = state,
                        visible = tab.id == state.activeTab?.id,
                        mounted = tab.type in mountedTabTypes(state.activeTab),
                        onState = onState,
                        onOpenFile = onOpenFile,
                        onOpenUrl = onOpenUrl,
                        newId = newId,
                        sideChatDragOver = sideChatDragOver,
                        onSideChatShown = onSideChatShown,
                    )
                }
            }
        }
    }
}

/**
 * Side-chat tabs are the one kind whose close deletes data (the branch
 * session), so they confirm first (§13.3); every other tab closes directly.
 */
private fun closeTab(
    tabId: String,
    project: Project,
    sideChats: SideChatControllers,
    state: PanelState,
    onState: ((PanelState) -> PanelState) -> Unit,
) {
    val tab = state.tabs.firstOrNull { it.id == tabId } ?: return
    if (tab.type != PanelTabType.SIDE_CHAT) {
        onState { PanelStateMachine.closeTab(it, tabId) }
        return
    }
    val sessionId = state.tabState(tabId).sideChatSessionId
    val confirmed = SideChatCloseConfirmation.confirm(project, sessionId) { id ->
        deleteSideChatSession(project, sideChats, id)
    }
    if (confirmed) onState { PanelStateMachine.closeTab(it, tabId) }
}

/** Runs on a pooled thread: cancel, server-side delete, local cache, controller. */
private fun deleteSideChatSession(project: Project, sideChats: SideChatControllers, sessionId: String) {
    val service = project.getService(org.deveco.code.acp.AcpClientService::class.java)
    runCatching { service.cancelSession(sessionId) }
    runCatching { service.deleteSession(sessionId) }
    org.deveco.code.session.SessionStorage.deleteLocalSession(project, sessionId)
    javax.swing.SwingUtilities.invokeLater { runCatching { sideChats.close(sessionId) } }
}

@Composable
private fun PanelTabContent(
    project: Project,
    controller: SessionController,
    store: PanelDataStore,
    sideChats: SideChatControllers,
    hosts: PanelTabHosts,
    tab: PanelTab,
    state: PanelState,
    visible: Boolean,
    mounted: Boolean,
    onState: ((PanelState) -> PanelState) -> Unit,
    onOpenFile: (ToolFileLocation) -> Unit,
    onOpenUrl: (String) -> Unit,
    newId: () -> String,
    sideChatDragOver: Boolean = false,
    onSideChatShown: () -> Unit = {},
) {
    val tabState = state.tabState(tab.id)
    val onTabState: ((PanelTabState) -> PanelTabState) -> Unit = { transform ->
        onState { PanelStateMachine.updateTabState(it, tab.id, transform) }
    }
    val onTitle: (String) -> Unit = { title ->
        onState { PanelStateMachine.renameTab(it, tab.id, title) }
    }
    when (tab.type) {
        PanelTabType.BLANK -> if (visible) {
            // A blank tab restored with a persisted preview keeps rendering it;
            // Back returns to the new-tab page. New tabs no longer pick files,
            // but old session state must still resolve (§8.1 / §8.5).
            val previewPath = tabState.previewPath
            if (previewPath != null) {
                PanelFilePreview(
                    project = project,
                    path = previewPath,
                    onBack = { onState { PanelStateMachine.closeFilePreview(it, tab.id) } },
                    onOpenInIde = { path -> onOpenFile(ToolFileLocation(path)) },
                    onPreviewPath = { nextPath ->
                        onState { PanelStateMachine.replacePreviewFile(it, tab.id, resolvePanelPreviewPath(project.basePath, nextPath)) }
                    },
                    allowProjectFileSelection = true,
                )
            } else {
                NewTabView(
                    onOpenView = { type, target ->
                        onState { PanelStateMachine.openViewInTab(it, tab.id, type, target) }
                    },
                    // The subagent card routes exactly like the chat header's
                    // entry button: activate this session's list tab or append
                    // one, instead of converting this blank tab in place, so
                    // the two entries never disagree on where the list lives.
                    onOpenSubagent = {
                        onState { routePanelView(it, PanelTabType.SUBAGENTS, null, newId) }
                    },
                )
            }
        }

        PanelTabType.CHANGES -> if (visible) {
            DisposableEffect(store) {
                store.start()
                onDispose { }
            }
            ChangesView(project, store, tab.id, tabState, onTabState)
        }

        // A hidden browser tab keeps its CEF browser alive but unmounted; only
        // the active tab owns the heavyweight OSR component.
        PanelTabType.BROWSER -> if (mounted && visible) {
            BrowserView(
                hosts.browser(tab.id),
                tabState,
                onTabState,
                onTitle,
                onNewTab = { url ->
                    onState { PanelStateMachine.newBrowserTab(it, url, newId, afterTabId = tab.id) }
                },
                historyBack = PanelStateMachine.browserCanGoBack(state, tab.id),
                historyForward = PanelStateMachine.browserCanGoForward(state, tab.id),
                onHistoryBack = { onState { PanelStateMachine.browserBack(it, tab.id) } },
                onHistoryForward = { onState { PanelStateMachine.browserForward(it, tab.id) } },
            )
        }

        PanelTabType.TERMINAL -> if (mounted && visible) {
            TerminalView(
                project,
                hosts.terminal(project, tab.id),
                visible,
                terminalTabTitle(project.name, state, tab.id),
                onTitle,
            )
        }

        PanelTabType.SIDE_CHAT -> if (visible) {
            // Compose effects run after the tab swap recomposition applied, so
            // the outgoing browser/terminal embeds are already out of the AWT
            // tree — the right moment for the host to re-claim the subtree.
            DisposableEffect(tab.id) {
                onSideChatShown()
                onDispose { }
            }
            SideChatView(
                project,
                controller,
                sideChats,
                tabState,
                onTabState,
                onOpenUrl,
                // Subagent entries inside a side chat open sibling panel tabs
                // owned by this side chat; without the owner the tab would
                // resolve against the main session's controller, and without
                // the callback the SessionScreen default no-op swallows them.
                onOpenPanelView = { type, target ->
                    onState { routePanelView(it, type, target, newId, owner = tabState.sideChatSessionId) }
                },
                dragOverHighlight = sideChatDragOver,
            )
        }

        PanelTabType.PROJECT_FILES -> if (visible) {
            // Clicked file on the left, tree on the right; the split lives in
            // tab state like the changes view so it survives tab switches.
            ProjectFilesTab(
                project = project,
                tabState = tabState,
                onTabState = onTabState,
                onOpenFile = onOpenFile,
            )
        }

        PanelTabType.ARTIFACTS -> if (visible) {
            if (tabState.previewPath != null) {
                PanelFilePreview(
                    project = project,
                    path = tabState.previewPath,
                    onBack = { onState { PanelStateMachine.closeFilePreview(it, tab.id) } },
                    onOpenInIde = { path -> onOpenFile(ToolFileLocation(path)) },
                    onPreviewPath = { nextPath ->
                        onState { PanelStateMachine.replacePreviewFile(it, tab.id, resolvePanelPreviewPath(project.basePath, nextPath)) }
                    },
                )
            } else {
                DisposableEffect(store) {
                    store.start()
                    onDispose { }
                }
                ArtifactsView(store) { path ->
                    onState { PanelStateMachine.previewFile(it, tab.id, resolvePanelPreviewPath(project.basePath, path)) }
                }
            }
        }

        PanelTabType.SUBAGENTS -> if (visible) {
            // The tab's owner picks the controller: a side-chat-owned tab reads
            // that side chat's session, never the main chat's.
            val paneController = sideChats.controller(tabState.subagentOwnerSessionId) ?: controller
            // The panel host is its own Compose tree, so the session screen's
            // SessionMarkdownTheme never reaches it; the transcript reuses the
            // main-list message renderer, which reads LocalMarkdownBlockRenderer.
            SessionMarkdownTheme(project) {
                SubagentPane(
                    controller = paneController,
                    store = SubagentStore.getInstance(project),
                    childSessionId = tabState.subagentSessionId,
                    onOpenFile = onOpenFile,
                    onNavigate = { child ->
                        onState {
                            routePanelView(
                                it,
                                PanelTabType.SUBAGENTS,
                                child,
                                newId,
                                owner = tabState.subagentOwnerSessionId,
                            )
                        }
                    },
                    onBack = { onState { PanelStateMachine.backSubagentView(it, tab.id) } },
                    onTitle = onTitle,
                )
            }
        }
    }
}

internal fun terminalTabTitle(projectName: String, state: PanelState, tabId: String): String {
    val terminal = MyMessageBundle.message("panel.tab.terminal")
    val base = projectName.ifBlank { terminal }
    val index = state.tabs
        .filter { it.type == PanelTabType.TERMINAL }
        .indexOfFirst { it.id == tabId }
        .coerceAtLeast(0) + 1
    return "$base · $terminal $index"
}

/**
 * Click-source routing into the panel: SUBAGENTS tabs carry a child-session
 * identity (null target = the list tab) plus the owner session they belong to,
 * every other type follows R5's one-tab-per-type rule.
 */
internal fun routePanelView(
    state: PanelState,
    type: PanelTabType,
    target: String?,
    newId: () -> String,
    owner: String? = null,
): PanelState = when {
    type != PanelTabType.SUBAGENTS -> PanelStateMachine.openView(state, type, newId)
    target != null -> PanelStateMachine.openSubagentView(state, target, newId, owner)
    else -> PanelStateMachine.openSubagentList(state, newId, owner)
}
