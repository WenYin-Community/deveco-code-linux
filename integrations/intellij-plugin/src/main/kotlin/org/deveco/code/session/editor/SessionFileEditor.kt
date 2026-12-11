package org.deveco.code.session.editor

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.colors.EditorColorsListener
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.JBColor
import com.intellij.ui.OnePixelSplitter
import com.intellij.util.Alarm
import com.intellij.util.ui.JBUI
import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.AcpClientService
import org.deveco.code.action.DevEcoSessionActions
import org.deveco.code.action.PendingChatHandoff
import org.deveco.code.attention.AttentionNavigation
import org.deveco.code.platform.devEcoComposePanel
import org.deveco.code.session.SessionController
import org.deveco.code.session.SessionControllerRegistry
import org.deveco.code.session.SessionModelStore
import org.deveco.code.session.SessionViewStateStore
import org.deveco.code.session.model.SessionLinkTarget
import org.deveco.code.session.model.SessionViewState
import org.deveco.code.session.model.SessionViewportState
import org.deveco.code.session.model.ToolFileLocation
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.model.conversation.displayLocation
import org.deveco.code.session.model.conversation.displayPath
import org.deveco.code.session.model.parseSessionLink
import org.deveco.code.session.model.prompt.PromptDraft
import org.deveco.code.session.panel.ExtensionPanel
import org.deveco.code.session.panel.JcefBrowser
import org.deveco.code.session.panel.LocalPanelSwingHost
import org.deveco.code.session.panel.PanelDataStore
import org.deveco.code.session.panel.PanelFullscreen
import org.deveco.code.session.panel.PanelHeaderActions
import org.deveco.code.session.panel.PanelMetrics
import org.deveco.code.session.panel.PanelState
import org.deveco.code.session.panel.PanelStateMachine
import org.deveco.code.session.panel.PanelTabHosts
import org.deveco.code.session.panel.PanelTabType
import org.deveco.code.session.panel.SideChatControllers
import org.deveco.code.session.panel.resolvePanelPreviewPath
import org.deveco.code.session.panel.routePanelView
import org.deveco.code.session.ui.LocalOpenChatSession
import org.deveco.code.session.ui.SessionLinkOpener
import org.deveco.code.session.ui.SessionScreen
import org.deveco.code.session.ui.composer.ComposerDropHandle
import org.deveco.code.session.ui.composer.LocalMentionExternalItems
import org.deveco.code.session.ui.composer.LocalOpenMentionReference
import org.deveco.code.session.ui.composer.MentionKind
import org.deveco.code.session.ui.composer.detachComposerFileDrop
import org.deveco.code.session.ui.composer.installComposerFileDrop
import org.deveco.code.session.ui.composer.panelMentionItems
import org.deveco.code.session.ui.messages.LocalPreviewedFilePath
import org.deveco.code.sessions.DevEcoSessions
import org.deveco.code.util.fileNameFromPath
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.event.HierarchyEvent
import java.awt.event.HierarchyListener
import java.beans.PropertyChangeListener
import javax.swing.JComponent
import javax.swing.JPanel

class SessionFileEditor(private val project: Project, private val file: SessionVirtualFile) :
    UserDataHolderBase(),
    FileEditor {
    private val log = Logger.getInstance(SessionFileEditor::class.java)

    companion object {
        private const val DEFAULT_PREVIEW_PROPORTION = 0.62f
        private const val MIN_PREVIEW_PROPORTION = 0.2f
        private const val MAX_PREVIEW_PROPORTION = 0.85f
        private const val SPLIT_ANIM_FRAME_MS = 16
        private const val SPLIT_ANIM_DURATION_MS = 220
        private const val VIEW_STATE_DEBOUNCE_MS = 500
        private const val COMPOSE_PANEL_PREFERRED_WIDTH = 800
    }

    private val service = project.getService(AcpClientService::class.java)
    private val viewStateStore = project.getService(SessionViewStateStore::class.java)
    private val actions = project.getService(DevEcoSessionActions::class.java)
    private var disposed = false

    // Conversation this editor currently renders. The chat is a single tab, so a
    // session switch re-binds this editor instead of closing and reopening the tab.
    private var boundSessionId = file.sessionId

    /** The main conversation this editor renders; split view may hold several. */
    internal val boundSession: String get() = boundSessionId

    // The handoff this editor took over, before restoredViewState is read: its draft and
    // file reference are already merged into the view state, its prompt delivery and mode
    // mirror apply when the controller attaches.
    private var pendingHandoff: PendingChatHandoff? = null

    init {
        pendingHandoff = consumePending()
    }

    private var restoredViewState = viewStateStore.get(boundSessionId)

    // Live mirror of the saved viewport for Compose composition rebuilds. Tab
    // switches dispose the ComposePanel composition; a rebuilt SessionScreen
    // reads this provider instead of the stale restoredViewState snapshot that
    // was captured once at editor construction, so it resumes from the actual
    // pre-switch position and followTail instead of jumping back in time.
    // Only the four viewport fields (anchorMessageId, firstVisibleItemIndex,
    // firstVisibleItemOffset, followTail) are kept live; every other field
    // (draft, expandedThoughts, fileReferences, preview*) remains the
    // construction-time snapshot. The Compose side reads viewport fields only
    // — do not start reading draft & co. from here without making them live.
    // Plain @Volatile field, not snapshot state: the only reader is the remember {}
    // initializer of a freshly rebuilt composition, and a snapshot-backed write per
    // scrolled pixel would invalidate that composition's scope on every scroll step.
    @Volatile
    private var composeRestoredState: SessionViewState? = restoredViewState
    private val modelStore = SessionModelStore.getInstance(project)

    // Owned by the registry so it survives its tab closing mid-stream; reopening the tab
    // re-attaches to the same controller.
    internal var controller = SessionControllerRegistry.getInstance(project).acquire(boundSessionId) {
        createController(boundSessionId, restoredViewState)
    }
        private set

    /** The chat file this editor renders; the single tab re-binds it to other sessions. */
    internal val sessionFile: SessionVirtualFile get() = file

    @Volatile
    private var viewportState = SessionViewportState(
        restoredViewState?.anchorMessageId,
        restoredViewState?.firstVisibleItemIndex ?: 0,
        restoredViewState?.firstVisibleItemOffset ?: 0,
        restoredViewState?.followTail ?: true,
    )

    private val draftText = mutableStateOf("")

    // Mirrors whether an OS file drag is currently over this chat panel; the
    // composer reads it to show the drop affordance (see installComposerFileDrop).
    private val composerDropActive = mutableStateOf(false)
    private var composerDropHandle: ComposerDropHandle? = null

    // Same affordance state for the side-chat composer inside the panel host.
    private val sideChatDropActive = mutableStateOf(false)
    private var sideChatDropHandle: ComposerDropHandle? = null
    private var previewOpen = false
    private var previewProportion = restoredViewState?.previewProportion ?: DEFAULT_PREVIEW_PROPORTION
    private var splitAnimation: javax.swing.Timer? = null
    private var animatingSplit = false
    private val viewStateAlarm = Alarm(Alarm.ThreadToUse.SWING_THREAD, project)

    // Extension panel (§7): live mirror of the session's PanelState. Every
    // mutation goes through the pure state machine and is written back to the
    // per-session view state atomically, so a session switch restores it.
    private val panelState = mutableStateOf(restoredViewState?.panel ?: PanelState())

    // Keeps the outgoing panel mounted while its width animates to zero. The
    // persisted panelState flips immediately; the visual state follows only
    // when the close animation finishes.
    private val panelRenderState = mutableStateOf(panelState.value)
    private val panelFullscreen = PanelFullscreen(project)

    // Side-chat controllers are project-owned so a main-session switch only
    // detaches them; an in-flight turn keeps running until its tab is closed.
    private val sideChats = SideChatControllers.getInstance(project)
    private val panelHosts = mutableStateOf(newPanelHosts())

    // Created eagerly (not during composition) so no listener registration or
    // HTTP read happens on a Compose render pass. Its lifetime is the bound
    // session: a switch or a collapse disposes it. Null while the panel is
    // collapsed, so a closed panel keeps no listeners at all (§15.3).
    private var panelStore: PanelDataStore? = null

    // Session the Compose content is keyed by: changing it disposes the old screen and
    // rebuilds SessionScreen (and all its remembered state) for the new controller.
    private val currentSession = mutableStateOf(boundSessionId)

    // Bumped when an older editor's live viewport is handed over after this panel may have
    // composed already; the key change rebuilds the screen from the copied state instead of
    // keeping the stale snapshot the first composition remembered.
    private val contentGeneration = mutableStateOf(0)

    private fun editorBg(): java.awt.Color =
        com.intellij.openapi.editor.colors.EditorColorsManager.getInstance().globalScheme.defaultBackground

    private fun newPanelId(): String = "tab-" + java.util.UUID.randomUUID().toString()

    private fun newPanelHosts(): PanelTabHosts = PanelTabHosts().also { Disposer.register(this, it) }

    /** One store per bound session; the editor's disposal owns it (§15.3). */
    private fun ensurePanelStore(): PanelDataStore =
        panelStore ?: PanelDataStore(project, service, controller, boundSessionId)
            .also { Disposer.register(this, it) }
            .also { panelStore = it }
            .also { it.primeTurnTracking() }

    private fun releasePanelStore() {
        panelStore?.let { Disposer.dispose(it) }
        panelStore = null
    }

    /** The panel is on screen: it, not the single preview, owns the split. */
    private fun panelVisible(state: PanelState = panelState.value): Boolean = state.opened && state.tabs.isNotEmpty()

    /**
     * A side chat lives as long as its tab within the bound session (§13.3):
     * switching tabs or collapsing the panel keeps its turn running. Closing
     * the tab or switching the main session releases its controller.
     */
    private fun releaseClosedSideChats(previous: PanelState, next: PanelState) {
        val surviving = next.tabs.filter { it.type == PanelTabType.SIDE_CHAT }
            .mapNotNull { next.tabState(it.id).sideChatSessionId }
            .toSet()
        previous.tabs.filter { it.type == PanelTabType.SIDE_CHAT }
            .mapNotNull { previous.tabState(it.id).sideChatSessionId }
            .filterNot { it in surviving }
            .forEach { sideChats.close(it) }
    }

    /**
     * Single writer of panel state: applies a pure transition, mirrors it for
     * Compose, persists it per session, and reconciles the splitter/fullscreen
     * layout with the new state.
     */
    private fun updatePanel(transform: (PanelState) -> PanelState) {
        val previous = panelState.value
        val next = transform(previous)
        if (next == previous) return
        val sessionId = boundSessionId
        val hosts = panelHosts.value
        releaseClosedSideChats(previous, next)
        hosts.retain(next.tabs)
        panelState.value = next
        viewStateStore.update(sessionId) { existing ->
            (existing ?: SessionViewState.initial()).copy(panel = next)
        }
        applyPanelLayout(previous, next)
    }

    private fun applyPanelLayout(previous: PanelState, next: PanelState, animate: Boolean = true) {
        if (next.fullscreen != previous.fullscreen) {
            if (next.fullscreen) panelFullscreen.enter() else panelFullscreen.exit()
        }
        val visible = panelVisible(next)
        val wasVisible = panelVisible(previous)
        // Opening the panel takes the second component back from the single
        // preview (§14); the preview's editor is released, not just hidden.
        if (visible) {
            if (previewOpen || editorPreview.location != null) {
                previewOpen = false
                editorPreview.close()
            }
            showSecondComponent(panelContainer)
        }
        val target = when {
            !visible -> PanelMetrics.COLLAPSED_PROPORTION
            next.fullscreen -> PanelMetrics.FULLSCREEN_PROPORTION
            else -> next.proportion
        }
        // Restoring a session can pass an already-open panel to this method, so
        // visibility must follow the resulting layout instead of only open/close
        // transitions. showSecondComponent() can also re-show the splitter divider.
        setPreviewSplitterVisible(visible)
        // The store must exist before the host composes the panel body. It stays
        // alive while collapsed (turn cards need the same diff source); only the
        // live panel listeners are suspended.
        if (visible) ensurePanelStore().setPanelVisible(true)
        // Width only moves on open/close/fullscreen, never on tab switches, so
        // switching tabs cannot make the panel jump (§7.4).
        val widthMayMove = visible != wasVisible || next.fullscreen != previous.fullscreen
        val closing = wasVisible && !visible
        val keepRenderedForAnimation =
            animate && closing && next.tabs.isNotEmpty() && target != splitter.proportion
        // A minimum width applied before an opening animation makes the panel
        // jump straight to that width while the splitter proportion is still
        // near its collapsed value. Keep it unconstrained for the duration of
        // the resize and restore the user-facing minimum once it settles.
        val animatingWidth = animate && widthMayMove && target != splitter.proportion
        setPanelMinimumWidth(if (animatingWidth || animatingSplit) false else visible)
        if (!keepRenderedForAnimation) panelRenderState.value = next
        if (target != splitter.proportion && (widthMayMove || !visible)) {
            if (animatingWidth && (visible || keepRenderedForAnimation)) {
                animateSplitTo(target) {
                    if (keepRenderedForAnimation) panelRenderState.value = next
                    if (visible) setPanelMinimumWidth(true)
                }
            } else {
                snapSplitTo(target)
            }
        }
        if (!visible) {
            panelStore?.setPanelVisible(false)
        }
    }

    /** Restoring a session is not a user drag: set the width without animating. */
    private fun snapSplitTo(target: Float) {
        splitAnimation?.stop()
        // A restore must not feed the outgoing session's panel state back into
        // resize handling. The proportion listener treats !animatingSplit as a
        // user drag and would otherwise persist 0.999 into that panel.
        animatingSplit = true
        try {
            splitter.proportion = target
        } finally {
            animatingSplit = false
        }
    }

    private val previewedFilePath = mutableStateOf<String?>(null)
    private val composePanel = devEcoComposePanel {
        key(currentSession.value, contentGeneration.value) {
            val store = ensurePanelStore()
            CompositionLocalProvider(
                LocalPreviewedFilePath provides previewedFilePath.value,
                LocalOpenChatSession provides { sessionId, title ->
                    AttentionNavigation.open(project, sessionId, title.ifBlank { null })
                },
                LocalOpenMentionReference provides { kind, reference, title ->
                    when (kind) {
                        MentionKind.TASK -> {
                            if (reference.isNotBlank()) {
                                AttentionNavigation.open(project, reference, title.ifBlank { null })
                            }
                        }

                        MentionKind.WEB -> if (reference.isNotBlank()) openWebReference(reference)

                        MentionKind.TERMINAL -> updatePanel { state ->
                            val tab = state.tabs.firstOrNull {
                                it.type == PanelTabType.TERMINAL &&
                                    (it.id == reference || (reference.isBlank() && it.title == title))
                            }
                            if (tab != null) {
                                state.copy(opened = true, activeTabId = tab.id)
                            } else {
                                PanelStateMachine.openView(state, PanelTabType.TERMINAL, ::newPanelId)
                            }
                        }

                        MentionKind.SUBAGENT -> updatePanel { state ->
                            val target = reference.ifBlank {
                                state.tabs
                                    .firstOrNull {
                                        it.type == PanelTabType.SUBAGENTS &&
                                            it.title == title &&
                                            state.tabState(it.id).subagentSessionId != null
                                    }
                                    ?.let { state.tabState(it.id).subagentSessionId }
                                    .orEmpty()
                            }
                            routePanelView(state, PanelTabType.SUBAGENTS, target.ifBlank { null }, ::newPanelId)
                        }

                        else -> Unit
                    }
                },
                LocalMentionExternalItems provides {
                    panelMentionItems(panelState.value, panelHosts.value, project.basePath)
                },
            ) {
                Column(Modifier.fillMaxSize()) {
                    PanelHeaderActions(
                        state = panelState.value,
                        onOpenChanges = {
                            updatePanel { PanelStateMachine.openChangesView(it, ::newPanelId) }
                        },
                        onOpenSubagents = {
                            updatePanel { PanelStateMachine.openSubagentList(it, ::newPanelId) }
                        },
                        onTogglePanel = { updatePanel { PanelStateMachine.toggle(it, ::newPanelId) } },
                    )
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        SessionScreen(
                            project = project,
                            controller = controller,
                            restoredStateProvider = { composeRestoredState },
                            currentDraft = draftText.value,
                            onOpenFile = ::openFilePreview,
                            onViewportChanged = { viewport ->
                                viewportState = viewport
                                composeRestoredState = (composeRestoredState ?: SessionViewState.initial()).copy(
                                    anchorMessageId = viewport.anchorMessageId,
                                    firstVisibleItemIndex = viewport.firstVisibleItemIndex,
                                    firstVisibleItemOffset = viewport.firstVisibleItemOffset,
                                    followTail = viewport.followTail,
                                )
                                scheduleViewStatePersist()
                            },
                            onDraftChanged = { newText ->
                                draftText.value = newText
                                controller.chatSession.draft.text = newText
                                scheduleViewStatePersist()
                            },
                            turnChangesByPromptOrdinal = store.turnChangesByPromptOrdinal,
                            onOpenPanelView = { type, path ->
                                updatePanel { state ->
                                    val next = routePanelView(state, type, path, ::newPanelId)
                                    val tabId = next.activeTabId
                                    if (type == PanelTabType.CHANGES && path != null && tabId != null) {
                                        PanelStateMachine.updateTabState(next, tabId) { it.copy(selectedPath = path) }
                                    } else {
                                        next
                                    }
                                }
                            },
                            rightPanelVisible = panelVisible(),
                            onOpenUrl = ::openSessionLink,
                            onPromptBookmarksChanged = { bookmarks ->
                                viewStateStore.update(boundSessionId) { existing ->
                                    (existing ?: SessionViewState.initial()).copy(promptBookmarks = bookmarks)
                                }
                            },
                            onViewedTurnsChanged = { viewed ->
                                viewStateStore.update(boundSessionId) { existing ->
                                    (existing ?: SessionViewState.initial()).copy(viewedTurnIds = viewed)
                                }
                            },
                            onFindQueryChanged = { query ->
                                viewStateStore.update(boundSessionId) { existing ->
                                    (existing ?: SessionViewState.initial()).copy(findQuery = query)
                                }
                            },
                            dragOverHighlight = composerDropActive.value,
                        )
                    }
                }
            }
        }
    }.apply {
        background = editorBg()
    }
    private val composeHost = JPanel(object : java.awt.LayoutManager {
        override fun addLayoutComponent(name: String?, comp: java.awt.Component?) = Unit
        override fun removeLayoutComponent(comp: java.awt.Component?) = Unit
        override fun preferredLayoutSize(parent: java.awt.Container) =
            Dimension(COMPOSE_PANEL_PREFERRED_WIDTH, parent.components.firstOrNull()?.preferredSize?.height ?: 0)

        override fun minimumLayoutSize(parent: java.awt.Container) = Dimension(0, 0)
        override fun layoutContainer(parent: java.awt.Container) {
            if (parent.componentCount > 0) {
                // Never lay the conversation out wider than the split's own
                // bounds. A forced 800px child paints (and hit-tests) over the
                // panel once the divider moves left, hiding the header actions.
                parent.getComponent(0).setBounds(0, 0, parent.width, parent.height)
            }
        }
    }).apply {
        isOpaque = true
        background = editorBg()
        minimumSize = Dimension(0, 0)
        add(composePanel)
    }

    // Panel host (§7.1): replaces the single-preview second component. It reads
    // the live panelState mirror, so opening/closing tabs never rebuilds the
    // conversation's composition.
    private val panelHost: JComponent = devEcoComposePanel {
        CompositionLocalProvider(LocalPanelSwingHost provides this@SessionFileEditor.panelHost) {
            key(currentSession.value) {
                val state = panelRenderState.value
                if (state.opened && state.tabs.isNotEmpty()) {
                    ExtensionPanel(
                        project = project,
                        controller = controller,
                        store = ensurePanelStore(),
                        sideChats = sideChats,
                        sideChatStore = { id -> sideChats.store(id.takeIf { it.isNotBlank() }) },
                        hosts = panelHosts.value,
                        state = state,
                        onState = ::updatePanel,
                        onOpenFile = { location -> controller.openFileAtLine(location.path, location.line ?: 0) },
                        onOpenUrl = ::openSessionLink,
                        newId = ::newPanelId,
                        sideChatDragOver = sideChatDropActive.value,
                        onSideChatShown = ::sideChatDropRecover,
                    )
                }
            }
        }
    }.apply {
        background = editorBg()
    }
    private val panelContainer = JPanel(BorderLayout()).apply {
        isOpaque = true
        background = editorBg()
        minimumSize = Dimension(0, 0)
        add(panelHost, BorderLayout.CENTER)
    }

    // Baseline single-file preview (§14). The splitter's second component can
    // only host one of the two, so the panel and this preview swap places: the
    // panel wins while it is open, the preview takes over when it is collapsed.
    private val previewHost = JPanel(BorderLayout()).apply {
        isOpaque = true
        background = editorBg()
        minimumSize = Dimension(0, 0)
    }
    private val editorPreview = SessionEditorPreview(
        project,
        previewHost,
        ::closeFilePreview,
        onPreviewChanged = { path -> previewedFilePath.value = path },
        // Called on EDT after the preview mounts; file checks are async in SessionEditorPreview.open().
        onMounted = {
            val wasOpen = previewOpen
            previewOpen = true
            setPreviewSplitterVisible(true)
            if (!wasOpen) animateSplitTo(previewProportion)
        },
    )
    private val splitter = OnePixelSplitter(false, 0.999f).apply {
        setHonorComponentsMinimumSize(true)
        firstComponent = composeHost
        secondComponent = panelContainer
        background = editorBg()
        setResizeEnabled(false)
        divider.isOpaque = true
        divider.background = JBColor(0xD0D0D0, 0x393B40)
        divider.preferredSize = Dimension(1, 1)
        divider.isVisible = false
        addPropertyChangeListener("proportion") {
            when {
                panelState.value.opened && !animatingSplit && !panelState.value.fullscreen -> {
                    val current = proportion
                    val clamped = current.coerceIn(PanelMetrics.MIN_PROPORTION, PanelMetrics.MAX_PROPORTION)
                    if (clamped != current) {
                        this.proportion = clamped
                    } else {
                        updatePanel { PanelStateMachine.resize(it, current) }
                    }
                }

                previewOpen && !animatingSplit -> previewProportion = proportion
            }
        }
    }

    // Wrapper panel that forces the editor background as the base layer
    private val chatComponent: JComponent = object : JPanel(java.awt.BorderLayout()) {
        override fun paintComponent(g: java.awt.Graphics) {
            g.color = editorBg()
            g.fillRect(0, 0, width, height)
        }
    }.apply {
        isOpaque = true
        background = editorBg()
        add(splitter, java.awt.BorderLayout.CENTER)
    }

    // Native editor-window mode keeps the same session list implementation on
    // the left. The component is built eagerly but only enters the hierarchy
    // when the platform really moved this editor out of the main frame.
    private val detachedSessionsHost = JPanel(BorderLayout()).apply {
        isOpaque = true
        background = editorBg()
        minimumSize = Dimension(JBUI.scale(240), 0)
        add(devEcoComposePanel { DevEcoSessions(project, hostEditor = this@SessionFileEditor) }, BorderLayout.CENTER)
    }
    private val detachedSplitter = OnePixelSplitter(false, 0.26f).apply {
        setHonorComponentsMinimumSize(true)
        background = editorBg()
    }
    private var detachedWindow = false
    private var windowUpdateScheduled = false
    private val windowHierarchyListener = HierarchyListener { event ->
        val flags = HierarchyEvent.PARENT_CHANGED.toLong() or HierarchyEvent.SHOWING_CHANGED.toLong()
        if (event.changeFlags and flags != 0L) scheduleWindowModeUpdate()
    }
    private val presentationComponent: JComponent = object : JPanel(BorderLayout()) {
        override fun paintComponent(g: java.awt.Graphics) {
            g.color = editorBg()
            g.fillRect(0, 0, width, height)
        }
    }.apply {
        isOpaque = true
        background = editorBg()
        add(chatComponent, BorderLayout.CENTER)
        addHierarchyListener(windowHierarchyListener)
    }

    private fun scheduleWindowModeUpdate(attempt: Int = 0) {
        if (disposed || windowUpdateScheduled) return
        windowUpdateScheduled = true
        ApplicationManager.getApplication().invokeLater {
            windowUpdateScheduled = false
            if (disposed) return@invokeLater
            val resolved = updateWindowMode()
            if (!resolved && attempt < 12) scheduleWindowModeUpdate(attempt + 1)
        }
    }

    /** Returns false while the platform has not attached the editor to an EditorWindow yet. */
    private fun updateWindowMode(): Boolean {
        val isDetached = isInDetachedEditorWindow(project, this) ?: return false
        if (isDetached == detachedWindow) return true
        detachedWindow = isDetached
        log.info("chat-window: mode=${if (isDetached) "detached" else "docked"} session=$boundSessionId")
        if (isDetached) {
            presentationComponent.remove(chatComponent)
            detachedSplitter.firstComponent = detachedSessionsHost
            detachedSplitter.secondComponent = chatComponent
            presentationComponent.add(detachedSplitter, BorderLayout.CENTER)
        } else {
            detachedSplitter.firstComponent = null
            detachedSplitter.secondComponent = null
            presentationComponent.remove(detachedSplitter)
            presentationComponent.add(chatComponent, BorderLayout.CENTER)
        }
        presentationComponent.revalidate()
        presentationComponent.repaint()
        project.getService(SessionEditorRegistry::class.java)?.setDetached(this, isDetached)
        return true
    }

    private val colorsListener = EditorColorsListener {
        val bg = editorBg()
        composePanel.background = bg
        panelHost.background = bg
        panelContainer.background = bg
        previewHost.background = bg
        splitter.background = bg
        detachedSessionsHost.background = bg
        detachedSplitter.background = bg
        chatComponent.background = bg
        presentationComponent.background = bg
        chatComponent.repaint()
        presentationComponent.repaint()
        panelContainer.repaint()
        previewHost.repaint()
    }
    private val colorsConnection = project.messageBus.connect().also {
        it.subscribe(EditorColorsManager.TOPIC, colorsListener)
    }

    init {
        scheduleWindowModeUpdate()
        attachController()
        // Splitting the editor area (or docking the chat) makes the platform open a second
        // editor for the same file. The chat is one tab: the editor that opens last takes
        // the conversation over and closes the older one, together with the group the older
        // one was the only tab of.
        if (project.getService(SessionEditorRegistry::class.java).register(this)) {
            ApplicationManager.getApplication().invokeLater { takeOverFromOlderEditors() }
        }
        // OS file drags land on the compose panel; the controller is captured
        // at drop time and the commit verifies it is still the bound session,
        // so a drop resolved after a session switch or disposal is discarded
        // instead of landing on the newly bound one.
        composerDropHandle = installComposerFileDrop(
            panel = composePanel,
            controllerProvider = { if (disposed) null else controller },
            enabledProvider = { !controller.memoryLimitReached },
            onDragStateChanged = { composerDropActive.value = it },
        )
        // Side chats render the same SessionScreen inside the extension panel
        // host, so they carry their own drop entry: it resolves whichever side
        // chat the panel is showing at drag time and rejects the drag while
        // another tab is active or the session is gone. The host is shared
        // with browser/terminal tabs whose embeds own their DnD targets, so
        // new components are only claimed while a side chat is showing, and
        // SideChatSession re-claims the persistent skiko surface when it
        // composes (see sideChatDropRecover).
        sideChatDropHandle = installComposerFileDrop(
            panel = panelHost,
            controllerProvider = { if (disposed) null else activeSideChatController() },
            enabledProvider = { activeSideChatController()?.memoryLimitReached == false },
            onDragStateChanged = { sideChatDropActive.value = it },
            canClaimSubtree = { activeSideChatController() != null },
        )
    }

    // The side-chat drop entry only accepts while the panel actually shows a
    // side chat; a null (no side-chat tab active, session closed or never
    // created) rejects the drag outright.
    private fun activeSideChatController(): SessionController? {
        val state = panelRenderState.value
        val tab = state.activeTab ?: return null
        if (tab.type != PanelTabType.SIDE_CHAT) return null
        return sideChats.controller(state.tabState(tab.id).sideChatSessionId)
    }

    /** Session id of the side chat this editor's active panel tab renders, if any. */
    internal fun activeSideChatSessionId(): String? {
        val state = panelState.value
        if (!state.opened) return null
        val tab = state.activeTab ?: return null
        if (tab.type != PanelTabType.SIDE_CHAT) return null
        return state.tabState(tab.id).sideChatSessionId
    }

    /** Notification navigation: activate this editor's side-chat tab by id. */
    internal fun activateSideChatTab(tabId: String) {
        updatePanel { PanelStateMachine.activate(it, tabId) }
    }

    // Runs when a side chat session composes: components that arrived while
    // another tab was showing (browser/terminal embeds with their own DnD
    // targets) were deliberately left unclaimed, so the persistent skiko
    // surface — which by now carries only the platform's target — is
    // re-claimed for the drop entry. Effects run after the recomposition that
    // swapped the tabs, so the outgoing embeds are already out of the tree.
    private fun sideChatDropRecover() {
        if (!disposed) sideChatDropHandle?.coverage?.attach(panelHost)
    }

    private fun takeOverFromOlderEditors(attempt: Int = 0) {
        if (disposed || project.isDisposed) return
        val others = project.getService(SessionEditorRegistry::class.java).others(this)
            .filterIsInstance<SessionFileEditor>()
        val resolved = others.mapNotNull { editor ->
            (editorWindowOf(editor) ?: windowOf(project, editor))?.let { editor to it }
        }
        // Drag-out moves the tab between windows: the platform closes the source
        // composite itself and builds this replacement in the target window. Taking
        // over a tab that lives in another window would close the moved chat (or the
        // window it moved to); only a real split — same window, second editor — is
        // a takeover. Cross-window leftovers die with the platform's close. While
        // this editor is still mounting (no window yet) nothing can be classified,
        // so retry instead of closing a tab that may belong to another window.
        val myWindow = editorWindowOf(this) ?: windowOf(project, this)
        if (myWindow == null && others.isNotEmpty()) {
            if (attempt < 2) {
                ApplicationManager.getApplication().invokeLater { takeOverFromOlderEditors(attempt + 1) }
            } else {
                log.warn("chat-tab: no window for the new chat editor, leaving older tabs alone")
            }
            return
        }
        val older = SessionTabPolicy.takeoverTargets(resolved) { it.second === myWindow }
        if (older.isEmpty()) {
            if (resolved.isNotEmpty()) return
            // The other tab may still be mounting; try again before giving up.
            if (attempt < 2) {
                ApplicationManager.getApplication().invokeLater { takeOverFromOlderEditors(attempt + 1) }
            } else {
                log.warn("chat-tab: no window for the previous chat editor")
            }
            return
        }
        // The old editor's scroll position is live in memory, not yet in the store. This
        // editor may have composed before the hand-off runs, and SessionScreen remembers its
        // restored state once, so copy the viewport and force the screen to rebuild from it.
        older.lastOrNull()?.first?.let { previous ->
            composeRestoredState = previous.composeRestoredState
            viewportState = previous.viewportState
            contentGeneration.value++
        }
        // disposeIfNeeded = true also drops the group that only held an old tab, so the
        // split folds back instead of leaving a blank pane next to the chat.
        older.forEach { (editor, window) -> window.closeFile(editor.file, disposeIfNeeded = true) }
    }

    /**
     * Re-binds this editor to [sessionId] without closing its tab. The outgoing
     * conversation is persisted and handed to the controller cache (callers mark the
     * controller as switch-closed), the Compose content is keyed by the session so it
     * is disposed and rebuilt for the new one.
     */
    fun switchTo(sessionId: String) {
        if (!SessionTabPolicy.requiresRebind(boundSessionId, sessionId)) return
        viewStateAlarm.cancelAllRequests()
        persistViewState()
        SessionControllerRegistry.getInstance(project).release(controller)
        file.sessionId = sessionId
        Disposer.dispose(panelHosts.value)
        panelHosts.value = newPanelHosts()
        // Side chats belong to the outgoing main conversation: detach them so
        // their controllers keep receiving the running turn, but do not cancel.
        sideChats.releaseOwner(boundSessionId)
        boundSessionId = sessionId
        pendingHandoff = consumePending()
        restoredViewState = viewStateStore.get(sessionId)
        composeRestoredState = restoredViewState
        draftText.value = ""
        viewportState = SessionViewportState(
            restoredViewState?.anchorMessageId,
            restoredViewState?.firstVisibleItemIndex ?: 0,
            restoredViewState?.firstVisibleItemOffset ?: 0,
            restoredViewState?.followTail ?: true,
        )
        resetPreview()
        panelState.value = restoredViewState?.panel ?: PanelState()
        panelRenderState.value = panelState.value
        controller = SessionControllerRegistry.getInstance(project).acquire(sessionId) {
            createController(sessionId, restoredViewState)
        }
        attachController()
        restoreFilePreview()
        // Set last: the key change rebuilds SessionScreen against the new controller.
        currentSession.value = sessionId
    }

    private fun createController(sessionId: String, restored: SessionViewState?): SessionController =
        SessionController(sessionId, service, modelStore, restored, project) {
            restoreFilePreview()
        }

    /**
     * Atomically takes the handoff staged for the bound session (the next-session slot as
     * fallback) and merges its draft and file reference into the session's view state —
     * called before [restoredViewState] is read so a jump sees its pending input. The
     * handoff's prompt delivery and mode mirror are applied when the controller attaches;
     * the take is what makes the whole consumption atomic, so a writer replacing another
     * session's handoff can never tear fields into this one.
     */
    private fun consumePending(): PendingChatHandoff? {
        val handoff = actions.takeHandoff(boundSessionId) ?: return null
        // The bridge holds the delivery guard until its delivery is consumed; this runs on
        // the async editor-loading thread, which is why the guard's release is atomic.
        if (handoff.releaseGuardOnConsume) actions.deliveryGuard.release()
        // Record this session as the last jump target for sticky reuse
        if (handoff.fileReference != null) {
            actions.lastJumpSessionId = boundSessionId
        }
        return handoff
    }

    private fun attachController() {
        pendingHandoff?.let { handoff ->
            handoff.draft?.let { controller.chatSession.draft.text = it }
            handoff.fileReference?.let { controller.chatSession.draft.addFileReference(it) }
            handoff.fullPrompt?.let { controller.chatSession.stagePromptDraft(PromptDraft.of(it)) }
            handoff.autoSendPrompt?.let { controller.autoSendOnReady = it }
            handoff.mode?.let { mode ->
                // A headless-reused controller is already past load-complete, where the
                // ready hook never fires again — mirror immediately in that case.
                if (controller.ready) {
                    controller.mirrorModeSelection(mode)
                } else {
                    controller.onReady = { controller.mirrorModeSelection(mode) }
                }
            }
        }
        pendingHandoff = null
        draftText.value = controller.chatSession.draft.text
        // A headless-reused controller skips loadSession()/onLoaded, so restore the
        // saved file preview here instead (deferred: openFilePreview may read disk).
        // Fresh controllers restore via onLoaded after loadSession().
        if (controller.isStarted) {
            ApplicationManager.getApplication().invokeLater { if (!disposed) restoreFilePreview() }
        }
        controller.start()
    }

    private fun restoreFilePreview() {
        val application = ApplicationManager.getApplication()
        if (!application.isDispatchThread) {
            application.invokeLater {
                if (!disposed) restoreFilePreview()
            }
            return
        }
        restoreFilePreviewOnEdt()
    }

    private fun restoreFilePreviewOnEdt() {
        ApplicationManager.getApplication().assertIsDispatchThread()
        val state = restoredViewState
        // R2: a session that had the panel open restores its tabs verbatim.
        val panel = state?.panel
        if (panel != null && panel.tabs.isNotEmpty()) {
            // Route through updatePanel so the store, splitter and fullscreen
            // side effects run exactly as they do for a user action.
            val previous = panelState.value
            panelState.value = panel
            applyPanelLayout(previous, panel, animate = false)
            return
        }
        // A panel-less or never-visited session must never inherit the outgoing
        // session's divider, minimum width or half-finished animation.
        collapsePanelLayout()
        previewProportion = state?.previewProportion
            ?.takeIf { it in MIN_PREVIEW_PROPORTION..MAX_PREVIEW_PROPORTION }
            ?: DEFAULT_PREVIEW_PROPORTION
        val path = state?.previewFilePath ?: return
        openFilePreview(
            ToolFileLocation(path, state.previewLine, state.previewOffset, state.previewLimit),
        )
    }

    private fun openFilePreview(item: ToolItem) {
        // §14: the panel owns the splitter's second component, so a reference
        // click while it is open goes to the main editor instead of fighting the
        // panel for that space. With the panel collapsed the click keeps the
        // baseline single-file preview.
        val path = item.displayPath()?.takeIf { it.isNotBlank() } ?: return
        if (panelVisible()) {
            controller.openFileAtLine(path, item.displayLocation().line ?: 0)
            return
        }
        openFilePreview(item.displayLocation(path))
    }

    private fun openFilePreview(location: ToolFileLocation) {
        splitAnimation?.stop()
        animatingSplit = false
        showSecondComponent(previewHost)
        try {
            if (!editorPreview.open(location)) return
        } catch (e: Throwable) {
            log.error("openFilePreview: exception while opening '${fileNameFromPath(location.path)}'", e)
            return
        }
    }

    private fun openSessionLink(raw: String) {
        when (val target = parseSessionLink(raw)) {
            is SessionLinkTarget.Http -> {
                if (!JcefBrowser.isSupported()) {
                    SessionLinkOpener.browse(target.url)
                    return
                }
                val current = panelState.value
                val next = PanelStateMachine.newBrowserTab(current, target.url, ::newPanelId)
                if (next == current) {
                    SessionLinkOpener.browse(target.url)
                } else {
                    updatePanel { next }
                }
            }

            is SessionLinkTarget.Mail -> SessionLinkOpener.mail(target.url)

            is SessionLinkTarget.File -> {
                val path = resolvePanelPreviewPath(project.basePath, target.path)
                val limit = target.endLine?.let { end ->
                    target.line?.let { start -> (end - start + 1).coerceAtLeast(1) }
                }
                updatePanel { state ->
                    PanelStateMachine.previewProjectFile(
                        state,
                        path,
                        ::newPanelId,
                        line = target.line,
                        limit = limit,
                    )
                }
            }

            null -> Unit
        }
    }

    private fun openWebReference(url: String) {
        val current = panelState.value
        val existing = current.tabs.firstOrNull {
            it.type == PanelTabType.BROWSER && current.tabState(it.id).url == url
        }
        if (existing != null) {
            updatePanel { it.copy(opened = true, activeTabId = existing.id) }
            return
        }
        openSessionLink(url)
    }

    private fun closeFilePreview() {
        if (!previewOpen && editorPreview.location == null) return
        previewProportion = splitter.proportion.coerceIn(MIN_PREVIEW_PROPORTION, MAX_PREVIEW_PROPORTION)
        animateSplitTo(PanelMetrics.COLLAPSED_PROPORTION) {
            previewOpen = false
            setPreviewSplitterVisible(false)
            editorPreview.close()
        }
    }

    /** The splitter hosts either the panel or the single preview, never both. */
    private fun showSecondComponent(target: JPanel) {
        ApplicationManager.getApplication().assertIsDispatchThread()
        if (splitter.secondComponent === target) return
        splitter.secondComponent = target
    }

    /**
     * Only the open panel keeps its minimum width. When collapsed, the same
     * component stays mounted for animation and must be allowed to shrink to
     * zero, otherwise the panel could never finish closing.
     */
    private fun setPanelMinimumWidth(visible: Boolean) {
        val width = if (visible) JBUI.scale(PanelMetrics.PANEL_MIN_WIDTH_DP) else 0
        if (panelContainer.minimumSize.width != width) {
            panelContainer.minimumSize = Dimension(width, 0)
            panelContainer.revalidate()
        }
    }

    private fun setPreviewSplitterVisible(visible: Boolean) {
        splitter.setResizeEnabled(visible)
        splitter.divider.isVisible = visible
    }

    /** Chat-only layout shared by reset, session switch and a panel-less restore. */
    private fun collapsePanelLayout() {
        setPanelMinimumWidth(false)
        setPreviewSplitterVisible(false)
        snapSplitTo(PanelMetrics.COLLAPSED_PROPORTION)
    }

    private fun animateSplitTo(target: Float, after: (() -> Unit)? = null) {
        splitAnimation?.stop()
        val start = splitter.proportion
        val startedAt = System.nanoTime()
        animatingSplit = true
        splitAnimation = javax.swing.Timer(SPLIT_ANIM_FRAME_MS, null).apply {
            addActionListener {
                val progress = (((System.nanoTime() - startedAt) / 1_000_000f) / SPLIT_ANIM_DURATION_MS.toFloat())
                    .coerceIn(0f, 1f)
                val remaining = 1f - progress
                val eased = 1f - remaining * remaining * remaining
                splitter.proportion = start + (target - start) * eased
                if (progress >= 1f) {
                    stop()
                    animatingSplit = false
                    after?.invoke()
                }
            }
            start()
        }
    }

    private fun resetPreview() {
        previewOpen = false
        collapsePanelLayout()
        editorPreview.close()
        panelFullscreen.exit()
        releasePanelStore()
        panelState.value = PanelState()
        panelRenderState.value = panelState.value
    }

    override fun getComponent(): JComponent = presentationComponent
    override fun getFile(): VirtualFile = file
    override fun getPreferredFocusedComponent(): JComponent = chatComponent
    override fun getName(): String = MyMessageBundle.message("session.editor.name")
    override fun setState(state: FileEditorState) = Unit
    override fun isModified() = false
    override fun isValid() = !disposed && file.isValid
    override fun addPropertyChangeListener(listener: PropertyChangeListener) = Unit
    override fun removePropertyChangeListener(listener: PropertyChangeListener) = Unit

    // This editor may have been constructed against a stale file.sessionId: the chat tab
    // opens without waiting for the async editor load (waitForCompositeOpen = false), so
    // openSession can re-bind the tab — file.sessionId = id — while this editor is still
    // materializing, and construction took whatever value it found at that moment. The
    // platform calls selectNotify on the EDT right after applying the editor, and again on
    // every tab selection, so re-checking here converges the binding to the session the
    // tab actually renders. No cross-thread ordering is involved: file.sessionId's writers
    // all run on the EDT, like this callback.
    override fun selectNotify() {
        if (!disposed && file.sessionId != boundSessionId) switchTo(file.sessionId)
        scheduleWindowModeUpdate()
    }

    override fun dispose() {
        presentationComponent.removeHierarchyListener(windowHierarchyListener)
        composerDropHandle?.let { detachComposerFileDrop(composePanel, it) }
        composerDropHandle = null
        sideChatDropHandle?.let { detachComposerFileDrop(panelHost, it) }
        sideChatDropHandle = null
        colorsConnection.disconnect()
        disposed = true
        viewStateAlarm.cancelAllRequests()
        persistViewState()
        splitAnimation?.stop()
        panelFullscreen.exit()
        releasePanelStore()
        editorPreview.dispose()
        val editors = project.getService(SessionEditorRegistry::class.java)
        editors?.unregister(this)
        // Split view can keep the same conversation open in another editor. Only the
        // last editor for this session owns the teardown; closing one pane must not
        // cancel a side chat the other pane still renders.
        val stillOpen = editors?.editors()?.any { it.boundSession == boundSessionId } == true
        if (!stillOpen) {
            project.getService(SideChatControllers::class.java)?.closeOwner(boundSessionId)
        }
        // Release, not dispose: stays headless in the registry while still generating.
        // Null-safe lookup: during a plugin unload/disable the registry service may already
        // be unregistered when this editor is disposed — its own dispose() then owns the
        // controller, and an unguarded lookup would abort the editor's disposal here.
        project.getService(SessionControllerRegistry::class.java)?.release(controller)
    }

    private fun persistViewState() {
        val viewport = viewportState
        viewStateStore.update(boundSessionId) { existing ->
            (existing ?: SessionViewState.initial()).copy(
                anchorMessageId = viewport.anchorMessageId,
                firstVisibleItemIndex = viewport.firstVisibleItemIndex,
                firstVisibleItemOffset = viewport.firstVisibleItemOffset,
                followTail = viewport.followTail,
                expandedThoughts = controller.expandedThoughts.toMap(),
                expandedTools = controller.expandedTools.toMap(),
                previewFilePath = editorPreview.location?.path,
                previewLine = editorPreview.location?.line,
                previewOffset = editorPreview.location?.offset,
                previewLimit = editorPreview.location?.limit,
                previewProportion = if (previewOpen) splitter.proportion else previewProportion,
                panel = panelState.value,
                draft = controller.chatSession.draft.text,
                promptParts = controller.chatSession.draft.parts.toList(),
                textFollowsContext = controller.chatSession.draft.textFollowsContext,
            )
        }
    }

    private fun scheduleViewStatePersist() {
        if (disposed) return
        viewStateAlarm.cancelAllRequests()
        viewStateAlarm.addRequest({
            if (!disposed) persistViewState()
        }, VIEW_STATE_DEBOUNCE_MS)
    }
}
