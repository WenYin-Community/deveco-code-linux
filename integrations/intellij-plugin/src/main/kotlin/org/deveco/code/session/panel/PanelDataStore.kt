package org.deveco.code.session.panel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.agentclientprotocol.model.SessionUpdate
import com.agentclientprotocol.model.ToolCallStatus
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFileAdapter
import com.intellij.openapi.vfs.VirtualFileEvent
import com.intellij.openapi.vfs.VirtualFileManager
import org.deveco.code.acp.AcpClientService
import org.deveco.code.acp.AcpSessionUpdate
import org.deveco.code.acp.AcpToolInputParser
import org.deveco.code.acp.DevEcoHttpApi
import org.deveco.code.session.SessionController
import org.deveco.code.session.SessionStorage
import org.deveco.code.session.ledger.ChangeCardLog
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.status
import org.deveco.code.session.turn.TurnEvent
import org.deveco.code.session.turn.TurnEventListener
import org.deveco.code.session.turn.subscribeTurnEvents
import org.deveco.code.util.TextFileSnapshot
import org.deveco.code.util.readTextFileSnapshot
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.swing.Timer

private const val MAX_STALE_RETRIES = 2

/**
 * Session-scoped data behind the changes view. One store per bound session,
 * registered in the panel host's Disposer subtree: [dispose] removes every
 * listener and stops the debounce timer, so a collapsed panel leaves no
 * refresh work behind (§15.3 — no polling anywhere).
 *
 * Git ranges read the VCS backend; session-only ranges and artifacts read the
 * file-change ledger. Browser, terminal and side chat own their own state;
 * subagent list, detail, transcript and stop actions are owned by
 * SessionController rather than this extension-panel store. All state writes
 * happen on the EDT, all blocking reads on pooled threads.
 */
internal class PanelDataStore(
    private val project: Project,
    private val service: AcpClientService,
    val controller: SessionController,
    val sessionId: String,
) : Disposable {
    private val log = Logger.getInstance(PanelDataStore::class.java)

    var changes by mutableStateOf<List<ChangeEntry>>(emptyList())
        private set
    var changesLoading by mutableStateOf(false)
        private set

    /** Range base reported by the backend; null for non-VCS ranges. */
    var changesBase by mutableStateOf<DevEcoHttpApi.VcsBase?>(null)
        private set

    /** Resolution echoed for the rows on screen; part of their identity. */
    var changesResolution by mutableStateOf<DevEcoHttpApi.VcsResolution?>(null)
        private set

    /** Immutable key of the active read; the detail effect keys on it. */
    var activeReadKey by mutableStateOf<ChangesReadKey?>(null)
        private set

    /** Explicit read-before state for ranges that must not start a request. */
    var changeState by mutableStateOf<ChangesReadiness?>(null)
        private set

    /** Runtime-only selection of the active changes tab. */
    var activeChangesTabId by mutableStateOf<String?>(null)
        private set
    var activeSelection by mutableStateOf(ChangesSelection())
        private set

    /** Path whose single-file detail is being read, if any. */
    var changeDetailLoading by mutableStateOf<String?>(null)
        private set

    /** Path whose single-file detail read failed, if any. */
    var changeDetailFailed by mutableStateOf<String?>(null)
        private set

    /**
     * Bumped only when the list snapshot changes underneath a detail read.
     * The view keys its read effect on this, so an invalidated request is
     * retried even when the replacement summary is equal to the old list.
     */
    var changeDetailEpoch by mutableStateOf(0L)
        private set

    /** False until a session-scope read succeeded, so the empty state stays honest. */
    var changesLoaded by mutableStateOf(false)
        private set

    /**
     * True when the latest read failed. Distinct from "no changes" (§9.4):
     * the list below it is whatever the last good read returned and may be stale.
     */
    var changesFailed by mutableStateOf(false)
        private set

    /** Rows below are the last successful snapshot and a refresh is still required. */
    var changesStale by mutableStateOf(false)
        private set

    var changeCountsLoading by mutableStateOf(false)
        private set

    /**
     * Range the list covers. The view owns the persisted value ([PanelTabState])
     * and pushes it here through [selectFilter]; only the selected range is ever
     * read, so switching ranges costs one read rather than six.
     */
    var filter by mutableStateOf(ChangesFilter.LAST_TURN)
        private set

    private val projectVcs = ProjectVcsStore.getInstance(project)

    /**
     * Whether this project is a git worktree; null until the first probe lands.
     * Shared across every session in the project via [ProjectVcsStore].
     */
    val vcsAvailable: Boolean? get() = projectVcs.vcsAvailable

    /** Branch/default-branch/HEAD identity; shared via [ProjectVcsStore]. */
    val vcsInfo: DevEcoHttpApi.VcsInfo? get() = projectVcs.vcsInfo

    /** True when `/vcs` itself failed; distinct from "not a git worktree". */
    val vcsProbeFailed: Boolean get() = projectVcs.vcsProbeFailed

    /**
     * File changes introduced by the most recently completed turn. Kept here —
     * not in the conversation renderer — so the turn card and the changes tab
     * read the same session-scope snapshot and the same line-count rules.
     */
    var turnChanges by mutableStateOf<List<ChangeEntry>>(emptyList())
        private set
    var turnChangesFromTools by mutableStateOf(false)
        private set
    var turnChangesLoading by mutableStateOf(false)
        private set

    /**
     * Completed-turn cards keyed by the visible prompt ordinal (0-based).
     * Ordinals survive the live→snapshot handover, while local USER ids do not.
     */
    var turnChangesByPromptOrdinal by mutableStateOf<Map<Int, TurnChangeSnapshot>>(emptyMap())
        private set

    val artifacts = SessionArtifactsState(
        isProjectDisposed = { project.isDisposed },
        loadArtifacts = { controller.fileLedger.projectSessionArtifacts() },
        historyLoading = { controller.sessionLoading },
        onFailure = { log.debug("panel: session artifacts ledger projection failed", it) },
    )

    private var disposed = false
    private val diffGeneration = AtomicLong(0)
    private val detailGeneration = AtomicLong(0)

    // Shared across every session in the project via ProjectVcsStore.
    private val summaryCache: ChangesSummaryCache get() = projectVcs.summaryCache
    private val detailCache: ChangesDetailCache get() = projectVcs.detailCache
    val vcsPicker = ChangesVcsController.forService(service, isDisposed = {
        disposed
    }, onChanged = { onVcsPickerData() })
    private val turnInFlight = AtomicBoolean(false)
    private val turnPending = AtomicBoolean(false)
    private val turnChangePersistGeneration = AtomicLong(0)
    private val turnWorkspace = TurnWorkspaceObserver()
    private var lastCapturedOrdinal = -1
    private var panelVisible = false
    private var forceRefreshPending = false
    private var staleRetryKey: ChangesReadKey? = null
    private var staleRetryCount = 0

    /** The attach-time card pass ran; [primeTurnTracking] is a no-op afterwards. */
    private var primedTurnCard = false

    private val debounce = Timer(PanelMetrics.REFRESH_DEBOUNCE_MS.toInt()) {
        refreshChanges()
        artifacts.refreshIfActive()
    }.apply {
        isRepeats = false
    }
    private val turnDebounce = Timer(PanelMetrics.REFRESH_DEBOUNCE_MS.toInt()) {
        captureTurnChanges()
    }.apply {
        isRepeats = false
    }

    private val sessionListener: (AcpSessionUpdate) -> Unit = { notification ->
        if (notification.sessionId.value == sessionId) onLiveUpdate(notification.update)
    }
    private val runningListener: () -> Unit = { scheduleRefresh() }
    private val doneListener: (String) -> Unit = { id ->
        if (id == sessionId) {
            if (panelVisible) scheduleRefresh()
            onEdt { if (!disposed && !turnInProgress()) turnDebounce.restart() }
        }
    }

    /**
     * A server-driven root turn (a background completion notice re-prompting the
     * session) has no client prompt, so it publishes neither a prompt-done nor a
     * [TurnEvent.Settled]. Without this its files would never reach a card.
     */
    private val serverTurnDoneListener: (String) -> Unit = { id ->
        if (id == sessionId) onEdt { if (!disposed && !turnInProgress()) captureTurnChanges() }
    }
    private val turnChangesStorageListener: () -> Unit = {
        if (!disposed) reloadTurnChangesFromStorage()
    }

    /**
     * The turn that just settled owns the newest window, so this is the one moment
     * a capture is guaranteed to describe it: [TurnEvent.Settled] is published right
     * after the transcript clears its active turn, while the queued-prompt dispatch
     * still waits in a later EDT task. Capturing here rather than through [onEdt]
     * matters: the queued-prompt listener posts its own task from this same
     * publication, so a deferred capture would run after the next prompt was
     * admitted and would read the wrong window.
     */
    private val turnSettledListener = object : TurnEventListener {
        init {
            project.messageBus.connect(this@PanelDataStore).subscribeTurnEvents(this)
        }

        override fun onTurnEvent(event: TurnEvent) {
            if (event.sessionId != sessionId) return
            if (event is TurnEvent.Started) {
                currentTurnId = event.activityId
                attributionHub.setTurnActive(sessionId, currentTurnId)
                lastCapturedOrdinal = -1
                return
            }
            if (event !is TurnEvent.Settled) return
            attributionHub.setTurnActive(sessionId, null)
            currentTurnId = null
            // A refined settle only corrects the terminal state of a turn already
            // captured; its files have not moved.
            if (event.refined) return
            if (ApplicationManager.getApplication().isDispatchThread) {
                captureTurnChanges()
            } else {
                onEdt { if (!disposed) captureTurnChanges() }
            }
        }
    }
    private val attributionHub = WorkspaceChangeAttributionRegistry.acquire(project.basePath)
    private val toolPathProbe = ToolPathProbe()

    @Volatile
    private var currentTurnId: String? = null

    // Session-scoped VFS observer for active-turn workspace attribution only.
    // VCS invalidation is centralized in ProjectVcsStore.
    private val vfsListener = object : VirtualFileAdapter() {
        override fun beforeContentsChange(event: VirtualFileEvent) {
            if (currentTurnId != null) captureWorkspaceBefore(event)
        }

        override fun contentsChanged(event: VirtualFileEvent) {
            if (currentTurnId != null) {
                recordWorkspaceChange(event, event.file.path.replace('\\', '/'), ChangeStatus.MODIFIED)
            }
        }

        override fun fileCreated(event: VirtualFileEvent) {
            if (currentTurnId != null) {
                recordWorkspaceChange(event, event.file.path.replace('\\', '/'), ChangeStatus.ADDED)
            }
        }

        override fun fileDeleted(event: VirtualFileEvent) {
            if (currentTurnId != null) {
                recordWorkspaceChange(event, event.file.path.replace('\\', '/'), ChangeStatus.DELETED)
            }
        }

        override fun beforeFileDeletion(event: VirtualFileEvent) {
            if (currentTurnId != null) captureWorkspaceBefore(event)
        }
    }

    private val vcsConsumer = object : ProjectVcsStore.Consumer {
        override fun onVcsProbed(
            previousAvailable: Boolean?,
            info: DevEcoHttpApi.VcsInfo?,
            identityChanged: Boolean,
            retryQueued: Boolean,
        ) {
            if (disposed) return
            if (info == null) {
                if (forceRefreshPending && !retryQueued) {
                    forceRefreshPending = false
                    changesLoading = false
                    changesFailed = true
                    changesStale = changes.isNotEmpty()
                    changeCountsLoading = false
                    changeDetailLoading = null
                    if (changesStale) changeDetailEpoch++
                } else if (previousAvailable == null && filter.isVcs) {
                    if (retryQueued) {
                        changesLoading = true
                        changesFailed = false
                    } else {
                        changesLoading = false
                        changesFailed = true
                    }
                }
                return
            }
            if (identityChanged) {
                vcsPicker.invalidateBranches()
                if (!panelVisible && filter in worktreeChangeFilters) {
                    clearVisibleForInvalidation()
                }
            }
            if (panelVisible && forceRefreshPending) {
                if (!retryQueued) {
                    if (!info.isGit) {
                        forceRefreshPending = false
                        refreshChanges()
                    } else if (filter == ChangesFilter.BRANCH) {
                        vcsPicker.loadBranches(force = true)
                    } else {
                        forceRefreshPending = false
                        if (filter.isVcs) summaryCache.markStale(filter)
                        refreshChanges()
                    }
                }
            } else if (panelVisible) {
                when {
                    filter == ChangesFilter.BRANCH -> {
                        if (info.isGit) {
                            vcsPicker.loadBranches(force = true)
                        } else {
                            refreshChanges()
                        }
                    }

                    previousAvailable == null || previousAvailable != info.isGit || identityChanged -> refreshChanges()

                    filter == ChangesFilter.COMMITTED && changesLoading && staleRetryKey != null -> refreshChanges()
                }
            }
        }

        override fun onVcsInvalidated(
            filters: Set<ChangesFilter>,
            clearVisible: Boolean,
            keepStale: Boolean,
            invalidateBranches: Boolean,
            scheduleRefresh: Boolean,
        ) {
            if (disposed) return
            if (invalidateBranches) vcsPicker.invalidateBranches()
            if (filtersMayChangeArtifacts(filters)) artifacts.refreshIfActive()
            if (filter !in filters) return
            if (keepStale || !clearVisible) {
                if (changes.isNotEmpty()) {
                    changesStale = true
                    changeCountsLoading = false
                }
            } else {
                clearVisibleForInvalidation()
            }
            if (panelVisible && scheduleRefresh) scheduleRefresh()
        }
    }

    init {
        turnChangesByPromptOrdinal = SessionStorage.loadTurnChanges(project, sessionId)
        projectVcs.register(vcsConsumer)
        service.addSessionListener(sessionListener)
        service.addOnRunningChanged(runningListener)
        service.addOnSessionDone(doneListener)
        service.addServerTurnDoneListener(serverTurnDoneListener)
        controller.addTurnChangesStorageListener(turnChangesStorageListener)
        runCatching {
            VirtualFileManager.getInstance().addVirtualFileListener(vfsListener, this)
        }.onFailure { log.debug("panel: VFS listener unavailable", it) }
    }

    /** First paint of a view; events keep it fresh afterwards. */
    fun start() {
        if (panelVisible) {
            refreshChanges()
            artifacts.refreshIfActive()
        }
        probeVcs()
        // Second chance for the cards: the messages are loaded by now.
        backfillTurnCards()
    }

    private fun probeVcs() {
        projectVcs.probeVcs()
    }

    private fun requestVcsInfo() {
        projectVcs.refreshVcsInfo()
    }

    /** Retry after `/vcs` failed; does not reuse the previous failure. */
    fun retryVcsProbe() {
        if (disposed) return
        forceRefreshPending = false
        projectVcs.retryVcsProbe()
        changesFailed = false
        changesLoading = true
        diffGeneration.incrementAndGet()
    }

    private fun clearVisibleForInvalidation() {
        changeCountsLoading = false
        changesStale = false
        changes = emptyList()
        changesBase = null
        changesResolution = null
        staleRetryKey = null
        staleRetryCount = 0
        activeReadKey = null
        changeState = null
        changesLoaded = false
        changeDetailLoading = null
        changeDetailFailed = null
        detailGeneration.incrementAndGet()
    }

    /** Branch/commit tables arrived or changed; a key change refreshes the rows. */
    private fun onVcsPickerData() {
        if (disposed || !panelVisible) return
        if (filter == ChangesFilter.BRANCH) {
            if (forceRefreshPending) {
                forceRefreshPending = false
                summaryCache.markStale(ChangesFilter.BRANCH)
            }
            refreshChanges()
        }
    }

    /** Explicit retry from a picker failure state: re-probe, re-resolve, then read. */
    fun retryPickerRead() {
        if (disposed) return
        vcsPicker.invalidateBranches()
        retryVcsProbe()
    }

    /**
     * Shell and external tools write without an edit tool call. Only a running
     * turn owns those writes; later manual edits belong to the user, not the
     * model.
     */
    private fun recordWorkspaceChange(event: VirtualFileEvent, path: String, status: ChangeStatus) {
        val attribution = attributionHub.resolve(path) ?: return
        val activeTurnId = currentTurnId ?: return
        if (attribution.sessionId != sessionId) return
        if (attribution.turnId != null && attribution.turnId != activeTurnId) return
        if (!isObservedWorkspaceFile(event, path)) return
        turnWorkspace.record(path, status, listOf(attribution.evidence))
        log.debug(
            "turn-change evidence sessionId=$sessionId turnId=${attribution.turnId} " +
                "callId=${attribution.callId} source=${attribution.evidence.source} " +
                "confidence=${attribution.confidence} basis=${attribution.basis} " +
                "path=$path result=recorded",
        )
    }

    private fun captureWorkspaceBefore(event: VirtualFileEvent) {
        val path = event.file.path.replace('\\', '/')
        val attribution = attributionHub.resolve(path) ?: return
        val activeTurnId = currentTurnId ?: return
        if (attribution.sessionId != sessionId) return
        if (attribution.turnId != null && attribution.turnId != activeTurnId) return
        if (!isObservedWorkspaceFile(event, path)) return
        val before = runCatching {
            when (val snapshot = readTextFileSnapshot(event.file.contentsToByteArray())) {
                is TextFileSnapshot.Text -> ChangeFileSide(true, snapshot.value)
                TextFileSnapshot.BinaryOrOversized -> ChangeFileSide(true, null)
                else -> null
            }
        }.getOrNull() ?: return
        turnWorkspace.captureBefore(path, before)
    }

    private fun isObservedWorkspaceFile(event: VirtualFileEvent, path: String): Boolean {
        if (event.file.isDirectory || isTurnWorkspaceMetadataPath(path)) return false
        return event.file.isInLocalFileSystem
    }

    /**
     * Hands the persisted tab scope to the store; idempotent on recomposition.
     * Switching panel tabs reuses this tab's runtime selection.
     */
    fun activateChangesTab(tabId: String, filter: ChangesFilter, persistedTargetRef: String?) {
        val selection = vcsPicker.activate(tabId, persistedTargetRef)
        if (activeChangesTabId == tabId && this.filter == filter && activeSelection == selection) return
        applyScope(tabId, filter, selection)
    }

    internal fun scopeMatches(tabId: String, filter: ChangesFilter, targetRef: String?): Boolean =
        activeChangesTabId == tabId && this.filter == filter &&
            (filter != ChangesFilter.BRANCH || activeSelection.branchTargetRef == targetRef)

    /** Single atomic entry for a range, commit, branch source or target choice. */
    fun selectScope(tabId: String, filter: ChangesFilter, selection: ChangesSelection) {
        val stored = vcsPicker.setSelection(tabId, selection)
        applyScope(tabId, filter, stored)
    }

    fun selectCommit(tabId: String, choice: CommitChoice) {
        val selection = vcsPicker.selection(tabId).copy(commit = choice)
        selectScope(tabId, ChangesFilter.COMMITTED, selection)
    }

    fun selectBranchSource(tabId: String, endpoint: BranchEndpoint) {
        val selection = vcsPicker.selection(tabId).copy(branchSource = endpoint)
        selectScope(tabId, ChangesFilter.BRANCH, selection)
    }

    fun selectBranchTarget(tabId: String, ref: String) {
        val selection = vcsPicker.selection(tabId).copy(branchTargetRef = ref)
        selectScope(tabId, ChangesFilter.BRANCH, selection)
    }

    private fun applyScope(tabId: String, nextFilter: ChangesFilter, selection: ChangesSelection) {
        val changed = activeChangesTabId != tabId || filter != nextFilter || activeSelection != selection
        activeChangesTabId = tabId
        filter = nextFilter
        activeSelection = selection
        if (!changed) return
        activeReadKey = null
        changeState = null
        changesResolution = null
        staleRetryKey = null
        staleRetryCount = 0
        forceRefreshPending = false
        changes = emptyList()
        changesBase = null
        changeDetailLoading = null
        changeDetailFailed = null
        changesLoaded = false
        changesFailed = false
        changesStale = false
        changeCountsLoading = false
        changesLoading = true
        diffGeneration.incrementAndGet()
        detailGeneration.incrementAndGet()
        changeDetailEpoch++
        if (nextFilter == ChangesFilter.BRANCH && vcsInfo?.isGit == true) vcsPicker.loadBranches()
        if (panelVisible) refreshChanges() else probeVcs()
    }

    /**
     * Fills the last turn's footer card when the panel was never opened, and heals
     * recorded cards that came back empty.
     *
     * A card used to be stored as `current − baseline`; a read taken mid-turn could
     * make that difference empty, and the empty card was persisted — so after
     * switching sessions and back the card was gone for good. Rebuilding an entry
     * from the messages it belongs to brings it back, and only touches entries that
     * are missing or empty, so a session that recorded real numbers keeps them.
     */
    fun primeTurnTracking() {
        if (primedTurnCard) return
        primedTurnCard = true
        captureTurnChanges(showCard = false)
        backfillTurnCards()
    }

    private fun backfillTurnCards() {
        val cards = controller.conversationThread.items().toList()
        if (cards.isEmpty()) return
        val completedCards = completedTurnCards(cards, turnInProgress())
        if (completedCards.isEmpty()) return
        val persisted = turnChangesByPromptOrdinal
        val completedTurns = completedCards.count {
            (it as? ConversationItem.User)?.internalOnly == false
        }
        val needsBackfill = turnChangeSnapshotsNeedBackfill(persisted, completedTurns)
        ApplicationManager.getApplication().executeOnPooledThread {
            val repaired = if (needsBackfill) {
                val reconstructed = reconstructTurnChangeSnapshots(completedCards, project.basePath)
                LinkedHashMap(
                    mergeReconstructedTurnChanges(persisted, reconstructed, project.basePath),
                )
            } else {
                LinkedHashMap(persisted)
            }
            if (needsBackfill) {
                // Replayed tool items often carry only a hunk, and a turn that only
                // ran a shell command has no tool item at all. The turn-scoped diff
                // repairs legacy display snapshots; ledger entries below replace it.
                promptMessageIds(completedCards).forEach { (ordinal, messageId) ->
                    val snapshot = repaired[ordinal]
                    if (snapshot != null && !snapshot.needsTurnCountRecovery()) return@forEach
                    val diffs = runCatching { service.sessionTurnDiff(sessionId, messageId) }
                        .onFailure { log.debug("Turn diff repair failed for $sessionId/$messageId", it) }
                        .getOrDefault(emptyList())
                    if (diffs.isEmpty()) return@forEach
                    val previous = snapshot?.takeUnless { it.undone }?.changes.orEmpty()
                    val changes = mergeWorkspaceTurnChanges(
                        previous = previous,
                        entries = emptyList(),
                        observed = emptyMap(),
                        diffs = diffs,
                        basePath = project.basePath,
                    )
                    if (changes.isEmpty()) return@forEach
                    repaired[ordinal] = TurnChangeSnapshot(
                        changes = changes,
                        fromTools = snapshot?.fromTools == true,
                        undone = snapshot?.undone == true,
                    )
                }
            }
            promptMessageIds(completedCards).forEach { (ordinal, messageId) ->
                val branchId = controller.fileLedger.activeBranchId()
                val previous = repaired[ordinal]
                val view = controller.fileLedger.projectTurnView(branchId, messageId)
                if (!view.ledgerBacked) return@forEach
                repaired[ordinal] = TurnChangeSnapshot(
                    changes = view.changes,
                    fromTools = true,
                    undone = view.undone
                        ?: previous?.undone == true,
                )
            }
            if (repaired == persisted) return@executeOnPooledThread
            // A card recorded or reverted while the reconstruction ran is newer
            // than this repair; the compare-and-swap keeps it intact.
            controller.replaceTurnChangesIfUnchanged(persisted, repaired)
        }
    }

    private fun promptMessageIds(cards: List<ConversationItem>): Map<Int, String> =
        turnWindows(cards).mapIndexedNotNull { ordinal, window ->
            val prompt = window.firstOrNull() as? ConversationItem.User ?: return@mapIndexedNotNull null
            controller.conversationThread.sourceMessageId(prompt)
                ?.takeIf { it.isNotBlank() }
                ?.let { ordinal to it }
        }.toMap()

    /**
     * Collapsed panel: no live tool-debounce work. Turn completion still takes
     * one read so the conversation footer can show what the turn changed.
     */
    fun setPanelVisible(visible: Boolean) {
        panelVisible = visible
        projectVcs.setConsumerVisible(vcsConsumer, visible)
        if (!visible) {
            forceRefreshPending = false
            debounce.stop()
        } else {
            start()
        }
    }

    fun scheduleRefresh() {
        if (disposed || !panelVisible) return
        onEdt { debounce.restart() }
    }

    private fun onLiveUpdate(update: SessionUpdate) {
        val call = when (update) {
            is SessionUpdate.ToolCall -> LiveCall(update.rawInput, update.rawOutput, update.status)

            is SessionUpdate.ToolCallUpdate ->
                LiveCall(update.rawInput, update.rawOutput, update.status)

            else -> return
        }
        val callId = when (update) {
            is SessionUpdate.ToolCall -> update.toolCallId.value
            is SessionUpdate.ToolCallUpdate -> update.toolCallId.value
            else -> ""
        }
        val terminal = call.status == ToolCallStatus.COMPLETED || call.status == ToolCallStatus.FAILED
        attributionHub.setTurnActive(sessionId, currentTurnId)
        attributionHub.noteToolCall(
            sessionId = sessionId,
            turnId = currentTurnId,
            callId = callId,
            rawInput = call.rawInput,
            terminal = terminal,
            basePath = project.basePath,
        )
        probeToolPaths(callId, call.rawInput, terminal)
        if (call.status == ToolCallStatus.FAILED) return
        // The turn card is captured once when the turn ends. If the edit tool's
        // completion update lands after that single shot, the card saw the tool
        // as still pending and produced nothing. A completed edit is the second
        // and last chance to capture it, so re-arm the capture here as well.
        if (call.status == ToolCallStatus.COMPLETED) {
            val path = AcpToolInputParser.readPath(call.rawInput)
                ?: AcpToolInputParser.readOutputPath(call.rawOutput)
            if (path != null) {
                onEdt { if (!disposed && !turnInProgress()) turnDebounce.restart() }
            }
        }
        // Any tool that reports a path may have touched the worktree; the
        // snapshot decides what actually changed, so this only schedules a read.
        AcpToolInputParser.readPath(call.rawInput)
            ?: AcpToolInputParser.readOutputPath(call.rawOutput)
            ?: return
        // Tool writes can land before the IDE decides whether to emit a VFS
        // event. Invalidate here so [scheduleRefresh] cannot hit a stale entry.
        projectVcs.markToolWriteStale()
        if (filter !in toolWriteFilters) scheduleRefresh()
    }

    private fun probeToolPaths(callId: String, rawInput: Any?, terminal: Boolean) {
        if (callId.isBlank()) return
        if (!terminal) {
            toolPathProbe.start(sessionId, callId, currentTurnId, rawInput, project.basePath)
            return
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            if (disposed) return@executeOnPooledThread
            val changes = toolPathProbe.finish(sessionId, callId)
            if (changes.isEmpty()) return@executeOnPooledThread
            onEdt {
                if (disposed) return@onEdt
                val activeTurnId = currentTurnId
                if (activeTurnId == null && turnInProgress()) return@onEdt
                var recordedLate = false
                changes.forEach { change ->
                    if (change.evidence.turnId != null && activeTurnId != null &&
                        change.evidence.turnId != activeTurnId
                    ) {
                        return@forEach
                    }
                    turnWorkspace.captureBefore(change.path, change.before)
                    turnWorkspace.record(change.path, change.status, listOf(change.evidence))
                    if (activeTurnId == null) recordedLate = true
                    log.debug(
                        "turn-change evidence sessionId=$sessionId turnId=${change.evidence.turnId} " +
                            "callId=${change.evidence.callId} source=${change.evidence.source} " +
                            "confidence=${change.evidence.confidence} basis=${change.evidence.basis} " +
                            "path=${change.path} result=recorded",
                    )
                }
                if (recordedLate && !turnInProgress()) captureTurnChanges()
            }
        }
    }

    private data class LiveCall(val rawInput: Any?, val rawOutput: Any?, val status: ToolCallStatus?)

    /**
     * A prompt round-trip or a server-driven turn is still producing tool calls, so
     * the newest window is that running turn and must not be persisted as a card.
     */
    private fun turnInProgress(): Boolean = controller.isTurnActive || controller.serverTurn

    /**
     * Reads the selected range and derives the change list from it.
     *
     * [force] bypasses the per-range summary cache; the refresh button uses it
     * when an event was missed.
     */
    fun refreshChanges(force: Boolean = false) {
        if (disposed) return
        // 「上一轮」is the store's own per-turn snapshot: no read, no worktree scan,
        // and the same numbers the turn footer shows (they share this table).
        if (filter == ChangesFilter.LAST_TURN) {
            applyLastTurn()
            return
        }
        // The probe decides which source a worktree range reads; until it lands,
        // wait instead of showing the wrong repository state.
        if (filter.isVcs && vcsAvailable == null) {
            if (force) {
                forceRefreshPending = true
                changesLoading = true
                changesFailed = false
                requestVcsInfo()
                return
            }
            if (vcsProbeFailed) {
                changesLoading = false
                changesFailed = true
                return
            }
            changesLoading = true
            probeVcs()
            return
        }
        // Without Git there is no index, HEAD or history. Those three ranges
        // have no data source at all: show the existing non-Git empty state
        // without issuing `/vcs/diff`.
        if (!changeReadsRepository(filter, vcsAvailable)) {
            changes = emptyList()
            changesBase = null
            changesResolution = null
            activeReadKey = null
            changeState = null
            changeDetailLoading = null
            changeDetailFailed = null
            changesLoaded = true
            changesLoading = false
            changesFailed = false
            return
        }
        if (force && changesRefreshNeedsResolution(filter, activeSelection)) {
            forceRefreshPending = true
            changesLoading = true
            changesFailed = false
            requestVcsInfo()
            return
        }
        if (force) forceRefreshPending = false
        val readiness = changesReadiness(
            filter = filter,
            selection = activeSelection,
            info = vcsInfo,
            branches = vcsPicker.branches,
            branchesLoading = vcsPicker.branchesLoading,
            branchesFailed = vcsPicker.branchesFailed,
        )
        if ((filter == ChangesFilter.COMMITTED || filter == ChangesFilter.BRANCH) && readiness == null) {
            changesLoading = true
            probeVcs()
            return
        }
        if (readiness != null && readiness !is ChangesReadiness.Ready) {
            // Re-resolving refs keeps the last resolved rows visible instead of
            // flashing an empty state until the new OIDs are known.
            if (readiness is ChangesReadiness.BranchesLoading && activeReadKey != null && changes.isNotEmpty()) return
            applyReadNotReady(readiness)
            return
        }
        val key =
            if (readiness is ChangesReadiness.Ready) readiness.key else ChangesReadKey(filter)
        val keyChanged = key != activeReadKey
        if (keyChanged) {
            // Resolved OIDs moved for the active scope: switch key and rows
            // together in one frame.
            clearVisibleForRead()
            activeReadKey = key
            staleRetryKey = null
            staleRetryCount = 0
        }
        changeState = readiness
        // A cached summary is a completed read of this exact immutable key.
        if (!force && key.filter.isVcs) {
            val cached = summaryCache.getWithEpoch(key)
            if (cached != null) {
                val (entry, epoch) = cached
                if (summaryIdentity(key, entry.summary) == SummaryIdentity.Match) {
                    val publishable =
                        cachedSummaryPublishable(
                            stale = entry.stale,
                            keyChanged = keyChanged,
                            worktree = key.filter in worktreeChangeFilters,
                            visible = changes.isNotEmpty(),
                        )
                    if (publishable) {
                        val entries =
                            summaryChangeEntries(entry.summary, alreadySorted = entry.filesSorted)
                        applyDiffSummary(entry.summary, entries)
                    }
                    if (!entry.stale) {
                        changesLoading = false
                        changesFailed = false
                        if (entry.countsPending) {
                            changeCountsLoading = true
                            requestChangeCounts(key, entry.summary.resolution, epoch, diffGeneration.get())
                        }
                        return
                    }
                    if (publishable) changesStale = true
                }
            }
        }
        val request = diffGeneration.incrementAndGet()
        changesLoading = true
        changesFailed = false
        changeCountsLoading = false
        val selected = filter
        val fromSession = changeUsesSessionFallback(selected, vcsAvailable)
        if (force && selected.isVcs) {
            if (selected == ChangesFilter.COMMITTED || selected == ChangesFilter.BRANCH) {
                summaryCache.markKeyStale(key)
            } else {
                summaryCache.markStale(selected)
            }
            if (changes.isNotEmpty()) changesStale = true
        }
        val summaryEpoch = summaryCache.epoch(selected)
        val query = selectionFor(key)
        ApplicationManager.getApplication().executeOnPooledThread {
            // Without git there is no index, so "uncommitted" and "unstaged" both
            // describe everything this session modified that still differs on disk.
            // Read directly from FileChangeLedger with zero wasted HTTP calls.
            val rawSummary = if (!fromSession) {
                runCatching {
                    service.vcsDiffSummary(
                        selected.vcsMode!!,
                        counts = "deferred",
                        commitOid = query.commitOid,
                        sourceOid = query.sourceOid,
                        targetOid = query.targetOid,
                    )
                }
                    .onFailure { log.debug("panel: ${selected.name} diff summary read failed", it) }
                    .getOrNull()
            } else {
                null
            }
            val summary = rawSummary?.let { value ->
                val sorted = value.files.sortedBy { it.path }
                if (sorted == value.files) value else value.copy(files = sorted)
            }
            val summaryEntries = summary?.let { summaryChangeEntries(it, alreadySorted = true) }
            val nonGitEntries = if (fromSession) {
                runCatching { controller.fileLedger.projectSessionLiveChanges() }
                    .onFailure { log.debug("panel: ${selected.name} ledger live projection failed", it) }
                    .getOrNull()
            } else {
                null
            }
            val failed = if (fromSession) nonGitEntries == null else summary == null
            onEdt {
                if (request != diffGeneration.get() || activeReadKey != key || selected != filter) return@onEdt
                val invalidated = selected.isVcs && summaryCache.epoch(selected) != summaryEpoch
                if (invalidated) {
                    changesLoading = true
                    changesFailed = false
                    scheduleRefresh()
                } else if (failed) {
                    changesLoading = false
                    changesFailed = true
                    changesStale = changes.isNotEmpty()
                    changeCountsLoading = false
                    changeDetailLoading = null
                    if (changesStale) changeDetailEpoch++
                } else {
                    changesLoading = false
                    changesFailed = false
                    if (summary != null) {
                        when (summaryIdentity(key, summary)) {
                            SummaryIdentity.Invalid -> {
                                changesLoading = false
                                changesFailed = true
                                changesStale = changes.isNotEmpty()
                                changeCountsLoading = false
                                changeDetailLoading = null
                                if (changesStale) changeDetailEpoch++
                            }

                            SummaryIdentity.Stale -> {
                                // HEAD or the selected branch moved between
                                // resolution and the answer; re-resolve, do not
                                // apply text for the wrong commits.
                                val sameKey = staleRetryKey == key
                                if (sameKey && staleRetryCount >= MAX_STALE_RETRIES) {
                                    // Persistent mismatch: an explicit state, not
                                    // an endless loading loop.
                                    staleRetryKey = null
                                    staleRetryCount = 0
                                    changesLoading = false
                                    changesFailed = true
                                    changesStale = changes.isNotEmpty()
                                    changeCountsLoading = false
                                    changeDetailLoading = null
                                    if (changesStale) changeDetailEpoch++
                                } else {
                                    staleRetryKey = key
                                    staleRetryCount = if (sameKey) staleRetryCount + 1 else 1
                                    changesLoading = true
                                    changeState = null
                                    if (selected == ChangesFilter.BRANCH) {
                                        vcsPicker.invalidateBranches()
                                        vcsPicker.loadBranches(force = true)
                                    } else {
                                        requestVcsInfo()
                                    }
                                }
                            }

                            SummaryIdentity.Match -> {
                                staleRetryKey = null
                                staleRetryCount = 0
                                if (selected.isVcs && summary.files.isNotEmpty()) projectVcs.confirmGitAvailable()
                                if (
                                    summaryCache.putIfCurrent(
                                        key,
                                        summaryEpoch,
                                        summary,
                                        filesSorted = true,
                                    )
                                ) {
                                    val invalidateDetails = changesStale
                                    applyDiffSummary(
                                        summary,
                                        summaryEntries.orEmpty(),
                                        invalidateDetails = invalidateDetails,
                                    )
                                    changesStale = false
                                    changeCountsLoading = summary.counts == "deferred"
                                    if (summary.counts == "deferred") {
                                        requestChangeCounts(key, summary.resolution, summaryEpoch, request)
                                    }
                                } else {
                                    changesLoading = true
                                    changesFailed = false
                                    scheduleRefresh()
                                }
                            }
                        }
                    } else {
                        changes = nonGitEntries.orEmpty()
                        changesLoaded = true
                        changesStale = false
                        changeCountsLoading = false
                    }
                }
            }
        }
    }

    /** Drops visible rows without touching caches when the resolved key moves. */
    private fun clearVisibleForRead() {
        changes = emptyList()
        changesBase = null
        changesResolution = null
        changeDetailLoading = null
        changeDetailFailed = null
        changesLoaded = false
        changesStale = false
        changeCountsLoading = false
        detailGeneration.incrementAndGet()
        changeDetailEpoch++
    }

    /** Presents a pre-read selection state instead of a spinner or a request. */
    private fun applyReadNotReady(readiness: ChangesReadiness) {
        if (readiness == ChangesReadiness.BranchesLoading) {
            if (!vcsPicker.branchesLoading && !vcsPicker.branchesLoaded) vcsPicker.loadBranches()
        }
        activeReadKey = null
        changes = emptyList()
        changesBase = null
        changesResolution = null
        changeDetailLoading = null
        changeDetailFailed = null
        changesLoaded = true
        changesLoading = false
        changesFailed = false
        changesStale = false
        changeCountsLoading = false
        changeState = readiness
        detailGeneration.incrementAndGet()
        changeDetailEpoch++
    }

    /**
     * Publishes the newest turn that actually changed something: an aggregate over
     * that turn's own edit records, not a difference against a cursor.
     *
     * The previous implementation read [turnChangesByPromptOrdinal], whose entries
     * are deltas against a rolling baseline. That baseline is advanced by any read
     * — opening the panel mid-turn is enough — so files created before the panel
     * opened were dropped from the turn that created them (a turn that added two
     * files reported one). A message window cannot drift: it only depends on which
     * prompt the turn belongs to.
     *
     * A turn that changed nothing (a question, a read-only review) is skipped, so
     * 「上一轮」keeps showing the last turn that did produce files.
     */
    private fun applyLastTurn() {
        val cards = controller.conversationThread.items().toList()
        val active = controller.isTurnActive
        val snapshots = turnChangesByPromptOrdinal
        val request = diffGeneration.incrementAndGet()
        changesLoading = true
        ApplicationManager.getApplication().executeOnPooledThread {
            val entries = lastChangedTurnChangeEntries(cards, active, snapshots)
            onEdt {
                if (disposed || request != diffGeneration.get()) return@onEdt
                changes = entries
                changesLoaded = true
                changesFailed = false
                changesLoading = false
            }
        }
    }

    /** Applies the backend summary without rebuilding diff text or counts. */
    private fun applyDiffSummary(
        summary: DevEcoHttpApi.VcsDiffSummary,
        preparedEntries: List<ChangeEntry>,
        invalidateDetails: Boolean = false,
    ) {
        val applied =
            applySummaryToEntries(changes, changesBase, changesResolution, summary, preparedEntries)
        if (!applied.materialChange && !invalidateDetails) {
            changes = applied.entries
            changesBase = summary.base
            changesResolution = summary.resolution
            changesLoaded = true
            return
        }
        detailGeneration.incrementAndGet()
        changeDetailEpoch++
        changesBase = summary.base
        changesResolution = summary.resolution
        changeDetailLoading = null
        changeDetailFailed = null
        changes =
            if (invalidateDetails) {
                applied.entries.map { it.copy(beforeText = null, afterText = null) }
            } else {
                applied.entries
            }
        changesLoaded = true
    }

    private fun requestChangeCounts(
        key: ChangesReadKey,
        resolution: DevEcoHttpApi.VcsResolution?,
        summaryEpoch: Long,
        summaryRequest: Long,
    ) {
        val query = selectionFor(key)
        ApplicationManager.getApplication().executeOnPooledThread {
            val counts = runCatching {
                service.vcsDiffSummary(
                    key.filter.vcsMode!!,
                    counts = "only",
                    commitOid = query.commitOid,
                    sourceOid = query.sourceOid,
                    targetOid = query.targetOid,
                )
            }
                .onFailure { log.debug("panel: ${key.filter.name} diff counts read failed", it) }
                .getOrNull()
            onEdt {
                if (disposed || summaryRequest != diffGeneration.get() || key != activeReadKey ||
                    key.filter != filter
                ) {
                    return@onEdt
                }
                changeCountsLoading = false
                if (!key.filter.isVcs || summaryCache.epoch(key.filter) != summaryEpoch) {
                    return@onEdt
                }
                // Late counts only land for the exact base and resolution that
                // were framed when this request started.
                if (changesResolution != resolution || changesBase != counts?.base) return@onEdt
                if (!countsMatchIdentity(key, changesBase, resolution, counts)) return@onEdt
                val complete = counts ?: return@onEdt
                if (summaryCache.applyCountsIfCurrent(key, summaryEpoch, complete.files)) {
                    summaryCache.settleCountsIfCurrent(key, summaryEpoch)
                }
                changes = applyCountChanges(changes, complete.files)
            }
        }
    }

    /** Reads or reuses one bounded, data-versioned full-context patch. */
    fun requestChangeDetail(path: String) {
        val key = activeReadKey ?: return
        if (disposed || !key.filter.isVcs || vcsAvailable == false) return
        // A summary refresh invalidates the in-flight generation and bumps
        // [changeDetailEpoch]; the view retries on that epoch. This guard only
        // keeps a duplicate selection event from starting a second read while
        // the first one is still in flight.
        if (changeDetailLoading == path) return
        val entry = changes.firstOrNull { it.path == path } ?: return
        if (!entry.needsDetailRead()) return
        val selected = key.filter
        val selectedEpoch = summaryCache.epoch(selected)
        val cached = detailCache.get(key, path, selectedEpoch)
        if (cached != null) {
            applyChangeDetail(path, cached)
            return
        }
        val resolution = changesResolution
        val query = selectionFor(key)
        val request = detailGeneration.incrementAndGet()
        changeDetailLoading = path
        changeDetailFailed = null
        ApplicationManager.getApplication().executeOnPooledThread {
            val diff = runCatching {
                service.vcsFileDiff(
                    selected.vcsMode!!,
                    path,
                    commitOid = query.commitOid,
                    sourceOid = query.sourceOid,
                    targetOid = query.targetOid,
                )
            }
                .onFailure { log.debug("panel: ${selected.name} detail read failed for $path", it) }
                .getOrNull()
                ?.firstOrNull()
            onEdt {
                if (disposed || request != detailGeneration.get() || activeReadKey != key || selected != filter) {
                    return@onEdt
                }
                if (changesResolution != resolution) return@onEdt
                if (summaryCache.epoch(selected) != selectedEpoch) {
                    if (changeDetailLoading == path) changeDetailLoading = null
                    return@onEdt
                }
                changeDetailLoading = null
                if (diff == null) {
                    changeDetailFailed = path
                    return@onEdt
                }
                detailCache.put(key, path, selectedEpoch, diff)
                summaryCache.applyCountsIfCurrent(key, selectedEpoch, listOf(diff))
                applyChangeDetail(path, diff)
            }
        }
    }

    private fun applyChangeDetail(path: String, diff: DevEcoHttpApi.FileEditDiff) {
        changes =
            changes.map { current ->
                if (current.path == path) current.withDetail(diff) else current
            }
    }

    /**
     * Publishes what the turn that just finished changed, computed from that
     * turn's own messages (see [turnWindowsNewestFirst]).
     *
     * This used to be `current − baseline`, a delta against a cursor that any read
     * advanced — opening the panel mid-turn swallowed the files created before it,
     * so the turn could record an empty card. The empty card is what got persisted,
     * which is why it stayed empty after switching sessions and coming back.
     */
    private fun captureTurnChanges(showCard: Boolean = true) {
        if (disposed) return
        // A settle publishes this after the transcript cleared its active turn, so
        // the newest window is the finished turn. A capture raised while a turn
        // still runs would persist that running turn's half-finished files under
        // its own ordinal, and the persisted entry is never re-validated on undo.
        if (showCard && turnInProgress()) return
        if (!turnInFlight.compareAndSet(false, true)) {
            turnPending.set(true)
            return
        }
        turnChangesLoading = true
        val cards = controller.conversationThread.items().toList()
        val persisted = turnChangesByPromptOrdinal
        val lastOrdinal = lastCapturedOrdinal
        ApplicationManager.getApplication().executeOnPooledThread {
            val expected = controller.loadTurnChanges()
            // At this point the newest prompt is the turn that just finished.
            val window = turnWindowsNewestFirst(cards, turnActive = false).firstOrNull().orEmpty()
            val entries = toolChangeEntries(window).map { it.copy(path = panelPath(project.basePath, it.path)) }
            val promptOrdinal = cards.count { (it as? ConversationItem.User)?.internalOnly == false } - 1
            val ownsCard = showCard && promptOrdinal >= 0
            val messageId = if (ownsCard) promptMessageIds(cards)[promptOrdinal] else null
            val ledgerView = if (ownsCard && !messageId.isNullOrBlank()) {
                val branchId = controller.fileLedger.activeBranchId()
                controller.fileLedger.settleTurn(branchId, messageId)
                controller.fileLedger.projectTurnView(branchId, messageId)
            } else {
                null
            }
            val ledgerBacked = ledgerView?.ledgerBacked == true
            // A capture that lands after the same turn (the tool-debounce pass)
            // must keep files this pass no longer sees. A different turn owns a
            // fresh card, so stale entries never leak into it.
            val previous = if (ownsCard && lastOrdinal == promptOrdinal) {
                persisted[promptOrdinal]?.takeUnless { it.undone }?.changes.orEmpty()
            } else {
                emptyList()
            }
            val diffs = if (ownsCard) {
                if (ledgerBacked || messageId.isNullOrBlank()) {
                    emptyList()
                } else {
                    runCatching { service.sessionTurnDiff(sessionId, messageId) }
                        .onFailure {
                            log.debug("Turn diff capture repair failed for $sessionId/$messageId", it)
                        }
                        .getOrDefault(emptyList())
                }
            } else {
                emptyList()
            }
            val observed = if (ownsCard) turnWorkspace.drain() else emptyMap()
            val changes = if (ledgerBacked) {
                ledgerView.changes
            } else if (showCard) {
                // A live turn is card-visible only when complete before/after
                // versions were committed to the ledger. Unmanaged VFS or turn
                // diff observations remain available to historical display only.
                emptyList()
            } else {
                mergeWorkspaceTurnChanges(
                    previous = previous,
                    entries = entries,
                    observed = observed,
                    diffs = diffs,
                    basePath = project.basePath,
                )
            }
            if (ChangeCardLog.enabled()) {
                log.info(
                    "[change-card] panel-card session=$sessionId message=$messageId ordinal=$promptOrdinal " +
                        "show=$showCard owns=$ownsCard ledger=$ledgerBacked changes=${changes.size}",
                )
            }
            changes.forEach { change ->
                val strongest = change.strongestEvidence
                if (ChangeCardLog.enabled()) {
                    log.info(
                        "turn-change committed sessionId=$sessionId " +
                            "turnId=${currentTurnId ?: "completed-$promptOrdinal"} " +
                            "callId=${strongest?.callId} source=${strongest?.source} " +
                            "confidence=${strongest?.confidence} basis=${strongest?.basis} " +
                            "path=${change.path} result=card-entry",
                    )
                }
            }
            val snapshot = TurnChangeSnapshot(
                changes = changes,
                fromTools = ledgerBacked || entries.isNotEmpty() || observed.isNotEmpty() || diffs.isNotEmpty(),
            )
            onEdt {
                if (showCard && promptOrdinal >= 0) lastCapturedOrdinal = promptOrdinal
                turnChangesLoading = false
                turnChanges = snapshot.changes
                turnChangesFromTools = snapshot.fromTools
                if (showCard) {
                    if (promptOrdinal >= 0 && turnChangesByPromptOrdinal[promptOrdinal]?.undone != true) {
                        turnChangesByPromptOrdinal = turnChangesByPromptOrdinal + (promptOrdinal to snapshot)
                        val generation = turnChangePersistGeneration.get()
                        ApplicationManager.getApplication().executeOnPooledThread {
                            if (generation != turnChangePersistGeneration.get()) return@executeOnPooledThread
                            controller.storeTurnChangeSnapshotIfUnchanged(expected, promptOrdinal, snapshot)
                        }
                    }
                }
                if (panelVisible && filter == ChangesFilter.LAST_TURN) {
                    applyLastTurn()
                }
                artifacts.refreshIfActive()
                turnInFlight.set(false)
                if (turnPending.compareAndSet(true, false)) captureTurnChanges(showCard)
            }
        }
    }

    /**
     * An edit truncated or restored the persisted snapshots behind this store.
     * Reload before the next capture persists the whole map, or the removed
     * turns would come back as phantom undo data.
     */
    private fun reloadTurnChangesFromStorage() {
        if (disposed) return
        // A capture that started before the edit must not write the old map back
        // after the controller already truncated it.
        turnChangePersistGeneration.incrementAndGet()
        val loaded = runCatching { SessionStorage.loadTurnChanges(project, sessionId) }.getOrNull() ?: return
        if (loaded == turnChangesByPromptOrdinal) return
        turnChangesByPromptOrdinal = loaded
        if (panelVisible) refreshChanges()
        artifacts.refreshIfActive()
    }

    // Same dispatch convention as SessionController.updateUi (plain invokeLater,
    // default modality). The extra `disposed` guard is needed because this store
    // dies with the panel host, well before the project does.
    private fun onEdt(action: () -> Unit) = ApplicationManager.getApplication().invokeLater {
        if (!disposed && !project.isDisposed) action()
    }

    override fun dispose() {
        if (disposed) return
        disposed = true
        attributionHub.setTurnActive(sessionId, null)
        attributionHub.releaseSession(sessionId)
        toolPathProbe.discardSession(sessionId)
        WorkspaceChangeAttributionRegistry.release(project.basePath, attributionHub)
        artifacts.dispose()
        projectVcs.unregister(vcsConsumer)
        debounce.stop()
        turnDebounce.stop()
        diffGeneration.incrementAndGet()
        service.removeSessionListener(sessionListener)
        service.removeOnRunningChanged(runningListener)
        service.removeOnSessionDone(doneListener)
        service.removeServerTurnDoneListener(serverTurnDoneListener)
        controller.removeTurnChangesStorageListener(turnChangesStorageListener)
        runCatching { VirtualFileManager.getInstance().removeVirtualFileListener(vfsListener) }
    }
}

internal data class TurnChangeSnapshot(
    val changes: List<ChangeEntry>,
    val fromTools: Boolean,
    /** The turn's files were rolled back; [changes] remains for the card. */
    val undone: Boolean = false,
)
