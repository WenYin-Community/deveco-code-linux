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
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import com.intellij.openapi.project.Project
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import org.deveco.code.session.SessionController
import org.deveco.code.session.model.ToolFileLocation
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.ui.SessionMarkdownTheme
import org.deveco.code.session.model.SubagentStore
import org.deveco.code.session.ui.SubagentPane
import org.deveco.code.util.runInEdt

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
    terminals: TerminalRuntimeRegistry,
    state: PanelState,
    onState: ((PanelState) -> PanelState) -> Unit,
    onOpenFile: (ToolFileLocation) -> Unit,
    onOpenUrl: (String) -> Unit,
    newId: () -> String,
    // Resolves the changes store a CHANGES tab reads: null = the main chat's
    // store, a side-chat session id = that side chat's own store.
    sideChatStore: (String) -> PanelDataStore?,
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
    LaunchedEffect(controller.sessionLoading) {
        store.artifacts.refreshIfActive()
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
            onClose = { id -> closeTab(id, project, controller, sideChats, terminals, state, onState) },
            onNewTab = { onState { PanelStateMachine.newBlankTab(it, newId) } },
            onToggleFullscreen = {
                onState { if (it.fullscreen) PanelStateMachine.exitFullscreen(it) else PanelStateMachine.enterFullscreen(it) }
            },
            onTogglePanel = { onState { PanelStateMachine.toggle(it, newId) } },
            onReorder = { from, to -> onState { PanelStateMachine.move(it, from, to) } },
            // A file tab's title is only the base name, so the hover tooltip
            // carries the resolved path — the one thing that tells same-name
            // files in different directories apart.
            tabTooltip = { tab ->
                if (tab.type == PanelTabType.FILE) {
                    state.tabState(tab.id).previewPath ?: tab.title
                } else {
                    tab.title
                }
            },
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
                        sideChatStore = sideChatStore,
                        hosts = hosts,
                        terminals = terminals,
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
    controller: SessionController,
    sideChats: SideChatControllers,
    terminals: TerminalRuntimeRegistry,
    state: PanelState,
    onState: ((PanelState) -> PanelState) -> Unit,
) {
    val tab = state.tabs.firstOrNull { it.id == tabId } ?: return
    if (tab.type == PanelTabType.TERMINAL) {
        terminals.closeTerminal(controller.sessionId, tabId)
        onState { PanelStateMachine.closeTab(it, tabId) }
        return
    }
    if (tab.type != PanelTabType.SIDE_CHAT) {
        onState { PanelStateMachine.closeTab(it, tabId) }
        return
    }
    val tabState = state.tabState(tabId)
    val sessionId = tabState.sideChatSessionId
    if (!SideChatCloseConfirmation.confirm(project)) return
    // Closing is local and immediate. Removing the tab also cancels an in-flight
    // fork and removes its CHANGES/SUBAGENTS tabs from every split editor.
    if (sessionId != null) sideChats.close(sessionId, cancel = false)
    removeSideChatTab(project, controller.sessionId, tabId, onState)
    if (sessionId != null) deleteSideChatBestEffort(project, sessionId)
}

/**
 * Removes the side-chat tab from every live editor bound to its owner. The
 * local update is also needed when this editor is not in the registry yet.
 */
private fun removeSideChatTab(
    project: Project,
    ownerSessionId: String,
    tabId: String,
    onState: ((PanelState) -> PanelState) -> Unit,
) {
    val editors = project.getService(org.deveco.code.session.editor.SessionEditorRegistry::class.java)
        ?.editors()
        ?.filter { it.boundSession == ownerSessionId }
        .orEmpty()
    editors.forEach { it.closePanelTab(tabId) }
    onState { PanelStateMachine.closeTab(it, tabId) }
}

/**
 * Backend and local-file deletion is best effort. The UI and runtime are already
 * gone, so a transport failure must not restore the tab, block, or notify the user.
 */
private fun deleteSideChatBestEffort(
    project: Project,
    sessionId: String,
) {
    val service = project.getService(org.deveco.code.acp.AcpClientService::class.java)
    ApplicationManager.getApplication().executeOnPooledThread {
        runCatching {
            org.deveco.code.session.SessionStorage.deleteLocalSession(project, sessionId)
        }.onFailure {
            log.warn("panel: failed to delete local side chat state for $sessionId", it)
        }
        runCatching { service.cancelSession(sessionId) }
        val deleteFailure = runCatching { service.deleteSession(sessionId) }.exceptionOrNull()
        if (deleteFailure == null || deleteFailure.isNotFound()) {
            return@executeOnPooledThread
        }
        if (project.isDisposed) {
            log.warn("panel: best-effort side chat backend delete failed for $sessionId", deleteFailure)
            return@executeOnPooledThread
        }
        runCatching {
            com.intellij.util.concurrency.AppExecutorUtil.getAppScheduledExecutorService().schedule(
                {
                    if (project.isDisposed) return@schedule
                    runCatching { service.deleteSession(sessionId) }.onFailure { retryFailure ->
                        if (!retryFailure.isNotFound()) {
                            log.warn("panel: best-effort side chat backend delete failed for $sessionId", retryFailure)
                        }
                    }
                },
                2,
                java.util.concurrent.TimeUnit.SECONDS,
            )
        }.onFailure {
            log.warn("panel: failed to schedule side chat backend delete retry for $sessionId", it)
        }
    }
}

private fun Throwable.isNotFound(): Boolean =
    generateSequence(this) { it.cause }.any {
        it is org.deveco.code.acp.HttpStatusException && it.statusCode == 404
    }

private val log = com.intellij.openapi.diagnostic.Logger.getInstance("org.deveco.code.session.panel.ExtensionPanel")

@Composable
private fun PanelTabContent(
    project: Project,
    controller: SessionController,
    store: PanelDataStore,
    sideChats: SideChatControllers,
    sideChatStore: (String) -> PanelDataStore?,
    hosts: PanelTabHosts,
    terminals: TerminalRuntimeRegistry,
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
                        onState {
                            PanelStateMachine.openViewInTab(
                                it,
                                tab.id,
                                type,
                                target,
                                projectName = project.name,
                            )
                        }
                    },
                    canOpenSideChat = controller.conversationThread.items()
                        .any { it is ConversationItem.User && !it.internalOnly },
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
            // A side-chat-owned tab reads that side chat's store, so the list
            // and per-turn cards describe the branch that made the changes.
            val ownerId = tabState.changesOwnerSessionId
            val sideStore = ownerId?.let(sideChatStore)
            if (ownerId != null && sideStore == null) {
                PanelEmptyState(
                    PanelTabType.CHANGES,
                    "panel.sidechat.changes.unavailable",
                    "panel.sidechat.changes.unavailable.hint",
                    "panel.sidechat.open.action",
                ) {
                    onState { PanelStateMachine.activateSideChatBySessionId(it, ownerId) }
                }
                return@PanelTabContent
            }
            val changesStore = sideStore ?: store
            DisposableEffect(changesStore) {
                changesStore.start()
                onDispose { }
            }
            ChangesView(project, changesStore, tab.id, tabState, onTabState)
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
                onOpenSource = { path ->
                    openPanelLocation(project, ToolFileLocation(path), onState, newId)
                },
            )
        }

        PanelTabType.TERMINAL -> if (mounted && visible) {
            TerminalView(
                project,
                terminals.terminal(controller.sessionId, tab.id),
                terminals,
                controller.sessionId,
                visible,
                tab.title,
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
                // Panel entries inside a side chat open sibling tabs owned by
                // this side chat: SUBAGENTS transcripts and CHANGES both read
                // the side chat's own session, never the main chat's.
                onOpenPanelView = { type, target ->
                    onState { routePanelView(it, type, target, newId, owner = tabState.sideChatSessionId) }
                },
                // File rows in a side chat open the panel's per-file tab like
                // the main chat, through the same shared path-resolving route.
                onOpenFileTab = { location ->
                    openPanelLocation(project, location, onState, newId)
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
                ArtifactsView(store.artifacts) { path ->
                    onState { PanelStateMachine.previewFile(it, tab.id, resolvePanelPreviewPath(project.basePath, path)) }
                }
            }
        }

        PanelTabType.FILE -> if (visible) {
            // Legacy per-file tabs keep their close as the only exit; file
            // links now open the shared project-files tab instead.
            val filePath = tabState.previewPath
            if (filePath != null) {
                PanelFilePreview(
                    project = project,
                    path = filePath,
                    onOpenInIde = { openPath ->
                        onOpenFile(
                            ToolFileLocation(
                                path = openPath,
                                line = tabState.previewLine,
                                column = tabState.previewColumn,
                            ),
                        )
                    },
                    onPreviewPath = {},
                    line = tabState.previewLine,
                    limit = tabState.previewLimit,
                    column = tabState.previewColumn,
                    revision = tabState.previewNonce,
                    showBack = false,
                )
            }
        }

        PanelTabType.SUBAGENTS -> if (visible) {
            // A side-chat-owned tab lazily obtains its owner's controller so a
            // restored or evicted side chat can reload without falling back to
            // the main chat. Its own attach token keeps that controller alive
            // only while this tab is visible.
            val sideChatOwnerId = tabState.subagentOwnerSessionId
            val paneController = if (sideChatOwnerId == null) {
                controller
            } else {
                val sideChatTab = state.tabs.firstOrNull { candidate ->
                    candidate.type == PanelTabType.SIDE_CHAT &&
                        state.tabState(candidate.id).sideChatSessionId == sideChatOwnerId
                }
                if (sideChatTab == null) {
                    LaunchedEffect(tab.id) {
                        onState { PanelStateMachine.closeTab(it, tab.id) }
                    }
                    return@PanelTabContent
                }
                if (sideChats.isDisposed) {
                    return@PanelTabContent
                }
                val attachToken = remember(tab.id, sideChatOwnerId) { Any() }
                val inherited = state.tabState(sideChatTab.id).sideChatInheritedMessages
                val acquired = remember(sideChatOwnerId, attachToken) {
                    sideChats.acquire(controller.sessionId, sideChatOwnerId, inherited, attachToken)
                }
                DisposableEffect(sideChatOwnerId, attachToken) {
                    onDispose { sideChats.detach(sideChatOwnerId, attachToken) }
                }
                acquired
            }
            // The panel host is its own Compose tree, so the session screen's
            // SessionMarkdownTheme never reaches it; the transcript reuses the
            // main-list markdown renderer, which reads LocalMarkdownTheme.
            SessionMarkdownTheme(project) {
                SubagentPane(
                    controller = paneController,
                    store = SubagentStore.getInstance(project),
                    childSessionId = tabState.subagentSessionId,
                    // Transcript file rows open per-file tabs like the main
                    // conversation, through the same shared path-resolving
                    // route; the IDE editor stays one hop away via the tab's
                    // open-in-IDE action.
                    onOpenFile = { location ->
                        openPanelLocation(project, location, onState, newId)
                    },
                    // Markdown links in the transcript (linkified file
                    // references and grep rows) route through the session link
                    // handler exactly like the main chat; without it the
                    // renderers' default no-op swallows the clicks.
                    onOpenUrl = onOpenUrl,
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

/**
 * Click-source routing into the panel: SUBAGENTS tabs carry a child-session
 * identity (null target = the list tab) plus the owner session they belong to.
 * CHANGES tabs carry an owner session (null = main chat); every other type
 * follows R5's one-tab-per-type rule.
 */
internal fun routePanelView(
    state: PanelState,
    type: PanelTabType,
    target: String?,
    newId: () -> String,
    owner: String? = null,
): PanelState = when {
    type == PanelTabType.CHANGES -> {
        val opened = PanelStateMachine.openChangesView(state, newId, owner)
        val tabId = opened.activeTabId
        if (target != null && tabId != null) {
            PanelStateMachine.updateTabState(opened, tabId) { it.copy(selectedPath = target) }
        } else {
            opened
        }
    }
    type != PanelTabType.SUBAGENTS -> PanelStateMachine.openView(state, type, newId)
    target != null -> PanelStateMachine.openSubagentView(state, target, newId, owner)
    else -> PanelStateMachine.openSubagentList(state, newId, owner)
}

/**
 * File-click routing shared by every entry surface (main chat, side chat,
 * subagent transcript, markdown file links): resolves the path against the
 * project so all entries agree on the shared project-files tab. A blank path
 * is a no-op.
 * Read cards carry a 0-based [ToolFileLocation.offset] instead of a line; it
 * enters the tab as the equivalent 1-based line so the preview positions on
 * the read range.
 */
internal fun openFilePanelTab(
    state: PanelState,
    basePath: String?,
    location: ToolFileLocation,
    newId: () -> String,
): PanelState {
    val path = location.path.takeIf { it.isNotBlank() }?.let { resolvePanelPreviewPath(basePath, it) } ?: return state
    return PanelStateMachine.openFileTab(
        state,
        path,
        newId,
        location.line ?: location.offset?.plus(1),
        location.limit,
        location.column,
    )
}

internal fun openPanelLocation(
    project: Project,
    location: ToolFileLocation,
    onState: ((PanelState) -> PanelState) -> Unit,
    newId: () -> String,
) {
    val path = location.path.trim()
    if (path.isEmpty()) return
    val resolved = resolvePanelPreviewPath(project.basePath, path)
    val fileSystem = LocalFileSystem.getInstance()
    val directory = fileSystem.findFileByPathIfCached(resolved.replace('\\', '/'))
    if (directory != null) {
        if (directory.isDirectory) {
            openProjectDirectory(project, directory, onState, newId)
        } else {
            onState { openFilePanelTab(it, project.basePath, location, newId) }
        }
        return
    }
    ApplicationManager.getApplication().executeOnPooledThread {
        if (java.io.File(resolved).isDirectory) {
            val rootPath = project.basePath?.replace('\\', '/')?.trimEnd('/') ?: return@executeOnPooledThread
            val virtualDirectory = resolveProjectDirectory(rootPath, resolved) ?: return@executeOnPooledThread
            project.runInEdt { openProjectDirectory(project, virtualDirectory, onState, newId) }
        } else {
            project.runInEdt {
                onState { openFilePanelTab(it, project.basePath, location, newId) }
            }
        }
    }
}

private fun openProjectDirectory(
    project: Project,
    directory: VirtualFile,
    onState: ((PanelState) -> PanelState) -> Unit,
    newId: () -> String,
) {
    val rootPath = project.basePath?.replace('\\', '/')?.trimEnd('/') ?: return
    val root = LocalFileSystem.getInstance().findFileByPathIfCached(rootPath) ?: return
    if (!com.intellij.openapi.vfs.VfsUtilCore.isAncestor(root, directory, false)) return
    onState { PanelStateMachine.openProjectDirectory(it, directory.path, newId) }
}

private fun resolveProjectDirectory(rootPath: String, path: String): VirtualFile? {
    val file = java.io.File(path)
    if (!file.isDirectory) return null
    // Resolve an existing directory without refreshing its subtree. Unlike the
    // cache-only lookup, this also works before the file watcher sees a new dir.
    val directory = VfsUtil.findFile(file.toPath(), false) ?: return null
    val root = LocalFileSystem.getInstance().findFileByPathIfCached(rootPath) ?: return null
    return directory.takeIf { it.isDirectory && com.intellij.openapi.vfs.VfsUtilCore.isAncestor(root, it, false) }
}
