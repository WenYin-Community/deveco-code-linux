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
import org.deveco.code.acp.AcpClientService
import org.deveco.code.acp.AcpSessionUpdate
import org.deveco.code.acp.AcpToolInputParser
import org.deveco.code.acp.DevEcoHttpApi
import org.deveco.code.session.SessionController
import org.deveco.code.session.SessionStorage
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.status
import org.deveco.code.session.tool.ToolEditTracker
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

    /** False until a session-scope read succeeded, so the empty state stays honest. */
    var changesLoaded by mutableStateOf(false)
        private set

    /**
     * True when the latest read failed. Distinct from "no changes" (§9.4):
     * the list below it is whatever the last good read returned and may be stale.
     */
    var changesFailed by mutableStateOf(false)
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

    private var disposed = false
    private val diffInFlight = AtomicBoolean(false)
    private val vcsProbeInFlight = AtomicBoolean(false)
    private val diffGeneration = AtomicLong(0)

    // A refresh asked for while one is in flight must not be dropped: the
    // debounce fires again once the current read lands (§9.2).
    private val diffPending = AtomicBoolean(false)
    private val turnInFlight = AtomicBoolean(false)
    private val turnPending = AtomicBoolean(false)
    private val turnChangePersistGeneration = AtomicLong(0)
    private var panelVisible = false

    /** The attach-time card pass ran; [primeTurnTracking] is a no-op afterwards. */
    private var primedTurnCard = false

    private val debounce = Timer(PanelMetrics.REFRESH_DEBOUNCE_MS.toInt()) { refreshChanges() }.apply {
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
            onEdt { if (!disposed) turnDebounce.restart() }
        }
    }
    private val turnChangesUndoListener: (Int) -> Unit = { ordinal ->
        onEdt { if (!disposed) markTurnChangesUndone(ordinal) }
    }

    init {
        turnChangesByPromptOrdinal = SessionStorage.loadTurnChanges(project, sessionId)
        service.addSessionListener(sessionListener)
        service.addOnRunningChanged(runningListener)
        service.addOnSessionDone(doneListener)
        controller.addTurnChangesUndoListener(turnChangesUndoListener)
    }

    /** First paint of a view; events keep it fresh afterwards. */
    fun start() {
        if (panelVisible) refreshChanges()
        probeVcs()
        // Second chance for the cards: the messages are loaded by now.
        backfillTurnCards()
    }

    /**
     * One read per store: it decides whether 「未提交 / 未暂存」read the repository
     * or the session records. Failure keeps [vcsAvailable] null, and the store then
     * reads the repository anyway — a wrong guess shows an empty list, never a
     * disabled entry.
     */
    private fun probeVcs() {
        if (vcsAvailable != null) return
        // One probe at a time: a range switch while it is in flight must not
        // queue a second request.
        if (!vcsProbeInFlight.compareAndSet(false, true)) return
        ApplicationManager.getApplication().executeOnPooledThread {
            val available = runCatching { service.vcsHasWorktree() }.getOrNull()
            vcsProbeInFlight.set(false)
            if (available == null) return@executeOnPooledThread
            onEdt {
                if (disposed) return@onEdt
                vcsAvailable = available
                // A read that was waiting for this answer can run now.
                if (panelVisible) refreshChanges()
            }
        }
    }

    /** Switches the listed range; clears the previous list so no stale rows stay. */
    fun selectFilter(next: ChangesFilter) {
        // The store loads the current range on its own (start/refresh); only a
        // real change resets the list and reads again.
        if (next == filter) return
        filter = next
        changes = emptyList()
        changesLoaded = false
        changesFailed = false
        if (panelVisible) refreshChanges()
        probeVcs()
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
        val persisted = turnChangesByPromptOrdinal
        ApplicationManager.getApplication().executeOnPooledThread {
            val reconstructed = reconstructTurnChangeSnapshots(cards, project.basePath)
            val repaired = LinkedHashMap(
                mergeReconstructedTurnChanges(persisted, reconstructed, project.basePath),
            )
            // Replayed tool items often carry only a hunk. Turn-scoped diff is
            // authoritative for the line counts, so use it only where the
            // snapshot still cannot render a badge.
            promptMessageIds(cards).forEach { (ordinal, messageId) ->
                val snapshot = repaired[ordinal] ?: return@forEach
                if (!snapshot.needsTurnCountRecovery()) return@forEach
                val diffs = runCatching { service.sessionTurnDiff(sessionId, messageId) }
                    .onFailure { log.debug("Turn diff repair failed for $sessionId/$messageId", it) }
                    .getOrDefault(emptyList())
                if (diffs.isEmpty()) return@forEach
                repaired[ordinal] = applyTurnDiffCounts(snapshot, diffs, project.basePath)
            }
            if (repaired == persisted) return@executeOnPooledThread
            onEdt {
                if (disposed) return@onEdt
                // Undo may have landed while the reconstruction was running.
                // Keep a newly recorded card, but allow an old empty undone
                // marker to be healed.
                val current = turnChangesByPromptOrdinal
                val merged = LinkedHashMap(current)
                repaired.forEach { (ordinal, snapshot) ->
                    val live = current[ordinal]
                    if (live != persisted[ordinal]) return@forEach
                    if (live?.undone == true && live.changes.isNotEmpty()) return@forEach
                    merged[ordinal] = snapshot
                }
                if (merged == current) return@onEdt
                turnChangesByPromptOrdinal = merged
                persistTurnChanges(merged)
            }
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
        if (!visible) debounce.stop() else start()
    }

    /**
     * One turn's files were rolled back. The card stays visible with its
     * original file identity, but is marked undone and cannot be submitted
     * again. 「上一轮」is recomputed from the live files by
     * [lastChangedTurnChangeEntries], so it never replays the pre-undo diff.
     */
    private fun markTurnChangesUndone(ordinal: Int) {
        if (ordinal < 0) return
        val existing = turnChangesByPromptOrdinal[ordinal] ?: return
        val next = turnChangesByPromptOrdinal + (ordinal to existing.copy(undone = true))
        turnChangesByPromptOrdinal = next
        persistTurnChanges(next)
        if (panelVisible) refreshChanges()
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
        if (call.status == ToolCallStatus.FAILED) return
        // The turn card is captured once when the turn ends. If the edit tool's
        // completion update lands after that single shot, the card saw the tool
        // as still pending and produced nothing. A completed edit is the second
        // and last chance to capture it, so re-arm the capture here as well.
        if (call.status == ToolCallStatus.COMPLETED) {
            val path = AcpToolInputParser.readPath(call.rawInput)
                ?: AcpToolInputParser.readOutputPath(call.rawOutput)
            if (path != null) {
                onEdt { if (!disposed) turnDebounce.restart() }
            }
        }
        // Any tool that reports a path may have touched the worktree; the
        // snapshot decides what actually changed, so this only schedules a read.
        AcpToolInputParser.readPath(call.rawInput)
            ?: AcpToolInputParser.readOutputPath(call.rawOutput)
            ?: return
        scheduleRefresh()
    }

    private data class LiveCall(val rawInput: Any?, val rawOutput: Any?, val status: ToolCallStatus?)

    /** Reads the selected range and derives the change list from it. */
    fun refreshChanges() {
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
            changesLoading = true
            probeVcs()
            return
        }
        // 「已暂存 / 已提交 / 分支」need the index or the history, which a project
        // without git does not have: they simply list nothing. No entry is ever
        // disabled and there is no "initialise a repository" detour.
        if (!diffInFlight.compareAndSet(false, true)) {
            diffPending.set(true)
            return
        }
        val request = diffGeneration.incrementAndGet()
        changesLoading = true
        changesFailed = false
        // Tool cards are Compose state: read them here on the EDT, then let the
        // pooled thread do only the HTTP reads and the diff arithmetic.
        val cards = controller.conversationThread.items().toList()
        val turnSnapshots = turnChangesByPromptOrdinal
        val selected = filter
        ApplicationManager.getApplication().executeOnPooledThread {
            // Without git there is no index, so "uncommitted" and "unstaged" both
            // describe everything the worktree holds since the session started;
            // they read the session window (with the edit-record fallback when the
            // worktree was never snapshotted). With git they read the repository.
            val fromSession = selected.sessionFallback && vcsAvailable == false
            val diffs = runCatching {
                if (fromSession) service.sessionScopeDiff(sessionId) else service.vcsDiff(selected.vcsMode!!)
            }
                .onFailure { log.debug("panel: ${selected.name} diff read failed", it) }
                .getOrNull()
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
                changesLoading = false
                if (request != diffGeneration.get()) return@onEdt
                if (diffs == null) {
                    changesFailed = true
                    return@onEdt
                }
                // A non-empty repository read proves the repository exists (covers
                // a detached HEAD, where /vcs reports no branch).
                if (selected.isVcs && !fromSession && diffs.isNotEmpty()) vcsAvailable = true
                applyDiff(diffs, fallback)
            }
            diffInFlight.set(false)
            if (diffPending.compareAndSet(true, false)) refreshChanges()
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
            val entries = lastChangedTurnChangeEntries(cards, active, snapshots, project.basePath)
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
        changes = changeEntries(diffs, fallback)
        changesLoaded = true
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
        if (!turnInFlight.compareAndSet(false, true)) {
            turnPending.set(true)
            return
        }
        turnChangesLoading = true
        val cards = controller.conversationThread.items().toList()
        ApplicationManager.getApplication().executeOnPooledThread {
            // At this point the newest prompt is the turn that just finished.
            val window = turnWindowsNewestFirst(cards, turnActive = false).firstOrNull().orEmpty()
            val entries = toolChangeEntries(window).map { it.copy(path = panelPath(project.basePath, it.path)) }
            onEdt {
                turnChangesLoading = false
                turnChanges = entries
                turnChangesFromTools = entries.isNotEmpty()
                if (showCard) {
                    val promptOrdinal = cards.count { (it as? ConversationItem.User)?.internalOnly == false } - 1
                    if (promptOrdinal >= 0 && turnChangesByPromptOrdinal[promptOrdinal]?.undone != true) {
                        turnChangesByPromptOrdinal = turnChangesByPromptOrdinal + (
                            promptOrdinal to TurnChangeSnapshot(entries, turnChangesFromTools)
                            )
                        persistTurnChanges(turnChangesByPromptOrdinal)
                    }
                }
                turnInFlight.set(false)
                if (turnPending.compareAndSet(true, false)) captureTurnChanges(showCard)
            }
        }
    }

    private fun changeEntries(
        diffs: List<DevEcoHttpApi.FileEditDiff>,
        fallback: List<ChangeEntry>,
    ): List<ChangeEntry> {
        if (fallback.isNotEmpty()) return fallback.sortedBy { it.path }
        return diffs.map { diff ->
            val counts = effectiveDiffCounts(diff)
            ChangeEntry(
                path = diff.path,
                status = when (diff.status) {
                    "added" -> ChangeStatus.ADDED
                    "deleted" -> ChangeStatus.DELETED
                    else -> ChangeStatus.MODIFIED
                },
                additions = counts[0],
                deletions = counts[1],
                beforeText = diff.beforeText,
                afterText = diff.afterText,
            )
        }.sortedBy { it.path }
    }

    private fun persistTurnChanges(changes: Map<Int, TurnChangeSnapshot>) {
        val generation = turnChangePersistGeneration.incrementAndGet()
        ApplicationManager.getApplication().executeOnPooledThread {
            if (generation != turnChangePersistGeneration.get()) return@executeOnPooledThread
            runCatching { SessionStorage.saveTurnChanges(project, sessionId, changes) }
                .onFailure { log.warn("Failed to persist turn changes for $sessionId", it) }
        }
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
        debounce.stop()
        turnDebounce.stop()
        diffGeneration.incrementAndGet()
        service.removeSessionListener(sessionListener)
        service.removeOnRunningChanged(runningListener)
        service.removeOnSessionDone(doneListener)
        controller.removeTurnChangesUndoListener(turnChangesUndoListener)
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
