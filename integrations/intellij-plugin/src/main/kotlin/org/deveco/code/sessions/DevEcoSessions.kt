package org.deveco.code.sessions

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.SessionInfo
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.fileEditor.impl.FileEditorManagerImpl
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.AcpClientService
import org.deveco.code.action.DevEcoSessionActions
import org.deveco.code.action.PendingChatHandoff
import org.deveco.code.session.SESSION_REFRESH_TOPIC
import org.deveco.code.session.SessionControllerRegistry
import org.deveco.code.session.SessionRefreshListener
import org.deveco.code.session.SessionSortMode
import org.deveco.code.session.SessionStorage
import org.deveco.code.session.SessionTitlePolicy
import org.deveco.code.acp.AcpSessionUpdate
import org.deveco.code.session.panel.SideChatControllers
import org.deveco.code.session.panel.TerminalRuntimeRegistry
import org.deveco.code.session.editor.SessionEditorRegistry
import org.deveco.code.session.editor.SessionFileEditor
import org.deveco.code.session.editor.SessionTabPolicy
import org.deveco.code.session.editor.SessionVirtualFile
import org.deveco.code.session.editor.placeChatTabFirst
import org.deveco.code.session.editor.revealChatTab
import org.deveco.code.session.editor.windowOf
import org.deveco.code.session.model.FileReference
import org.deveco.code.sessions.ui.SidebarNav
import org.deveco.code.sessions.ui.SidebarNewConversation
import org.deveco.code.sessions.ui.SessionDisplayData
import org.deveco.code.sessions.ui.SessionItem
import org.deveco.code.sessions.ui.SessionListCallbacks
import org.deveco.code.sessions.ui.SessionsSection
import org.deveco.code.sessions.ui.SessionsUiState
import org.deveco.code.sessions.ui.isEmptyConversation
import org.deveco.code.sessions.ui.showRenameDialog
import org.deveco.code.util.errorMessage
import org.deveco.code.util.openProductSettings
import org.deveco.code.util.runInEdt
import java.util.concurrent.CopyOnWriteArrayList

@Composable
private fun rememberSelectedSessionId(project: Project, hostEditor: SessionFileEditor?): MutableState<String?> {
    val state = remember {
        mutableStateOf(
            // A detached window's session list must highlight the conversation its own
            // editor renders; the manager's selection can point at the main frame.
            hostEditor?.sessionFile?.sessionId ?: (
                FileEditorManager.getInstance(project).selectedFiles.firstOrNull {
                    it is SessionVirtualFile
                } as? SessionVirtualFile
                )?.sessionId,
        )
    }
    DisposableEffect(project) {
        val connection = project.messageBus.connect()
        connection.subscribe(
            FileEditorManagerListener.FILE_EDITOR_MANAGER,
            object : FileEditorManagerListener {
                override fun selectionChanged(event: FileEditorManagerEvent) {
                    val sid = (event.newFile as? SessionVirtualFile)?.sessionId
                    // Splitting the chat closes the cloned editor it created, which empties that
                    // group and nulls the current selection; the surviving editor still shows the
                    // conversation, so keep it selected instead of dropping the sidebar highlight.
                    // A real close detaches the closing editor first, so an attached editor is
                    // what tells the two apart.
                    if (event.newFile == null && SessionEditorRegistry.getInstance(project).hasAttachedEditor()) {
                        return
                    }
                    state.value = sid
                    if (sid != null) {
                        SessionStorage.setLastActiveSessionId(project, sid)
                        if (sid in SessionStorage.unreadIds(project)) {
                            SessionStorage.markRead(project, sid)
                            project.messageBus.syncPublisher(SESSION_REFRESH_TOPIC).onSessionsChanged()
                            val mgr = event.manager
                            val file = SessionEditorRegistry.getInstance(project).chatEditor()?.sessionFile
                            if (file != null && file.isValid && mgr is FileEditorManagerImpl) {
                                mgr.updateFilePresentation(file)
                            }
                        }
                    }
                }
            },
        )
        onDispose { connection.disconnect() }
    }
    return state
}

@Composable
private fun rememberSessionActivityTracking(
    project: Project,
    service: AcpClientService,
    onRunningChanged: () -> Unit,
    onSessionDone: (String) -> Unit,
    onSessionTitleChanged: (String, String) -> Unit,
    onAbnormalChanged: (String) -> Unit,
) {
    DisposableEffect(project) {
        val runningChanged: () -> Unit = { project.runInEdt { onRunningChanged() } }
        val sessionDone: (String) -> Unit = { id -> project.runInEdt { onSessionDone(id) } }
        val sessionTitleChanged: (String, String) -> Unit = { id, title ->
            project.runInEdt { onSessionTitleChanged(id, title) }
        }
        val abnormalChanged: (String) -> Unit = { id -> project.runInEdt { onAbnormalChanged(id) } }
        service.addOnRunningChanged(runningChanged)
        service.addOnSessionDone(sessionDone)
        service.addOnSessionTitleChanged(sessionTitleChanged)
        service.addOnAbnormalChanged(abnormalChanged)
        onDispose {
            service.removeOnRunningChanged(runningChanged)
            service.removeOnSessionDone(sessionDone)
            service.removeOnSessionTitleChanged(sessionTitleChanged)
            service.removeOnAbnormalChanged(abnormalChanged)
        }
    }
}

@Composable
private fun rememberRefreshTrigger(project: Project, onRefresh: () -> Unit) {
    DisposableEffect(project) {
        val bus = project.messageBus.connect()
        bus.subscribe(
            SESSION_REFRESH_TOPIC,
            SessionRefreshListener {
                project.runInEdt { onRefresh() }
            },
        )
        onDispose { bus.disconnect() }
    }
}

@Composable
private fun rememberSessionHandlers(
    actions: DevEcoSessionActions,
    onStateChange: ((SessionsUiState) -> SessionsUiState) -> Unit,
    onRefresh: () -> Unit,
) {
    // The action handlers live at project level (DevEcoSessionActions registers them in
    // init) so /new works while the tool window is hidden; the sidebar only lends them
    // its list state while composed, and unregisters only its own callbacks on dispose.
    DisposableEffect(actions) {
        actions.addUiHandlers(onStateChange, onRefresh)
        onDispose {
            actions.removeUiHandlers(onStateChange, onRefresh)
        }
    }
}

@Composable
@OptIn(UnstableApi::class)
fun DevEcoSessions(project: Project, hostEditor: SessionFileEditor? = null) {
    AuthenticatedDevEcoSessions(project, hostEditor)
}

@Composable
@OptIn(UnstableApi::class)
private fun AuthenticatedDevEcoSessions(project: Project, hostEditor: SessionFileEditor?) {
    val service = remember(project) { project.getService(AcpClientService::class.java) }
    val actions = remember(project) { DevEcoSessionActions.forProject(project) }
    var state by remember { mutableStateOf(SessionsUiState()) }
    var refreshKey by remember { mutableStateOf(0) }
    var selectedSessionId by rememberSelectedSessionId(project, hostEditor)
    var firstLoad by remember { mutableStateOf(true) }
    var pinnedSortMode by remember(project) { mutableStateOf(SessionStorage.pinnedSortMode(project)) }
    var pinnedOrder by remember(project) { mutableStateOf(SessionStorage.pinnedOrder(project)) }
    var recentSortMode by remember(project) { mutableStateOf(SessionStorage.recentSortMode(project)) }
    var recentOrder by remember(project) { mutableStateOf(SessionStorage.recentOrder(project)) }

    var runTick by remember { mutableStateOf(0) }
    val startedAtMap = remember(runTick, refreshKey) { service.runningSnapshot() }
    // Aggregate: a session stays running while it, a background subagent, or a
    // notice-triggered server-side turn works — its stop action (which the
    // backend cascades to the subagents) stays reachable the whole time.
    val runningIds: Set<String> = remember(runTick, refreshKey) {
        startedAtMap.keys + service.extraRunningIds()
    }
    // A rename is optimistic in the list until the server echoes the new title.
    // Keep unrelated session.updated touches from rolling it back in the meantime.
    val pendingRenames = remember { mutableSetOf<String>() }

    val panel = DevEcoTheme.panel
    val hoverColor = DevEcoTheme.hover
    val ops = actions.ops
    // A single chat tab is re-bound on every switch, so switching content does not fire
    // a FileEditorManager selection event; the ops reports the new session explicitly.
    // Each visible list owns its own listener so docked and detached lists can coexist.
    DisposableEffect(ops) {
        val listener: (String) -> Unit = { id -> selectedSessionId = id }
        ops.addOnSessionActivatedListener(listener)
        onDispose { ops.removeOnSessionActivatedListener(listener) }
    }
    val onStateChange: ((SessionsUiState) -> SessionsUiState) -> Unit = { f -> state = f(state) }
    val onRefresh: () -> Unit = { refreshKey++ }

    rememberSessionActivityTracking(
        project,
        service,
        onRunningChanged = {
            runTick++
        },
        onSessionDone = { sessionId ->
            runTick++
            onRefresh()
            if (sessionId == selectedSessionId) {
                SessionStorage.markRead(project, sessionId)
            } else {
                SessionStorage.markUnread(project, sessionId)
            }
        },
        onSessionTitleChanged = { sessionId, title ->
            val currentTitle = state.sessions.firstOrNull { it.info.sessionId.value == sessionId }?.info?.title
            if (!SessionTitlePolicy.isUntitled(title)) {
                if (sessionId in pendingRenames) {
                    if (title == SessionStorage.customTitle(project, sessionId)) {
                        pendingRenames.remove(sessionId)
                        SessionStorage.removeCustomTitle(project, sessionId)
                    }
                } else {
                    // The backend title replaces any older first-prompt/local title.
                    SessionStorage.removeCustomTitle(project, sessionId)
                    if (currentTitle != title) {
                        state = state.copy(
                            sessions = state.sessions.map { item ->
                                if (item.info.sessionId.value ==
                                    sessionId
                                ) {
                                    item.copy(info = item.info.copy(title = title))
                                } else {
                                    item
                                }
                            },
                        )
                    }
                }
            }
        },
        onAbnormalChanged = { _ ->
        },
    )
    rememberRefreshTrigger(project, onRefresh)
    rememberSessionHandlers(actions, onStateChange, onRefresh)

    LaunchedEffect(refreshKey) {
        ops.loadSessions(onStateChange)
        // On the first list load, reopen the session the user last interacted
        // with (DevEcoGenie restores lastActiveSessionId on connect).
        if (firstLoad) {
            firstLoad = false
            // A detached window's list must not re-open anything: its editor already
            // renders a conversation, and a second restore could re-bind it or open
            // a competing tab in the main frame.
            if (hostEditor == null) {
                val last = SessionStorage.lastActiveSessionId(project)
                if (last != null) {
                    project.runInEdt {
                        val item = state.sessions.firstOrNull { it.info.sessionId.value == last }
                        if (item != null) ops.openSession(last, item.info.title ?: last, focusEditor = false)
                    }
                }
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().background(panel)
            .pointerInput(Unit) { detectTapGestures(onTap = { selectedSessionId = null }) },
    ) {
        SessionsSection(
            state = state,
            selectedSessionId = selectedSessionId,
            newSessionIds = SessionStorage.newSessionIds(project),
            displayData = SessionDisplayData(
                runningIds = runningIds,
                newSessionIds = SessionStorage.newSessionIds(project),
                abnormalIds = SessionStorage.abnormalIds(project),
                unreadIds = SessionStorage.unreadIds(project),
            ),
            pinnedSortMode = pinnedSortMode,
            pinnedOrder = pinnedOrder,
            onPinnedSortModeChange = { mode, currentIds ->
                pinnedSortMode = mode
                SessionStorage.setPinnedSortMode(project, mode)
                if (mode == SessionSortMode.MANUAL && pinnedOrder.isEmpty()) {
                    pinnedOrder = currentIds
                    SessionStorage.setPinnedOrder(project, currentIds)
                }
            },
            onPinnedOrderChange = { ids ->
                pinnedOrder = ids
                SessionStorage.setPinnedOrder(project, ids)
            },
            recentSortMode = recentSortMode,
            recentOrder = recentOrder,
            onRecentSortModeChange = { mode, currentIds ->
                recentSortMode = mode
                SessionStorage.setRecentSortMode(project, mode)
                if (mode == SessionSortMode.MANUAL && recentOrder.isEmpty()) {
                    recentOrder = currentIds
                    SessionStorage.setRecentOrder(project, currentIds)
                }
            },
            onRecentOrderChange = { ids ->
                recentOrder = ids
                SessionStorage.setRecentOrder(project, ids)
            },
            fixedHeader = {
                SidebarNewConversation(
                    newConversationEnabled = !state.busy,
                    onNewConversation = { actions.newSession() },
                )
            },
            header = {
                SidebarNav(
                    onOpenTab = { tab ->
                        // Deferred (see openProductSettings): opening the settings
                        // dialog synchronously builds the whole configurable tree on
                        // the EDT, which must not happen inside the Compose click
                        // dispatch that invoked this handler.
                        project.openProductSettings(tab.settingsId)
                    },
                )
                org.deveco.code.migration.MigrationPromptBar(project)
            },
            callbacks = SessionListCallbacks(
                onOpen = { session ->
                    selectedSessionId = session.sessionId.value
                    ops.openSession(
                        session.sessionId.value,
                        session.title ?: session.sessionId.value,
                        focusEditor = false,
                        hostEditor = hostEditor,
                    )
                },
                onStop = { session ->
                    val id = session.sessionId.value
                    SessionStorage.markRead(project, id)
                    ops.stopSession(id)
                },
                onStopAndDelete = { session ->
                    SessionStorage.markRead(project, session.sessionId.value)
                    ops.deleteSession(
                        session.sessionId.value,
                        cancelFirst = true,
                        onStateChange = onStateChange,
                        onRefresh = onRefresh,
                    )
                },
                onDelete = { session ->
                    SessionStorage.markRead(project, session.sessionId.value)
                    // Empty conversations have no content to lose; delete them
                    // immediately. Named conversations get the same destructive
                    // confirmation as batch delete.
                    val confirmed = isEmptyConversation(session.title) || Messages.showDialog(
                        project,
                        MyMessageBundle.message("session.delete.confirm"),
                        MyMessageBundle.message("session.delete.title"),
                        arrayOf(
                            MyMessageBundle.message("session.menu.delete"),
                            MyMessageBundle.message("session.batch.cancel"),
                        ),
                        1,
                        Messages.getErrorIcon(),
                    ) == 0
                    if (confirmed) {
                        ops.deleteSession(
                            session.sessionId.value,
                            cancelFirst = false,
                            onStateChange = onStateChange,
                            onRefresh = onRefresh,
                        )
                    }
                },
                onArchive = { session ->
                    val id = session.sessionId.value
                    val sideChats = project.getService(SideChatControllers::class.java)
                    val runningSideChat = sideChats?.hasActiveTurnForOwner(id) == true
                    val confirmed = !runningSideChat || Messages.showYesNoDialog(
                        project,
                        MyMessageBundle.message("session.archive.sidechat.running.body"),
                        MyMessageBundle.message("session.archive.sidechat.running.title"),
                        Messages.getWarningIcon(),
                    ) == Messages.YES
                    if (confirmed) {
                        SessionStorage.markRead(project, id)
                        SessionStorage.markInteracted(project, id)
                        SessionStorage.archive(project, session)
                        if (id == actions.lastJumpSessionId) {
                            actions.lastJumpSessionId = null
                        }
                        // Close the chat tab only if it is the one rendering this session.
                        // The manager's closeFile resolves windows itself, including a
                        // floating editor container hosting the tab.
                        ops.closeChatTabsOf(id)
                        // Archived sessions leave the visible list; drop any cached controller
                        // so it is not re-attached with stale content later.
                        SessionControllerRegistry.getInstance(project).evict(id)
                        // Archive is not delete: cancel and release live side chats so they do
                        // not keep running headless, but keep their backend sessions for restore.
                        sideChats?.closeOwner(id)
                        // Archived conversations keep their terminal tabs for restore, but must
                        // not keep shells/PTYs alive or occupy the project terminal capacity.
                        TerminalRuntimeRegistry.getInstance(project).releaseSession(id)
                        state = state.copy(
                            sessions = state.sessions.filter { it.info.sessionId.value != id },
                            status = MyMessageBundle.message("toolwindow.deveco.status.connected", state.sessions.size - 1),
                        )
                        // Persist the archive on the server so it survives restarts and
                        // other clients; the optimistic local hide above covers the UI.
                        ApplicationManager.getApplication().executeOnPooledThread {
                            try {
                                service.archiveSession(id)
                            } catch (e: Exception) {
                                log.warn("Server-side archive failed for $id", e)
                            }
                        }
                    }
                },
                onTogglePinned = { session ->
                    val id = session.sessionId.value
                    SessionStorage.markRead(project, id)
                    val current = state.sessions.firstOrNull { it.info.sessionId.value == id }?.pinned ?: false
                    val nowPinned = !current
                    SessionStorage.togglePinned(project, session, pinned = nowPinned)
                    state = state.copy(
                        sessions = state.sessions.map { item ->
                            if (item.info.sessionId.value == id) item.copy(pinned = nowPinned) else item
                        },
                    )
                },
                onRename = { session ->
                    val id = session.sessionId.value
                    val previousTitle = session.title
                    showRenameDialog(project, session.title, java.awt.Color(hoverColor.toArgb())) { newName ->
                        pendingRenames.add(id)
                        SessionStorage.setCustomTitle(project, id, newName)
                        state = state.copy(
                            sessions = state.sessions.map { item ->
                                if (item.info.sessionId.value ==
                                    id
                                ) {
                                    item.copy(info = item.info.copy(title = newName))
                                } else {
                                    item
                                }
                            },
                        )
                        ApplicationManager.getApplication().executeOnPooledThread {
                            try {
                                service.renameSession(id, newName)
                                project.runInEdt { onRefresh() }
                            } catch (e: Exception) {
                                project.runInEdt {
                                    pendingRenames.remove(id)
                                    SessionStorage.removeCustomTitle(project, id)
                                    state = state.copy(
                                        sessions = state.sessions.map { item ->
                                            if (item.info.sessionId.value ==
                                                id
                                            ) {
                                                item.copy(info = item.info.copy(title = previousTitle))
                                            } else {
                                                item
                                            }
                                        },
                                    )
                                    onRefresh()
                                }
                                log.warn("Server-side rename failed for $id", e)
                            }
                        }
                    }
                },
                onBatchArchive = { infos ->
                    // Single-session archive is UI-gated to non-running, non-new
                    // sessions; batch archive keeps that contract by skipping both.
                    val newIds = SessionStorage.newSessionIds(project)
                    val archivable = infos.filter { it.sessionId.value !in runningIds && it.sessionId.value !in newIds }
                    val skipped = infos.size - archivable.size
                    if (archivable.isEmpty()) {
                        Messages.showInfoMessage(
                            project,
                            MyMessageBundle.message("session.batch.archive.noneArchivable"),
                            MyMessageBundle.message("session.menu.archive"),
                        )
                    } else {
                        val sideChats = project.getService(SideChatControllers::class.java)
                        val hasRunningSideChats = sideChats?.let { service ->
                            archivable.any { service.hasActiveTurnForOwner(it.sessionId.value) }
                        } == true
                        val confirmText = if (hasRunningSideChats) {
                            MyMessageBundle.message("session.batch.archive.confirm") + "\n\n" +
                                MyMessageBundle.message("session.batch.archive.sidechat.running")
                        } else {
                            MyMessageBundle.message("session.batch.archive.confirm")
                        }
                        // Design: cancel on the left, primary archive action on the right.
                        val confirmed = Messages.showDialog(
                            project,
                            confirmText,
                            MyMessageBundle.message("session.batch.archive.title", archivable.size),
                            arrayOf(
                                MyMessageBundle.message("session.batch.cancel"),
                                MyMessageBundle.message("session.menu.archive"),
                            ),
                            1,
                            if (hasRunningSideChats) Messages.getWarningIcon() else Messages.getInformationIcon(),
                        ) == 1
                        if (confirmed) {
                            val ids = archivable.map { it.sessionId.value }.toSet()
                            if (actions.lastJumpSessionId in ids) actions.lastJumpSessionId = null
                            state = state.copy(busy = true, error = null)
                            // Batch storage writes stay off the click thread: one read
                            // and one write per properties file for the whole selection.
                            ApplicationManager.getApplication().executeOnPooledThread {
                                SessionStorage.markReadBatch(project, ids)
                                SessionStorage.markInteractedBatch(project, ids)
                                SessionStorage.archiveBatch(project, archivable)
                                // Same optimistic contract as single-session archive: hide
                                // locally as soon as storage is durable, then let server
                                // persistence run fire-and-forget.
                                project.runInEdt {
                                    val mgr = FileEditorManager.getInstance(project)
                                    mgr.openFiles.filterIsInstance<SessionVirtualFile>()
                                        .filter { it.sessionId in ids }
                                        .forEach { mgr.closeFile(it) }
                                    val registry = SessionControllerRegistry.getInstance(project)
                                    ids.forEach { registry.evict(it) }
                                    ids.forEach { sideChats?.closeOwner(it) }
                                    val terminals = TerminalRuntimeRegistry.getInstance(project)
                                    ids.forEach { terminals.releaseSession(it) }
                                    val remaining = state.sessions.filter { it.info.sessionId.value !in ids }
                                    state = state.copy(
                                        sessions = remaining,
                                        status = MyMessageBundle.message(
                                            "toolwindow.deveco.status.connected",
                                            remaining.size,
                                        ),
                                        busy = false,
                                    )
                                    if (skipped > 0) {
                                        Messages.showInfoMessage(
                                            project,
                                            MyMessageBundle.message("session.batch.archive.skipped", skipped),
                                            MyMessageBundle.message("session.menu.archive"),
                                        )
                                    }
                                }
                                for (session in archivable) {
                                    try {
                                        service.archiveSession(session.sessionId.value)
                                    } catch (e: Exception) {
                                        log.warn("Server-side archive failed for ${session.sessionId.value}", e)
                                    }
                                }
                            }
                        }
                    }
                },
                onBatchDelete = { infos ->
                    // Design: destructive action on the left, primary cancel on the
                    // right so an accidental Enter does not delete conversations.
                    val confirmed = Messages.showDialog(
                        project,
                        MyMessageBundle.message("session.batch.delete.confirm"),
                        MyMessageBundle.message("session.batch.delete.title", infos.size),
                        arrayOf(
                            MyMessageBundle.message("session.menu.delete"),
                            MyMessageBundle.message("session.batch.cancel"),
                        ),
                        1,
                        Messages.getErrorIcon(),
                    ) == 0
                    if (confirmed) {
                        ops.deleteSessions(
                            infos.map { it.sessionId.value },
                            runningIds,
                            onStateChange = onStateChange,
                            onRefresh = onRefresh,
                        )
                    }
                },
            ),
            modifier = Modifier.weight(1f),
        )
    }
}

/**
 * The backend's generated title is authoritative. The in-memory title only
 * covers the window before a stale list response catches up, matching the
 * TUI's synced session store.
 */
internal fun resolveSessionTitle(backendTitle: String?, inMemoryTitle: String?): String? = when {
    !SessionTitlePolicy.isUntitled(backendTitle) -> backendTitle
    !inMemoryTitle.isNullOrBlank() -> inMemoryTitle
    else -> backendTitle
}

private val log = com.intellij.openapi.diagnostic.Logger.getInstance("DevEcoSessions")

internal class SessionOps(
    private val project: Project,
    private val service: AcpClientService,
    private val sessionActions: DevEcoSessionActions,
    private val workingDir: String,
) {
    // One chat tab per project: a session switch re-binds this tab instead of opening a
    // tab per session, so the tab keeps its position (and its placement) across switches.
    private var sessionFile: SessionVirtualFile? = null

    // Reports the conversation the chat tab now renders; the sidebar cannot rely on
    // FileEditorManager selection events because the tab itself never changes.
    private val sessionActivatedListeners = CopyOnWriteArrayList<(String) -> Unit>()

    fun addOnSessionActivatedListener(listener: (String) -> Unit) {
        sessionActivatedListeners.add(listener)
    }

    fun removeOnSessionActivatedListener(listener: (String) -> Unit) {
        sessionActivatedListeners.remove(listener)
    }

    fun openSession(id: String, title: String, focusEditor: Boolean = true, hostEditor: SessionFileEditor? = null) {
        val mgr = FileEditorManager.getInstance(project)
        // Callers that do not name a host (toolbar actions, the bridge) still target
        // the detached window while one is open: the main-frame list is hidden then,
        // and opening there would strand the detached chat.
        val host = hostEditor ?: SessionEditorRegistry.getInstance(project).detachedChatEditor()
        val normalized = if (SessionTitlePolicy.isUntitled(
                title,
            )
        ) {
            MyMessageBundle.message("session.new.title")
        } else {
            title
        }
        val registry = SessionEditorRegistry.getInstance(project)
        val live = registry.editors()
        val currentEditor = registry.chatEditor()
        // The registry is the only reliable "is the chat open" answer: the file editor
        // manager lists the editors of a single window, so a chat living in another split
        // or docked window looked closed and was reopened at the end of the tab bar.
        val file = SessionTabPolicy.pickChatFile(
            liveFile = currentEditor?.sessionFile,
            listedFiles = mgr.openFiles.filterIsInstance<SessionVirtualFile>(),
            rememberedFile = sessionFile,
        ) ?: SessionVirtualFile(id, normalized, project)
        sessionFile = file
        if (SessionTitlePolicy.isUntitled(file.getName())) file.updateTitle(normalized)
        if (SessionTabPolicy.requiresRebind(file.sessionId, id)) {
            // Re-binding the open tab is a switch, not a dismiss: cache the outgoing
            // controller so switching back reuses it instead of replaying the conversation.
            if (live.isNotEmpty()) {
                SessionControllerRegistry.getInstance(project).markSwitchCloses(listOf(file.sessionId))
            }
            live.forEach { it.switchTo(id) }
            file.sessionId = id
        }
        if (live.isEmpty()) {
            // Opening (or reopening) the chat always starts at the first tab of the
            // leftmost group; selecting it later keeps whatever position it has. A
            // session list inside a detached window reopens the chat in that window:
            // placing it in the main frame would empty the detached window, which
            // then auto-closes and takes the session list with it.
            placeChatTabFirst(project, file, focusEditor, host?.let { windowOf(project, it) })
        } else {
            val revealTarget = registry.attachedChatEditor() ?: currentEditor
            if (revealTarget != null) revealChatTab(project, file, revealTarget, focusEditor)
        }
        SessionStorage.setLastActiveSessionId(project, id)
        if (id in SessionStorage.unreadIds(project)) {
            SessionStorage.markRead(project, id)
            if (mgr is FileEditorManagerImpl) mgr.updateFilePresentation(file)
            project.messageBus.syncPublisher(SESSION_REFRESH_TOPIC).onSessionsChanged()
        }
        for (listener in sessionActivatedListeners) {
            try {
                listener(id)
            } catch (error: RuntimeException) {
                log.warn("Session activation listener failed", error)
            }
        }
    }

    /**
     * Jump to (reuse) an existing session: bind the chat tab to it and update the file
     * reference. If the tab is open, updates the live SessionController directly (fast
     * path, no IO). If the tab was closed, checks the ACP server and reopens it or
     * creates a new session.
     */
    fun jumpToSession(
        sessionId: String,
        fileRef: FileReference,
        onStateChange: ((SessionsUiState) -> SessionsUiState) -> Unit,
        onRefresh: () -> Unit,
    ) {
        val existingEditor = SessionEditorRegistry.getInstance(project).chatEditor()

        if (existingEditor != null) {
            // Fast path: the chat tab is open → bind it to this session and update the
            // live controller directly (no server round-trip, no IO).
            openSession(sessionId, MyMessageBundle.message("toolwindow.deveco.new.title"))
            existingEditor.controller.addFileReference(fileRef)
            sessionActions.lastJumpSessionId = sessionId
            return
        }

        // Slow path: tab is closed → check if session is still alive on the server
        ApplicationManager.getApplication().executeOnPooledThread {
            val alive = runCatching {
                service.isConnected() || service.connect()
                service.listSessions().any { it.sessionId.value == sessionId }
            }.getOrDefault(false)

            project.runInEdt {
                if (alive) {
                    // Reopen the tab; SessionFileEditor.init will consume the handoff
                    // and set lastJumpSessionId. Keyed to the session so only the editor
                    // that binds it can take it while the tab is still loading.
                    sessionActions.stageHandoff(sessionId, PendingChatHandoff(fileReference = fileRef))
                    openSession(sessionId, MyMessageBundle.message("toolwindow.deveco.new.title"))
                } else {
                    // Session was deleted → create a new one; its id does not exist yet, so
                    // the handoff addresses whichever session the creation produces, which
                    // rekeys it before the tab opens.
                    sessionActions.lastJumpSessionId = null
                    sessionActions.stageNextSessionHandoff(PendingChatHandoff(fileReference = fileRef))
                    createNewSession(onStateChange = onStateChange, onRefresh = onRefresh)
                }
            }
        }
    }

    fun markInteracted(sessionId: String) {
        SessionStorage.markInteracted(project, sessionId)
    }

    fun promptSent(
        sessionId: String,
        promptTitle: String?,
        onStateChange: ((SessionsUiState) -> SessionsUiState) -> Unit,
    ) {
        SessionStorage.markInteracted(project, sessionId)
        val title = promptTitle
            ?.takeIf { it.isNotBlank() }
            ?.let { SessionTitlePolicy.fromFirstPrompt(it) }
            ?.takeIf { !SessionTitlePolicy.isUntitled(it) }
        val now = java.time.LocalDateTime.now().toString()
        onStateChange { current ->
            val item = current.sessions.firstOrNull { it.info.sessionId.value == sessionId }
            val replaceTitle = title != null && (item == null || SessionTitlePolicy.isUntitled(item.info.title))
            if (replaceTitle) {
                service.setProvisionalSessionTitle(sessionId, title)
            } else if (title != null) {
                service.clearProvisionalSessionTitle(sessionId)
            }
            current.copy(
                sessions = current.sessions.map { sessionItem ->
                    if (sessionItem.info.sessionId.value != sessionId) return@map sessionItem
                    sessionItem.copy(
                        info = sessionItem.info.copy(
                            title = if (replaceTitle) title else sessionItem.info.title,
                            updatedAt = now,
                        ),
                    )
                },
            )
        }
    }

    /**
     * Closes every chat tab rendering [sessionId], wherever it lives: the manager's
     * openFiles/closeFile aggregate all splitters, including floating editor
     * containers, so a dragged-out tab closes in its own window.
     */
    fun closeChatTabsOf(sessionId: String) {
        val mgr = FileEditorManager.getInstance(project)
        mgr.openFiles.filterIsInstance<SessionVirtualFile>()
            .filter { it.sessionId == sessionId }
            .forEach { mgr.closeFile(it) }
    }

    fun stopSession(id: String) {
        ApplicationManager.getApplication().executeOnPooledThread { service.cancelSession(id) }
    }

    private fun reportFailure(
        key: String,
        e: Throwable,
        onStateChange: ((SessionsUiState) -> SessionsUiState) -> Unit,
    ) {
        val message = MyMessageBundle.message(key, errorMessage(e))
        onStateChange { it.copy(status = message, error = message, busy = false) }
    }

    fun deleteSession(
        sessionId: String,
        cancelFirst: Boolean,
        onStateChange: ((SessionsUiState) -> SessionsUiState) -> Unit,
        onRefresh: () -> Unit,
    ) {
        onStateChange {
            it.copy(status = MyMessageBundle.message("toolwindow.deveco.status.deleting"), busy = true, error = null)
        }
        if (sessionId == sessionActions.lastJumpSessionId) {
            sessionActions.lastJumpSessionId = null
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                if (cancelFirst) runCatching { service.cancelSession(sessionId) }
                service.deleteSession(sessionId)
                finalizeLocalDeletion(sessionId, onStateChange, onRefresh)
            } catch (e: Exception) {
                log.warn("deleteSession: server-side delete failed for $sessionId", e)
                if (e.message?.contains("404") == true) {
                    finalizeLocalDeletion(sessionId, onStateChange, onRefresh)
                } else {
                    project.runInEdt { reportFailure("toolwindow.deveco.status.delete.failed", e, onStateChange) }
                }
            }
        }
    }

    /**
     * Batch delete: server-side removal runs sequentially on a pooled thread
     * (404 counts as already-deleted, like the single-session flow), running
     * sessions are cancelled first, and local cleanup (storage purge, editor
     * tabs, controller eviction) plus the state update happen in one EDT pass
     * at the end. Failures are aggregated into a single status message.
     */
    fun deleteSessions(
        sessionIds: List<String>,
        runningIds: Set<String>,
        onStateChange: ((SessionsUiState) -> SessionsUiState) -> Unit,
        onRefresh: () -> Unit,
    ) {
        if (sessionIds.isEmpty()) return
        onStateChange {
            it.copy(status = MyMessageBundle.message("toolwindow.deveco.status.deleting"), busy = true, error = null)
        }
        if (sessionActions.lastJumpSessionId in sessionIds) {
            sessionActions.lastJumpSessionId = null
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            val deleted = mutableSetOf<String>()
            var failed = 0
            for (sessionId in sessionIds) {
                try {
                    if (sessionId in runningIds) runCatching { service.cancelSession(sessionId) }
                    service.deleteSession(sessionId)
                    SessionStorage.deleteLocalSession(project, sessionId)
                    deleted.add(sessionId)
                } catch (e: Exception) {
                    log.warn("deleteSessions: server-side delete failed for $sessionId", e)
                    if (e.message?.contains("404") == true) {
                        SessionStorage.deleteLocalSession(project, sessionId)
                        deleted.add(sessionId)
                    } else {
                        failed++
                    }
                }
            }
            SessionStorage.markReadBatch(project, deleted)
            project.runInEdt {
                val mgr = FileEditorManager.getInstance(project)
                mgr.openFiles.filterIsInstance<SessionVirtualFile>()
                    .filter { it.sessionId in deleted }
                    .forEach { mgr.closeFile(it) }
                val registry = SessionControllerRegistry.getInstance(project)
                deleted.forEach { registry.evict(it) }
                val sideChats = project.getService(SideChatControllers::class.java)
                deleted.forEach { sideChats?.closeOwner(it) }
                val terminals = TerminalRuntimeRegistry.getInstance(project)
                deleted.forEach { terminals.releaseSession(it) }
                onStateChange {
                    val remaining = it.sessions.filter { item -> item.info.sessionId.value !in deleted }
                    it.copy(
                        sessions = remaining,
                        status = if (failed > 0) {
                            MyMessageBundle.message("session.batch.delete.partialFailed", failed)
                        } else {
                            MyMessageBundle.message("toolwindow.deveco.status.connected", remaining.size)
                        },
                        error = if (failed >
                            0
                        ) {
                            MyMessageBundle.message("session.batch.delete.partialFailed", failed)
                        } else {
                            null
                        },
                        busy = false,
                    )
                }
                // A refresh rebuilds the state and drops the error, so keep the
                // partial-failure message visible until the next refresh.
                if (failed == 0) onRefresh()
            }
        }
    }

    private fun finalizeLocalDeletion(
        sessionId: String,
        onStateChange: ((SessionsUiState) -> SessionsUiState) -> Unit,
        onRefresh: () -> Unit,
    ) {
        SessionStorage.deleteLocalSession(project, sessionId)
        project.runInEdt {
            // Close the chat tab only if it is the one rendering the deleted session.
            closeChatTabsOf(sessionId)
            // Drop the cached controller so a deleted session is never re-attached.
            SessionControllerRegistry.getInstance(project).evict(sessionId)
            project.getService(SideChatControllers::class.java)?.closeOwner(sessionId)
            TerminalRuntimeRegistry.getInstance(project).releaseSession(sessionId)
            onStateChange {
                it.copy(
                    sessions = it.sessions.filter { item -> item.info.sessionId.value != sessionId },
                    busy = false,
                )
            }
            onRefresh()
        }
    }

    fun createNewSession(
        onStateChange: ((SessionsUiState) -> SessionsUiState) -> Unit,
        onRefresh: () -> Unit,
        hostEditor: SessionFileEditor? = null,
    ): Boolean {
        onStateChange {
            it.copy(status = MyMessageBundle.message("toolwindow.deveco.status.creating"), busy = true, error = null)
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            var beforeIds: Set<String> = emptySet()
            try {
                if (!service.isConnected() && !service.connect()) {
                    error(service.statusText())
                }
                // Backend IO, including reuse of an unsent session, must stay off the EDT.
                val listed = service.listSessions()
                beforeIds = listed.map { it.sessionId.value }.toSet()
                val existing = SessionStorage.newSessionIds(project).firstOrNull()
                if (existing != null && existing in beforeIds) {
                    project.runInEdt {
                        onStateChange { it.copy(busy = false, error = null) }
                        // Promote the next-session handoff to the reused session before
                        // the tab opens, so the constructed or re-bound editor consumes a
                        // keyed handoff instead of leaving the slot to a later editor.
                        sessionActions.rekeyNextSessionHandoff(existing)
                        openSession(
                            existing,
                            MyMessageBundle.message("toolwindow.deveco.new.title"),
                            focusEditor = false,
                            hostEditor = hostEditor,
                        )
                        onRefresh()
                    }
                    return@executeOnPooledThread
                }
                if (existing != null) SessionStorage.removeNewSession(project, existing)
                val id = service.newSession()
                SessionStorage.addNewSession(project, id)
                project.runInEdt {
                    val optimistic = SessionItem(
                        info = SessionInfo(
                            sessionId = SessionId(id),
                            cwd = workingDir,
                            title = MyMessageBundle.message("toolwindow.deveco.new.title"),
                            updatedAt = java.time.LocalDateTime.now().toString(),
                            additionalDirectories = emptyList(),
                            _meta = null,
                        ),
                        pinned = false,
                    )
                    onStateChange { current ->
                        current.copy(
                            sessions = listOf(optimistic) + current.sessions.filter { it.info.sessionId.value != id },
                            status = MyMessageBundle.message(
                                "toolwindow.deveco.status.connected",
                                current.sessions.size + 1,
                            ),
                            busy = false,
                            error = null,
                        )
                    }
                    sessionActions.rekeyNextSessionHandoff(id)
                    openSession(
                        id,
                        MyMessageBundle.message("toolwindow.deveco.new.title"),
                        focusEditor = false,
                        hostEditor = hostEditor,
                    )
                    onRefresh()
                }
            } catch (e: LinkageError) {
                log.warn("newSession: incompatible runtime", e)
                project.runInEdt { reportFailure("toolwindow.deveco.status.create.failed", e, onStateChange) }
            } catch (e: Exception) {
                log.warn("newSession: failed", e)
                val orphan = runCatching { service.listSessions() }.getOrDefault(emptyList())
                    .firstOrNull { it.sessionId.value !in beforeIds }
                if (orphan != null) {
                    SessionStorage.addNewSession(project, orphan.sessionId.value)
                    project.runInEdt {
                        onStateChange { it.copy(busy = false, error = null) }
                        sessionActions.rekeyNextSessionHandoff(orphan.sessionId.value)
                        openSession(
                            orphan.sessionId.value,
                            MyMessageBundle.message("toolwindow.deveco.new.title"),
                            focusEditor = false,
                            hostEditor = hostEditor,
                        )
                        onRefresh()
                    }
                } else {
                    project.runInEdt { reportFailure("toolwindow.deveco.status.create.failed", e, onStateChange) }
                }
            }
        }
        return false
    }

    suspend fun loadSessions(onStateChange: ((SessionsUiState) -> SessionsUiState) -> Unit) {
        onStateChange {
            it.copy(status = MyMessageBundle.message("toolwindow.deveco.status.loading"), busy = true, error = null)
        }
        try {
            val pinnedIds = SessionStorage.pinnedIds(project)
            val archivedIds = SessionStorage.archivedIds(project)
            val listed = withContext(Dispatchers.IO) {
                if (!service.isConnected() && !service.connect()) {
                    error(service.statusText())
                }
                service.listSessions()
            }
            val items = listed
                .filter { it.sessionId.value !in archivedIds }
                .map { SessionItem(it, pinned = it.sessionId.value in pinnedIds) }
            val liveIds = items.map { it.info.sessionId.value }.toSet()
            val interacted = SessionStorage.interactedIds(project)
            val toBackfill = items
                .filter {
                    it.info.sessionId.value !in interacted &&
                        !org.deveco.code.session.SessionTitlePolicy.isUntitled(it.info.title)
                }
                .map { it.info.sessionId.value }
                .toSet()
            SessionStorage.markInteractedBatch(project, toBackfill)
            SessionStorage.pruneInteractedIds(project, liveIds)
            SessionStorage.pruneAbnormalIds(project, liveIds)
            SessionStorage.pruneUnreadIds(project, liveIds)
            SessionStorage.rebuildNewSessionIds(project, liveIds)
            onStateChange { current ->
                val existingTitles = current.sessions
                    .filter { !it.info.title.isNullOrBlank() }
                    .associate { it.info.sessionId.value to it.info.title }
                val mergedItems = items.map { item ->
                    val backendTitle = item.info.title
                    val title = resolveSessionTitle(backendTitle, existingTitles[item.info.sessionId.value])
                    if (title == null || title == backendTitle) {
                        item
                    } else {
                        item.copy(info = item.info.copy(title = title))
                    }
                }
                val loadedIds = items.map { it.info.sessionId.value }.toSet()
                val preserved = current.sessions
                    .filter { it.info.sessionId.value !in loadedIds }
                val allItems = (preserved + mergedItems).distinctBy { it.info.sessionId.value }
                SessionsUiState(
                    sessions = allItems,
                    status = MyMessageBundle.message("toolwindow.deveco.status.connected", allItems.size),
                    busy = false,
                )
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: LinkageError) {
            log.warn("Session initialization is incompatible with the IDE runtime", e)
            reportFailure("toolwindow.deveco.status.load.failed", e, onStateChange)
        } catch (e: Exception) {
            reportFailure("toolwindow.deveco.status.load.failed", e, onStateChange)
        } finally {
            onStateChange { it.copy(busy = false) }
        }
    }
}
