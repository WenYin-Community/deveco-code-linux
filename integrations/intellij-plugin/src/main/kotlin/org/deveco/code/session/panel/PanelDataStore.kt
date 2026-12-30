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
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vcs.BranchChangeListener
import com.intellij.openapi.vcs.changes.ChangeListListener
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
import org.deveco.code.session.tool.ToolEditTracker
import org.deveco.code.session.turn.TurnEvent
import org.deveco.code.session.turn.TurnEventListener
import org.deveco.code.session.turn.subscribeTurnEvents
import org.deveco.code.util.TextFileSnapshot
import org.deveco.code.util.readTextFileSnapshot
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.swing.Timer

/**
 * Session-scoped data behind the changes view. One store per bound session,
 * registered in the panel host's Disposer subtree: [dispose] removes every
 * listener and stops the debounce timer, so a collapsed panel leaves no
 * refresh work behind (§15.3 — no polling anywhere).
 *
 * Changes read the backend's session-scope diff (§9.1), falling back to
 * the conversation's own edit records when the backend has no snapshot (non-git
 * project). Browser, terminal and side chat own their own state; subagent list,
 * detail, transcript and stop actions are owned by SessionController rather than
 * this extension-panel store. All state writes happen on the EDT, all HTTP on
 * pooled threads.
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

    /** Branch range base reported by the backend; null for non-VCS ranges. */
    var changesBase by mutableStateOf<DevEcoHttpApi.VcsBase?>(null)
        private set

    var branchBaseRef by mutableStateOf<String?>(null)
        private set
    var vcsBaseOptions by mutableStateOf<List<DevEcoHttpApi.VcsBaseOption>>(emptyList())
        private set
    var vcsBaseOptionsFailed by mutableStateOf(false)
        private set
    var vcsBaseOptionsLoading by mutableStateOf(false)
        private set
    var vcsBaseOptionsLoaded by mutableStateOf(false)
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

    /**
     * Whether this project is a git worktree; null until the first probe lands.
     * It only picks the source for 「未提交 / 未暂存」— no entry is disabled by it.
     */
    var vcsAvailable by mutableStateOf<Boolean?>(null)
        private set

    /** Branch/default-branch identity; null until the probe succeeds. */
    var vcsInfo by mutableStateOf<DevEcoHttpApi.VcsInfo?>(null)
        private set

    /** True when `/vcs` itself failed; distinct from "not a git worktree". */
    var vcsProbeFailed by mutableStateOf(false)
        private set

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
        project = project,
        service = service,
        sessionId = sessionId,
        log = log,
        cards = { controller.conversationThread.items().toList() },
        turnSnapshots = { turnChangesByPromptOrdinal },
        historyLoading = { controller.sessionLoading },
        vcsAvailable = { vcsAvailable },
    )

    private var disposed = false
    private val vcsProbeInFlight = AtomicBoolean(false)
    private val diffGeneration = AtomicLong(0)
    private val detailGeneration = AtomicLong(0)
    private val baseOptionsGeneration = AtomicLong(0)

    // Latest summary per VCS range, guarded by a per-range invalidation epoch.
    // Never persisted and never given a TTL.
    private val summaryCache = ChangesSummaryCache()
    private val detailCache = ChangesDetailCache()
    private val vcsProbePending = AtomicBoolean(false)
    private val turnInFlight = AtomicBoolean(false)
    private val turnPending = AtomicBoolean(false)
    private val turnChangePersistGeneration = AtomicLong(0)
    private val turnWorkspace = TurnWorkspaceObserver()
    private var lastCapturedOrdinal = -1
    private var panelVisible = false
    private var vcsRefreshPending = false
    private var vcsBaseOptionsReloadPending = false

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
    private val vcsDebounce = Timer(PanelMetrics.REFRESH_DEBOUNCE_MS.toInt()) {
        if (disposed) return@Timer
        if (!panelVisible) {
            vcsRefreshPending = true
            return@Timer
        }
        refreshVcsInfo()
    }.apply {
        isRepeats = false
    }

    private val sessionListener: (AcpSessionUpdate) -> Unit = { notification ->
        if (notification.sessionId.value == sessionId) onLiveUpdate(notification.update)
    }
    private val runningListener: () -> Unit = { scheduleRefresh() }
    private val vcsUpdatedListener: () -> Unit = {
        if (!disposed) refreshVcsViews()
    }
    private val vcsIndexUpdatedListener: () -> Unit = {
        if (!disposed) refreshVcsIndexViews()
    }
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
    private val projectRoot = project.basePath?.replace('\\', '/')?.trimEnd('/')
    private val attributionHub = WorkspaceChangeAttributionRegistry.acquire(project.basePath)
    private val toolPathProbe = ToolPathProbe()

    @Volatile
    private var currentTurnId: String? = null

    // IDE-side VCS changes (stage/unstage/commit/branch) and raw VFS changes
    // (manual edits, .git/index, .git/HEAD) both invalidate the selected range.
    // The debounce keeps a bulk operation from issuing one request per file.
    private val vfsListener = object : VirtualFileAdapter() {
        override fun beforeContentsChange(event: VirtualFileEvent) {
            captureWorkspaceBefore(event)
        }

        override fun contentsChanged(event: VirtualFileEvent) {
            noteVfsChange(event, ChangeStatus.MODIFIED)
        }

        override fun fileCreated(event: VirtualFileEvent) {
            noteVfsChange(event, ChangeStatus.ADDED)
        }

        override fun fileDeleted(event: VirtualFileEvent) {
            noteVfsChange(event, ChangeStatus.DELETED)
        }

        override fun beforeFileDeletion(event: VirtualFileEvent) {
            captureWorkspaceBefore(event)
        }
    }

    // IDE branch switches do not necessarily surface as a VFS event for the
    // project root, so read the branch identity from the backend as well.
    private val branchChangeListener = object : BranchChangeListener {
        override fun branchWillChange(branchName: String) {}

        override fun branchHasChanged(branchName: String) {
            refreshVcsViews()
        }
    }
    private val changeListListener = object : ChangeListListener {
        override fun changeListUpdateDone() {
            invalidateSummaries(*changeListUpdateFilters.toTypedArray(), clearVisible = false)
            scheduleRefresh()
        }

        override fun changedFileStatusChanged() {
            markSummariesStale(*fileStatusFilters.toTypedArray())
            scheduleRefresh()
        }

        override fun unchangedFileStatusChanged() {
            markSummariesStale(*fileStatusFilters.toTypedArray())
            scheduleRefresh()
        }
    }

    init {
        turnChangesByPromptOrdinal = SessionStorage.loadTurnChanges(project, sessionId)
        service.addSessionListener(sessionListener)
        service.addOnRunningChanged(runningListener)
        service.addOnVcsUpdated(vcsUpdatedListener)
        service.addOnVcsIndexUpdated(vcsIndexUpdatedListener)
        service.addOnSessionDone(doneListener)
        service.addServerTurnDoneListener(serverTurnDoneListener)
        controller.addTurnChangesStorageListener(turnChangesStorageListener)
        runCatching {
            project.messageBus.connect(this).subscribe(ChangeListListener.TOPIC, changeListListener)
        }.onFailure { log.debug("panel: VCS change-list listener unavailable", it) }
        runCatching {
            project.messageBus
                .connect(this)
                .subscribe(BranchChangeListener.VCS_BRANCH_CHANGED, branchChangeListener)
        }.onFailure { log.debug("panel: branch-change listener unavailable", it) }
        runCatching {
            VirtualFileManager.getInstance().addVirtualFileListener(vfsListener, this)
        }.onFailure { log.debug("panel: VFS listener unavailable", it) }
    }

    /** First paint of a view; events keep it fresh afterwards. */
    fun start() {
        if (panelVisible) {
            if (vcsRefreshPending) {
                vcsRefreshPending = false
                refreshVcsInfo()
            }
            refreshChanges()
            artifacts.refreshIfActive()
        }
        probeVcs()
        // Second chance for the cards: the messages are loaded by now.
        backfillTurnCards()
    }

    /**
     * One read per store: it decides whether 「未提交 / 未暂存」read the repository
     * or the session records. A transport failure is surfaced as a retryable
     * error instead of leaving the range spinner running forever.
     */
    private fun probeVcs() {
        if (vcsAvailable != null) return
        requestVcsInfo()
    }

    /** Re-reads branch/default-branch after checkout or ref changes. */
    private fun refreshVcsInfo() {
        if (disposed) return
        requestVcsInfo()
    }

    private fun requestVcsInfo() {
        // One probe at a time: a range switch while it is in flight must not
        // queue a second request.
        if (!vcsProbeInFlight.compareAndSet(false, true)) {
            vcsProbePending.set(true)
            return
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            val info = runCatching { service.vcsInfo() }.getOrNull()
            vcsProbeInFlight.set(false)
            onEdt {
                if (disposed) return@onEdt
                val previous = vcsAvailable
                if (info == null) {
                    // A background refresh failure must not blank a list that is
                    // already showing valid data; only the first probe owns the
                    // retryable error state.
                    if (previous == null) {
                        // A range switch during the probe queues a retry. Keep
                        // the hand-off in the loading state instead of flashing
                        // an error that the queued retry is about to clear.
                        val retryQueued = vcsProbePending.get()
                        vcsProbeFailed = !retryQueued
                        if (filter.isVcs) {
                            if (retryQueued) {
                                changesLoading = true
                                changesFailed = false
                            } else {
                                changesLoading = false
                                changesFailed = true
                            }
                        }
                    }
                } else {
                    val previousInfo = vcsInfo
                    val refsChanged =
                        previousInfo?.branch != info.branch || previousInfo?.defaultBranch != info.defaultBranch
                    if (refsChanged) {
                        invalidateSummaries(*ChangesFilter.entries.filter { it.isVcs }.toTypedArray())
                    }
                    vcsInfo = info
                    if (vcsIdentityChanged(previousInfo, info)) {
                        vcsBaseOptions = emptyList()
                        vcsBaseOptionsFailed = false
                        vcsBaseOptionsLoading = false
                        vcsBaseOptionsLoaded = false
                        baseOptionsGeneration.incrementAndGet()
                    }
                    vcsAvailable = info.isGit
                    vcsProbeFailed = false
                    if (previous != info.isGit && (previous != null || !info.isGit)) {
                        artifacts.refreshIfActive()
                    }
                    if (panelVisible &&
                        (previous == null || previous != info.isGit || (previousInfo != null && refsChanged))
                    ) {
                        refreshChanges()
                    }
                }
                if (vcsProbePending.compareAndSet(true, false)) {
                    requestVcsInfo()
                } else if (vcsBaseOptionsReloadPending && vcsInfo?.isGit == true) {
                    vcsBaseOptionsReloadPending = false
                    loadVcsBaseOptions()
                }
            }
        }
    }

    /** Retry after `/vcs` failed; does not reuse the previous failure. */
    fun retryVcsProbe() {
        if (disposed) return
        invalidateSummaries(*ChangesFilter.entries.filter { it.isVcs }.toTypedArray())
        vcsAvailable = null
        vcsProbeFailed = false
        changesFailed = false
        changesLoading = true
        diffGeneration.incrementAndGet()
        requestVcsInfo()
    }

    private fun noteVfsChange(event: VirtualFileEvent, status: ChangeStatus) {
        val path = event.file.path.replace('\\', '/')
        recordWorkspaceChange(event, path, status)
        val root = projectRoot ?: return
        if (path != root && !path.startsWith("$root/")) return
        val invalidation = changesInvalidation(path) ?: return
        if (!path.contains("/.git/")) {
            val fileIndex = ProjectFileIndex.getInstance(project)
            if (!fileIndex.isInContent(event.file) || fileIndex.isExcluded(event.file)) return
        }
        if (invalidation.refreshVcsInfo) scheduleVcsRefresh()
        if (invalidation.keepStale) {
            markSummariesStale(*invalidation.filters.toTypedArray())
        } else {
            invalidateSummaries(*invalidation.filters.toTypedArray())
        }
        if (panelVisible && filter in invalidation.filters) scheduleRefresh()
    }

    private fun invalidateSummaries(vararg filters: ChangesFilter, clearVisible: Boolean = true) {
        summaryCache.invalidate(*filters)
        if (filter !in filters) return
        changeCountsLoading = false
        if (!clearVisible) {
            if (changes.isNotEmpty()) changesStale = true
            return
        }
        changesStale = false
        changes = emptyList()
        changesBase = null
        changesLoaded = false
        changeDetailLoading = null
        changeDetailFailed = null
        detailGeneration.incrementAndGet()
    }

    private fun markSummariesStale(vararg filters: ChangesFilter) {
        summaryCache.markStale(*filters)
        if (filter in filters && changes.isNotEmpty()) {
            changesStale = true
            changeCountsLoading = false
        }
    }

    private fun refreshVcsViews() {
        invalidateSummaries(*ChangesFilter.entries.filter { it.isVcs }.toTypedArray())
        scheduleVcsRefresh()
        scheduleRefresh()
    }

    /** Coalesces ref bursts and defers the network probe while the panel is hidden. */
    private fun scheduleVcsRefresh() {
        if (disposed) return
        if (!panelVisible) {
            vcsRefreshPending = true
            return
        }
        onEdt {
            if (panelVisible) vcsDebounce.restart() else vcsRefreshPending = true
        }
    }

    private fun refreshVcsIndexViews() {
        markSummariesStale(*fileStatusFilters.toTypedArray())
        if (panelVisible && filter in fileStatusFilters) scheduleRefresh()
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

    /** Switches the listed range, applying a cached snapshot before any read. */
    fun selectFilter(next: ChangesFilter) {
        if (next == filter) return
        filter = next
        val cached = summaryCache.getWithEpoch(next, branchBaseRef)
        changes = emptyList()
        changesBase = null
        changeDetailLoading = null
        changeDetailFailed = null
        changesLoaded = false
        changesFailed = false
        changesStale = false
        changeCountsLoading = false
        vcsProbeFailed = false
        changesLoading = true
        diffGeneration.incrementAndGet()
        detailGeneration.incrementAndGet()
        if (cached != null) {
            val (entry, epoch) = cached
            val details = if (entry.stale) emptyMap() else detailCache.snapshot(next, branchBaseRef, epoch)
            changes = summaryChangeEntries(entry.summary, details)
            changesBase = entry.summary.base
            changesLoaded = true
            changesFailed = false
            changesStale = entry.stale
            changesLoading = entry.stale
            changeCountsLoading = !entry.stale && entry.countsPending && panelVisible
            if (!entry.stale) {
                if (entry.countsPending && panelVisible) {
                    requestChangeCounts(next, branchBaseRef, epoch, diffGeneration.get())
                }
                probeVcs()
                return
            }
        }
        if (panelVisible) refreshChanges(force = cached?.first?.stale == true)
        probeVcs()
    }

    fun selectBranchBase(ref: String?) {
        if (ref == branchBaseRef) return
        branchBaseRef = ref
        if (filter != ChangesFilter.BRANCH) return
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
        if (panelVisible) refreshChanges(force = true)
    }

    fun loadVcsBaseOptions() {
        if (disposed || vcsInfo?.isGit != true) return
        if (vcsProbeInFlight.get()) {
            vcsBaseOptionsReloadPending = true
            return
        }
        val request = baseOptionsGeneration.incrementAndGet()
        vcsBaseOptionsLoading = true
        ApplicationManager.getApplication().executeOnPooledThread {
            val options = runCatching { service.vcsBaseOptions() }.getOrNull()
            onEdt {
                if (disposed || request != baseOptionsGeneration.get()) return@onEdt
                vcsBaseOptionsLoading = false
                if (options == null) {
                    // Keep the last good list; a transient failure must not blank
                    // an open menu and force the user to retry from scratch.
                    vcsBaseOptionsFailed = true
                } else {
                    vcsBaseOptions = options
                    vcsBaseOptionsFailed = false
                    vcsBaseOptionsLoaded = true
                }
            }
        }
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
        if (!visible) {
            if (vcsDebounce.isRunning) {
                vcsRefreshPending = true
                vcsDebounce.stop()
            }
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
        markSummariesStale(*toolWriteFilters.toTypedArray())
        scheduleRefresh()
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
            changeDetailLoading = null
            changeDetailFailed = null
            changesLoaded = true
            changesLoading = false
            changesFailed = false
            return
        }
        // A cached summary is a completed read of this exact range. Only an
        // event or an explicit refresh clears it.
        if (!force && filter.isVcs) {
            val cached = summaryCache.getWithEpoch(filter, branchBaseRef)
            if (cached != null) {
                val (entry, epoch) = cached
                applyDiffSummary(entry.summary)
                if (!entry.stale) {
                    changesLoading = false
                    changesFailed = false
                    if (entry.countsPending) {
                        changeCountsLoading = true
                        requestChangeCounts(filter, branchBaseRef, epoch, diffGeneration.get())
                    }
                    return
                }
                changesStale = true
            }
        }
        val request = diffGeneration.incrementAndGet()
        changesLoading = true
        changesFailed = false
        changeCountsLoading = false
        // Tool cards are Compose state: read them here on the EDT, then let the
        // pooled thread do only the HTTP reads and the diff arithmetic.
        val cards = controller.conversationThread.items().toList()
        val turnSnapshots = turnChangesByPromptOrdinal
        val selected = filter
        val selectedBase = branchBaseRef
        if (force && selected.isVcs) {
            summaryCache.markStale(selected)
            if (changes.isNotEmpty()) changesStale = true
        }
        val summaryEpoch = summaryCache.epoch(selected)
        ApplicationManager.getApplication().executeOnPooledThread {
            // Without git there is no index, so "uncommitted" and "unstaged" both
            // describe everything the worktree holds since the session started;
            // they read the session window (with the edit-record fallback when the
            // worktree was never snapshotted). With git they read the repository.
            val fromSession = changeUsesSessionFallback(selected, vcsAvailable)
            val summary = if (!fromSession) {
                runCatching { service.vcsDiffSummary(selected.vcsMode!!, selectedBase, counts = "deferred") }
                    .onFailure { log.debug("panel: ${selected.name} diff summary read failed", it) }
                    .getOrNull()
            } else {
                null
            }
            val diffs = if (fromSession) {
                runCatching { service.sessionScopeDiff(sessionId) }
                    .onFailure { log.debug("panel: ${selected.name} session diff read failed", it) }
                    .getOrNull()
            } else {
                emptyList()
            }
            val failed = if (fromSession) diffs == null else summary == null
            // Tool records only stand in for the session range: a worktree range
            // has no conversation to rebuild from.
            val fallback = if (fromSession && diffs != null && diffs.isEmpty()) {
                // Compare the session's original files with what is on disk now:
                // tool records alone replay the pre-undo after side.
                liveSessionChangeEntries(cards, turnSnapshots, project.basePath)
            } else {
                emptyList()
            }
            onEdt {
                if (request == diffGeneration.get()) {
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
                            if (selected.isVcs && summary.files.isNotEmpty()) vcsAvailable = true
                            if (summaryCache.putIfCurrent(selected, summaryEpoch, summary, selectedBase)) {
                                val invalidateDetails = changesStale
                                applyDiffSummary(summary, invalidateDetails = invalidateDetails)
                                changesStale = false
                                changeCountsLoading = summary.counts == "deferred"
                                if (summary.counts == "deferred") {
                                    requestChangeCounts(selected, selectedBase, summaryEpoch, request)
                                }
                            } else {
                                changesLoading = true
                                changesFailed = false
                                scheduleRefresh()
                            }
                        } else {
                            applyDiff(diffs.orEmpty(), fallback)
                            changesStale = false
                            changeCountsLoading = false
                        }
                    }
                }
            }
        }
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

    private fun applyDiff(diffs: List<DevEcoHttpApi.FileEditDiff>, fallback: List<ChangeEntry>) {
        // The fallback list is the conversation's own edit records, used only when
        // the backend had no snapshot rows for this worktree (non-git project).
        changes = sessionChangeEntries(diffs, fallback)
        changesLoaded = true
    }

    /**
     * The summary carries counts but no text, so [effectiveDiffCounts] keeps the
     * backend numbers and the list never runs an LCS pass over full files.
     */
    private fun applyDiffSummary(summary: DevEcoHttpApi.VcsDiffSummary, invalidateDetails: Boolean = false) {
        val applied = applySummaryToEntries(changes, changesBase, summary)
        if (!applied.materialChange && !invalidateDetails) {
            changes = applied.entries
            changesLoaded = true
            return
        }
        detailGeneration.incrementAndGet()
        changeDetailEpoch++
        changesBase = summary.base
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
        selected: ChangesFilter,
        selectedBase: String?,
        summaryEpoch: Long,
        summaryRequest: Long,
    ) {
        ApplicationManager.getApplication().executeOnPooledThread {
            val counts = runCatching { service.vcsDiffSummary(selected.vcsMode!!, selectedBase, counts = "only") }
                .onFailure { log.debug("panel: ${selected.name} diff counts read failed", it) }
                .getOrNull()
            onEdt {
                if (disposed || !changeDetailResponseIsCurrent(
                        summaryRequest,
                        diffGeneration.get(),
                        selected,
                        filter,
                        selectedBase,
                        branchBaseRef,
                    )
                ) {
                    return@onEdt
                }
                changeCountsLoading = false
                if (!selected.isVcs ||
                    summaryCache.epoch(selected) != summaryEpoch ||
                    counts?.counts != "complete" ||
                    counts.base != changesBase
                ) {
                    return@onEdt
                }
                if (summaryCache.applyCountsIfCurrent(selected, selectedBase, summaryEpoch, counts.files)) {
                    summaryCache.settleCountsIfCurrent(selected, selectedBase, summaryEpoch)
                }
                changes = applyCountChanges(changes, counts.files)
            }
        }
    }

    /** Reads or reuses one bounded, data-versioned full-context patch. */
    fun requestChangeDetail(path: String) {
        if (disposed || !filter.isVcs || vcsAvailable == false) return
        // A summary refresh invalidates the in-flight generation and bumps
        // [changeDetailEpoch]; the view retries on that epoch. This guard only
        // keeps a duplicate selection event from starting a second read while
        // the first one is still in flight.
        if (changeDetailLoading == path) return
        val entry = changes.firstOrNull { it.path == path } ?: return
        if (!entry.needsDetailRead()) return
        val selected = filter
        val selectedBase = branchBaseRef
        val selectedEpoch = summaryCache.epoch(selected)
        val cached = detailCache.get(selected, selectedBase, path, selectedEpoch)
        if (cached != null) {
            applyChangeDetail(path, cached)
            return
        }
        val request = detailGeneration.incrementAndGet()
        changeDetailLoading = path
        changeDetailFailed = null
        ApplicationManager.getApplication().executeOnPooledThread {
            val diff = runCatching { service.vcsFileDiff(selected.vcsMode!!, path, selectedBase) }
                .onFailure { log.debug("panel: ${selected.name} detail read failed for $path", it) }
                .getOrNull()
                ?.firstOrNull()
            onEdt {
                if (disposed || !changeDetailResponseIsCurrent(
                        request,
                        detailGeneration.get(),
                        selected,
                        filter,
                        selectedBase,
                        branchBaseRef,
                    )
                ) {
                    return@onEdt
                }
                if (summaryCache.epoch(selected) != selectedEpoch) {
                    if (changeDetailLoading == path) changeDetailLoading = null
                    return@onEdt
                }
                changeDetailLoading = null
                if (diff == null) {
                    changeDetailFailed = path
                    return@onEdt
                }
                detailCache.put(selected, selectedBase, path, selectedEpoch, diff)
                summaryCache.applyCountsIfCurrent(selected, selectedBase, selectedEpoch, listOf(diff))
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
        debounce.stop()
        turnDebounce.stop()
        vcsDebounce.stop()
        diffGeneration.incrementAndGet()
        service.removeSessionListener(sessionListener)
        service.removeOnRunningChanged(runningListener)
        service.removeOnVcsUpdated(vcsUpdatedListener)
        service.removeOnVcsIndexUpdated(vcsIndexUpdatedListener)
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

/**
 * Backend counts are already computed from the session's original snapshot to
 * its current workspace. Recompute them only when the patch carries both full
 * sides; a valid zero must stay zero and never be replaced by an older tool
 * card's count.
 */
internal fun effectiveDiffCounts(diff: DevEcoHttpApi.FileEditDiff): IntArray {
    val before = diff.beforeText
    val after = diff.afterText
    if (before != null && after != null) {
        val derived = ToolEditTracker.diffLineCounts(before, after)
        if (derived[0] >= 0 && derived[1] >= 0) return derived
    }
    return intArrayOf(diff.additions, diff.deletions)
}
