package org.deveco.code.session.panel

import com.agentclientprotocol.model.ToolCallStatus
import com.intellij.openapi.diagnostic.Logger
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.deveco.code.acp.AcpToolInputParser
import org.deveco.code.acp.DevEcoHttpApi
import org.deveco.code.session.tool.ToolEditTracker
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.model.conversation.callId
import org.deveco.code.session.model.conversation.displayFileEdits
import org.deveco.code.session.model.conversation.displayPath
import org.deveco.code.session.model.conversation.isFileEdit
import org.deveco.code.session.model.conversation.name
import org.deveco.code.session.model.conversation.normalizeToolName
import org.deveco.code.session.model.conversation.rawInput
import org.deveco.code.session.model.conversation.rawOutput
import org.deveco.code.session.model.conversation.status
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

private val toolChangeLog = Logger.getInstance("org.deveco.code.session.panel.ToolChangeFallback")

/**
 * Change entries rebuilt from the tool calls the conversation already rendered.
 *
 * The backend only diffs a session when it can snapshot the worktree, and it
 * snapshots git projects only (`Snapshot.enabled` returns false when
 * `project.vcs !== "git"`, so no step-start/step-finish part carries a hash). A
 * non-git project therefore reports an empty `scope=session` diff even after the
 * agent edited files. This fallback reads the same per-file records the tool
 * cards already show — `toolFileEdits` counts plus the `metadata.filediff` /
 * `metadata.files` patches — so the list and the diff still carry real data.
 *
 * Its range is narrower than the snapshot's by construction: only files an edit
 * tool touched are known, never shell/build output or manual edits. Callers label
 * it so it is not mistaken for the full session window (§9.1).
 */
/**
 * The newest completed turn with file changes, as a change list.
 *
 * Undone turns keep their card snapshot so the conversation still shows what
 * was rolled back, but 「上一轮」must describe the live workspace. For those
 * turns the original before side is compared with the current file contents
 * instead of rebuilding the pre-undo diff from the transcript.
 */
internal fun lastChangedTurnChangeEntries(
    cards: List<ConversationItem>,
    turnActive: Boolean,
    turnChanges: Map<Int, TurnChangeSnapshot>,
    basePath: String?,
    readCurrentFile: (String) -> ChangeFileSide? = { path -> readCurrentTurnChangeFile(basePath, path) },
): List<ChangeEntry> {
    val completedTurns = cards.count { (it as? ConversationItem.User)?.internalOnly == false } -
        if (turnActive) 1 else 0
    // The footer card and 「上一轮」must describe the same turn. Prefer the
    // already validated card snapshot; when it is missing or still needs repair,
    // use the same transcript reconstruction that heals the card. Aggregating
    // tool rows directly here would create a second source of truth and can
    // report the last local edit instead of the complete first-to-last diff.
    val reconstructed by lazy(LazyThreadSafetyMode.NONE) {
        reconstructTurnChangeSnapshots(cards, basePath)
    }
    turnWindowsNewestFirst(cards, turnActive).forEachIndexed { index, window ->
        val ordinal = completedTurns - 1 - index
        val snapshot = turnChanges[ordinal]
        if (snapshot?.undone == true) {
            return liveChangesForUndoneTurn(snapshot.changes, readCurrentFile)
        }
        val stored = snapshot
            ?.normalizedTurnCounts()
            ?.takeIf {
                it.changes.isNotEmpty() &&
                    !it.needsTurnCountRecovery() &&
                    it.changes.none { change -> change.hasIdenticalSides() }
            }
        val entries = stored?.changes
            ?: reconstructed[ordinal].orEmpty().takeIf { it.isNotEmpty() }
            ?: (if (hasEditRecords(window)) toolChangeEntries(window) else emptyList())
        if (entries.isEmpty()) return@forEachIndexed
        return entries.map { it.copy(path = panelPath(basePath, it.path)) }
    }
    return emptyList()
}

/**
 * Changes that remain after an undo, expressed against the turn's original
 * before side. A fully reverted file disappears from the list; a file changed
 * again after the undo shows the new current text, never the stale pre-undo
 * snapshot. Unreadable files are omitted rather than guessed.
 */
internal fun liveChangesForUndoneTurn(
    changes: List<ChangeEntry>,
    readCurrentFile: (String) -> ChangeFileSide?,
): List<ChangeEntry> = changes.mapNotNull { change ->
    val before = change.beforeSide() ?: return@mapNotNull null
    val current = readCurrentFile(change.path) ?: return@mapNotNull null
    if (before == current) return@mapNotNull null
    if (!before.exists && !current.exists) return@mapNotNull null
    val counts = if (before.exists && current.exists) {
        ToolEditTracker.diffLineCounts(before.text.orEmpty(), current.text.orEmpty())
    } else {
        ToolEditTracker.diffLineCounts(before.text, current.text)
    }
    change.copy(
        additions = counts[0],
        deletions = counts[1],
        afterText = current.text,
        afterExists = current.exists,
        hasFullSnapshot = true,
    )
}.sortedBy { it.path }

/**
 * Whole-session changes for a project without git.
 *
 * The backend cannot snapshot a non-git worktree, so the panel rebuilds the
 * session range from tool records. That rebuild used to replay the pre-undo
 * `afterText` even after a card was rolled back, which made 「未提交 / 未暂存」
 * disagree with both 「上一轮」and the files in the IDE. The session range is
 * the first recorded before side compared with the *current* file, so an undo
 * disappears exactly when the file returns to its starting text, while a later
 * edit still shows the newest content.
 */
internal fun liveSessionChangeEntries(
    cards: List<ConversationItem>,
    turnChanges: Map<Int, TurnChangeSnapshot>,
    basePath: String?,
    readCurrentFile: (String) -> ChangeFileSide? = { path -> readCurrentTurnChangeFile(basePath, path) },
): List<ChangeEntry> {
    val reconstructed = reconstructTurnChangeSnapshots(cards, basePath)
    val ordinals = (turnChanges.keys + reconstructed.keys).sorted()
    val history = LinkedHashMap<String, MutableList<SessionTouch>>()
    ordinals.forEach { ordinal ->
        val stored = turnChanges[ordinal]?.changes.orEmpty()
            .associateBy { panelPath(basePath, it.path) }
        val rebuilt = reconstructed[ordinal].orEmpty()
            .associateBy { panelPath(basePath, it.path) }
        (stored.keys + rebuilt.keys).forEach { path ->
            val entry = stored[path] ?: rebuilt.getValue(path)
            history.getOrPut(path) { mutableListOf() }
                .add(SessionTouch(ordinal, entry.copy(path = path)))
        }
    }
    val merged = toolChangeEntries(cards).associateBy { panelPath(basePath, it.path) }
    return (history.keys + merged.keys).mapNotNull { path ->
        val touches = history[path].orEmpty()
        val first = touches.firstOrNull()
        val baseline = touches.firstNotNullOfOrNull { touch ->
            touch.entry.beforeSide()
        }
        val current = readCurrentFile(path)
        if (baseline != null && current != null) {
            liveEntry(path, baseline, current, first?.entry?.isMove == true)
        } else {
            // No complete session baseline: keep the legacy tool-record row
            // rather than inventing a diff. If every touch of the file was
            // undone and the last snapshot has a complete before side, compare
            // against that side so a rolled-back file cannot stay visible.
            val last = touches.lastOrNull()
            if (
                last != null &&
                turnChanges[last.ordinal]?.undone == true &&
                touches.all { turnChanges[it.ordinal]?.undone == true }
            ) {
                val before = last.entry.beforeSide()
                if (before != null && current != null) {
                    liveEntry(path, before, current, last.entry.isMove)
                } else {
                    null
                }
            } else {
                merged[path]?.copy(path = path)
            }
        }
    }.sortedBy { it.path }
}

private data class SessionTouch(val ordinal: Int, val entry: ChangeEntry)

private fun liveEntry(
    path: String,
    before: ChangeFileSide,
    after: ChangeFileSide,
    isMove: Boolean,
): ChangeEntry? {
    if (before == after) return null
    if (!before.exists && !after.exists) return null
    val counts = ToolEditTracker.diffLineCounts(before.text, after.text)
    return ChangeEntry(
        path = path,
        status = when {
            !before.exists -> ChangeStatus.ADDED
            !after.exists -> ChangeStatus.DELETED
            else -> ChangeStatus.MODIFIED
        },
        additions = counts[0],
        deletions = counts[1],
        beforeText = before.text,
        afterText = after.text,
        hasFullSnapshot = true,
        beforeExists = before.exists,
        afterExists = after.exists,
        isMove = isMove,
    )
}

private fun readCurrentTurnChangeFile(basePath: String?, path: String): ChangeFileSide? =
    resolveTurnChangePath(basePath, path)?.let(::readTurnChangeFile)

/**
 * Per-prompt message windows, newest first. The newest prompt is skipped while it
 * is still running: it belongs to the turn in progress, not to 「上一轮」.
 */
internal fun turnWindowsNewestFirst(cards: List<ConversationItem>, turnActive: Boolean): List<List<ConversationItem>> {
    val prompts = cards.indices.filter { (cards[it] as? ConversationItem.User)?.internalOnly == false }
    if (prompts.isEmpty()) return emptyList()
    val segments = prompts.indices.map { index ->
        val start = prompts[index]
        val end = if (index + 1 < prompts.size) prompts[index + 1] else cards.size
        start to end
    }
    val completed = if (turnActive) segments.dropLast(1) else segments
    // Reversed so a caller can stop at the first turn that matters.
    return completed.asReversed().map { (start, end) -> cards.subList(start, end) }
}

/** Per-prompt windows in conversation order, so index == prompt ordinal. */
internal fun turnWindows(cards: List<ConversationItem>): List<List<ConversationItem>> =
    turnWindowsNewestFirst(cards, turnActive = false).asReversed()

/** Cheap pre-check: parsing patches for a turn with no edit tool call is waste. */
private fun hasEditRecords(window: List<ConversationItem>): Boolean = window.any {
    it is ToolItem &&
        it.isFileEdit() &&
        (it.status() == null ||
            it.status() == ToolCallStatus.COMPLETED ||
            it.status() == ToolCallStatus.FAILED)
}

internal fun toolChangeEntries(
    cards: List<ConversationItem>,
    recoverApproximateCounts: Boolean = false,
): List<ChangeEntry> {
    val merged = LinkedHashMap<String, FileAccumulator>()
    cards.asSequence()
        .filterIsInstance<ToolItem>()
        .sortedBy { it.createdAt }
        .forEach { card ->
            analyzeToolItem(card, recoverApproximateCounts).forEach { analysis ->
                merged.getOrPut(analysis.path) { FileAccumulator(analysis.path) }.add(
                    status = analysis.status,
                    additions = analysis.additions,
                    deletions = analysis.deletions,
                    before = analysis.before,
                    after = analysis.after,
                    fullBefore = analysis.fullBefore,
                    fullAfter = analysis.fullAfter,
                    beforeExists = analysis.beforeExists,
                    afterExists = analysis.afterExists,
                    isMove = analysis.isMove,
                    textCountsStale = analysis.textCountsStale,
                )
            }
        }
    return merged.values.map { it.toEntry() }.sortedBy { it.path }
}

/**
 * Parses the change data carried by exactly one tool item. This is the shared
 * source for a standalone edit card and for Turn Change's cross-item merge.
 */
internal fun toolChangeEntriesForItem(
    card: ToolItem,
    recoverApproximateCounts: Boolean = true,
): List<ChangeEntry> = analyzeToolItem(card, recoverApproximateCounts).map { analysis ->
    ChangeEntry(
        path = analysis.path,
        status = analysis.status,
        additions = analysis.additions,
        deletions = analysis.deletions,
        beforeText = analysis.before,
        afterText = analysis.after,
        hasFullSnapshot = analysis.fullBefore && analysis.fullAfter,
        beforeExists = analysis.beforeExists,
        afterExists = analysis.afterExists,
        isMove = analysis.isMove,
    )
}

private data class ToolItemChange(
    val path: String,
    val status: ChangeStatus,
    val additions: Int,
    val deletions: Int,
    val before: String?,
    val after: String?,
    val fullBefore: Boolean,
    val fullAfter: Boolean,
    val beforeExists: Boolean,
    val afterExists: Boolean,
    val isMove: Boolean,
    /**
     * Complete text produced 0/0 while independent evidence proves a change.
     * The pair cannot be used to derive counts for a multi-touch diff.
     */
    val textCountsStale: Boolean,
)

private fun analyzeToolItem(
    card: ToolItem,
    recoverApproximateCounts: Boolean,
): List<ToolItemChange> {
    if (!card.isFileEdit()) return emptyList()
    val cardStatus = card.status()
    if (cardStatus != null &&
        cardStatus != ToolCallStatus.COMPLETED &&
        cardStatus != ToolCallStatus.FAILED
    ) {
        return emptyList()
    }
    // A failed call may or may not have reached disk. Neither its arguments nor
    // its hunk prove the result, so only a tracker snapshot is trusted here. The
    // entry still exists so the file cannot be silently omitted from a revert.
    val failed = cardStatus == ToolCallStatus.FAILED

    val counts = card.displayFileEdits().associateBy { it.path }
    val patches = if (failed) emptyMap() else toolPatches(card.rawOutput())
    val types = if (failed) emptyMap() else AcpToolInputParser.patchedFileTypes(card.rawOutput())
    val existedBefore = if (failed) null else AcpToolInputParser.wroteExistingFile(card.rawOutput())
    val writtenBody = if (failed) null else writtenContent(card)
    val paths = LinkedHashSet<String>().apply {
        addAll(patches.keys)
        addAll(types.keys)
        addAll(counts.keys)
        card.displayPath()?.takeIf { it.isNotBlank() }?.let(::add)
    }
    return paths.mapNotNull { path ->
        val patch = patches[path]
        val parsed = if (failed) {
            null to null
        } else {
            DevEcoHttpApi.patchTexts(patch?.str("patch"))
        }
        val edit = counts[path]
        val status = statusOf(
            card = card,
            patchType = types[path],
            existedBefore = existedBefore,
            trackedBeforeExists = edit?.beforeExists,
            trustArguments = !failed,
        )
        // Existence outranks heuristics: a deleted file has no after side, a
        // created file has no before side, and only a tracker snapshot or a
        // whole-file write body proves a complete side for undo.
        val beforeExists = edit?.beforeExists ?: (status != ChangeStatus.ADDED)
        val afterExists = edit?.afterExists ?: (status != ChangeStatus.DELETED)
        val before = when {
            !beforeExists -> null
            edit?.beforeText != null -> edit.beforeText
            parsed.first != null -> parsed.first
            else -> null
        }
        val after = when {
            !afterExists -> null
            edit?.afterText != null -> edit.afterText
            parsed.second != null -> parsed.second
            writtenBody != null -> writtenBody
            else -> null
        }
        val fullBefore = !beforeExists || edit?.beforeText != null
        val fullAfter = !afterExists ||
            edit?.afterText != null ||
            writtenBody != null

        val fromText = if (fullBefore && fullAfter) {
            ToolEditTracker.diffLineCounts(before.orEmpty(), after.orEmpty()).let { intArrayOf(it[0], it[1]) }
        } else {
            null
        }
        val hasCompleteTrackerText = edit?.beforeText != null && edit.afterText != null
        val suspiciousTrackerZero = writtenBody != null &&
            !hasCompleteTrackerText &&
            edit?.additions == 0 &&
            edit.deletions == 0
        val fromDiff = if (failed) null else unifiedDiffCounts(card, path)
        val fromProtocol = if (failed) {
            null
        } else {
            patch?.let { intArrayOf(it.int("additions") ?: -1, it.int("deletions") ?: -1) }
        }
        val exactInput = if (failed) null else exactInputCounts(card)
        val hasIndependentChange = listOfNotNull(fromDiff, fromProtocol, exactInput)
            .any { it[0] > 0 || it[1] > 0 }
        val textIsZero = fromText != null && fromText[0] == 0 && fromText[1] == 0
        val staleTextZero = textIsZero && hasIndependentChange
        val textCountsStale = textIsZero && (suspiciousTrackerZero || staleTextZero)
        val trustedTextCounts = fromText?.takeUnless { textCountsStale }
        val approximateInput = if (
            exactInput == null &&
            !failed &&
            (recoverApproximateCounts || suspiciousTrackerZero)
        ) {
            AcpToolInputParser.computeLineDiff(card.rawInput())?.let {
                intArrayOf(it.added, it.removed)
            }
        } else {
            null
        }
        val fromTracker = intArrayOf(edit?.additions ?: -1, edit?.deletions ?: -1)
        val countCandidates = listOfNotNull(
            trustedTextCounts,
            fromDiff,
            fromProtocol,
            exactInput,
            approximateInput,
            fromTracker,
        )
            .filter { it[0] >= 0 && it[1] >= 0 }
        // If complete text said 0/0 but independent evidence says it changed,
        // a later zero from a less precise source must not undo that repair.
        val positiveCount = if (staleTextZero) {
            countCandidates.firstOrNull { it[0] > 0 || it[1] > 0 }
        } else {
            null
        }
        val countPair = positiveCount
            ?: countCandidates.firstOrNull()
            ?: intArrayOf(-1, -1)
        // A failed call whose captured sides are complete and identical
        // provably left the file unchanged. Keeping it as the first touch would
        // hide the later successful edit's complete before side from the turn.
        if (failed && fullBefore && fullAfter && before == after && beforeExists == afterExists) {
            return@mapNotNull null
        }
        ToolItemChange(
            path = path,
            status = status,
            additions = countPair[0],
            deletions = countPair[1],
            before = before,
            after = after,
            fullBefore = fullBefore,
            fullAfter = fullAfter,
            beforeExists = beforeExists,
            afterExists = afterExists,
            isMove = edit?.isMove == true,
            textCountsStale = textCountsStale,
        )
    }.also { changes ->
        if (failed && changes.isNotEmpty()) {
            toolChangeLog.debug(
                "Failed file tool ${card.callId()} reported ${changes.size} path(s) " +
                    "without verified write evidence",
            )
        }
    }
}

/**
 * Rebuilds per-turn full before/after snapshots from the whole transcript.
 *
 * A turn only records the files it touched. For a modification the before side
 * is the previous turn's complete after side; for an edit tool the after side
 * can then be reconstructed by applying that tool's own old/new text. This is
 * what makes old conversations undoable without inventing a second undo store,
 * and keeps the same data for cards, diffs and the restore write.
 */
internal fun reconstructTurnChangeSnapshots(
    cards: List<ConversationItem>,
    basePath: String?,
): Map<Int, List<ChangeEntry>> {
    val latestFull = HashMap<String, ChangeFileSide>()
    val result = LinkedHashMap<Int, List<ChangeEntry>>()
    turnWindows(cards).forEachIndexed { ordinal, window ->
        val entries = toolChangeEntries(window, recoverApproximateCounts = true)
        if (entries.isEmpty()) return@forEachIndexed
        val rebuilt = entries.map { entry ->
            val key = panelPath(basePath, entry.path)
            val prior = latestFull[key]
            val recordedBefore = entry.beforeSide()
            val recordedAfter = entry.afterSide()
            // The tracker snapshots on the pending event, but a write tool can
            // reach disk before that event is processed. The resulting
            // before==after pair is not a real no-op; the previous turn's
            // complete after side is the only trustworthy before side.
            val beforeIsStale = recordedBefore != null &&
                recordedAfter != null &&
                recordedBefore == recordedAfter &&
                recordedBefore.exists
            // A failed edit without captured sides may have written anything or
            // nothing. Reusing the previous turn's after side as this turn's
            // before would silently attribute that unknown state to the model.
            val unverifiedFailure = window.asSequence()
                .filterIsInstance<ToolItem>()
                .filter { it.status() == ToolCallStatus.FAILED && it.isFileEdit() }
                .any { card ->
                    val tracked = card.displayFileEdits()
                        .filter { panelPath(basePath, it.path) == key }
                    val touchesPath = tracked.isNotEmpty() ||
                        card.displayPath()
                            ?.takeIf { it.isNotBlank() }
                            ?.let { panelPath(basePath, it) == key } == true
                    touchesPath && tracked.none { it.hasFullText }
                }
            val before = when {
                beforeIsStale && prior != null && prior != recordedBefore -> prior
                recordedBefore != null -> recordedBefore
                unverifiedFailure -> null
                prior != null -> prior
                entry.status == ChangeStatus.ADDED -> ChangeFileSide(false, null)
                else -> null
            }
            val after = recordedAfter
                ?: if (entry.status == ChangeStatus.DELETED) ChangeFileSide(false, null)
                else applyWindowEdits(window, entry.path, before, basePath)
            val complete = before != null && after != null
            val derivedCounts = if (complete) {
                ToolEditTracker.diffLineCounts(before.text, after.text)
            } else {
                null
            }
            val counts = derivedCounts
                ?.takeIf {
                    it[0] >= 0 &&
                        it[1] >= 0 &&
                        !(it[0] == 0 && it[1] == 0 && (entry.additions > 0 || entry.deletions > 0))
                }
                ?: intArrayOf(entry.additions, entry.deletions)
            if (after != null) {
                if (after.exists) latestFull[key] = after else latestFull.remove(key)
            }
            entry.copy(
                path = key,
                additions = counts[0],
                deletions = counts[1],
                beforeText = before?.text ?: entry.beforeText,
                afterText = after?.text ?: entry.afterText,
                beforeExists = before?.exists ?: entry.beforeExists,
                afterExists = after?.exists ?: entry.afterExists,
                hasFullSnapshot = complete,
            )
        }
        result[ordinal] = rebuilt
    }
    return result
}

/**
 * True when a card can show a meaningful addition or deletion badge.
 * A zero pair, a negative sentinel from an old snapshot, or a mixed unknown
 * count is data that still needs repair; it must not be treated as proof that
 * the file did not change.
 */
internal fun ChangeEntry.hasTurnChangeCounts(): Boolean =
    additions >= 0 && deletions >= 0 && (additions > 0 || deletions > 0)

internal fun ChangeEntry.needsTurnCountRecovery(): Boolean = !hasTurnChangeCounts()

/**
 * Recompute counts when the snapshot itself proves what the turn changed.
 * Complete before/after text is the same source the diff view renders, so this
 * fixes old cards whose counts were persisted as zero without touching their
 * undo text.
 */
internal fun ChangeEntry.normalizedTurnCounts(): ChangeEntry {
    if (!hasFullSnapshot) return this
    val beforeSide = beforeSide() ?: return this
    val afterSide = afterSide() ?: return this
    val before = if (beforeSide.exists) beforeSide.text ?: return this else ""
    val after = if (afterSide.exists) afterSide.text ?: return this else ""
    if (before == after) return this
    val counts = ToolEditTracker.diffLineCounts(before, after)
    if (counts[0] < 0 || counts[1] < 0) return this
    if (counts[0] == additions && counts[1] == deletions) return this
    return copy(additions = counts[0], deletions = counts[1])
}

internal fun TurnChangeSnapshot.normalizedTurnCounts(): TurnChangeSnapshot {
    val normalized = changes.map { it.normalizedTurnCounts() }
    return if (normalized == changes) this else copy(changes = normalized)
}

internal fun TurnChangeSnapshot.needsTurnCountRecovery(): Boolean =
    !undone && changes.any { it.needsTurnCountRecovery() }

/**
 * Merge rebuilt entries into a persisted snapshot without letting an incomplete
 * replay replace a valid card. A complete snapshot wins over a hunk-only guess;
 * valid counts survive even when the rebuilt entry carries neither complete text
 * nor a positive count.
 */
internal fun mergeReconstructedTurnChanges(
    existing: Map<Int, TurnChangeSnapshot>,
    reconstructed: Map<Int, List<ChangeEntry>>,
    basePath: String?,
): Map<Int, TurnChangeSnapshot> {
    val merged = LinkedHashMap<Int, TurnChangeSnapshot>()
    existing.forEach { (ordinal, snapshot) ->
        merged[ordinal] = snapshot.normalizedTurnCounts()
    }
    reconstructed.forEach { (ordinal, rawEntries) ->
        val entries = rawEntries.map {
            it.copy(path = panelPath(basePath, it.path)).normalizedTurnCounts()
        }
        if (entries.isEmpty()) return@forEach
        val previous = existing[ordinal]
        if (previous?.undone == true && previous.changes.isNotEmpty()) return@forEach
        val next = when {
            previous == null -> {
                val usable = entries.filter { it.hasFullSnapshot || it.hasTurnChangeCounts() }
                if (usable.isEmpty()) return@forEach
                TurnChangeSnapshot(usable, fromTools = true)
            }

            previous.changes.isEmpty() -> {
                val usable = entries.filter { it.hasFullSnapshot || it.hasTurnChangeCounts() }
                if (usable.isEmpty()) return@forEach
                previous.copy(changes = usable, fromTools = true)
            }

            else -> previous.copy(
                changes = mergeTurnChanges(previous.changes, entries, basePath),
            )
        }
        if (next != previous) merged[ordinal] = next
    }
    return merged
}

private fun mergeTurnChanges(
    existing: List<ChangeEntry>,
    rebuilt: List<ChangeEntry>,
    basePath: String?,
): List<ChangeEntry> {
    val rebuiltByPath = rebuilt.associateBy { panelPath(basePath, it.path) }
    val existingPaths = existing.map { panelPath(basePath, it.path) }.toSet()
    val kept = existing.map { change ->
        val key = panelPath(basePath, change.path)
        preferredTurnChange(change.copy(path = key), rebuiltByPath[key])
    }
    val added = rebuilt.filter {
        panelPath(basePath, it.path) !in existingPaths &&
            (it.hasFullSnapshot || it.hasTurnChangeCounts())
    }
    return kept + added
}

/**
 * One stored entry combined with the same turn's rebuilt entry for the same
 * normalized path.
 *
 * A complete stored side is never replaced. A missing side may only be filled
 * from a complete rebuilt side; a hunk or a self-equal rebuild can repair
 * counts but can never become a whole-file side.
 */
internal fun preferredTurnChange(existing: ChangeEntry, rebuilt: ChangeEntry?): ChangeEntry {
    val normalized = existing.normalizedTurnCounts()
    if (rebuilt == null) return normalized
    val candidate = rebuilt.normalizedTurnCounts()
    val existingTextIsStale = normalized.hasIdenticalSides()
    val existingBefore = normalized.beforeSide()
    val existingAfter = normalized.afterSide()
    // Both stored sides complete and distinct: the stored card is the authority.
    if (existingBefore != null && existingAfter != null && !existingTextIsStale) return normalized
    val candidateBefore = candidate.beforeSide()
    val candidateAfter = candidate.afterSide()
    if (candidateBefore == null || candidateAfter == null || candidate.hasIdenticalSides()) {
        if (!candidate.hasTurnChangeCounts()) return normalized
        return normalized.copy(
            status = candidate.status,
            additions = candidate.additions,
            deletions = candidate.deletions,
        )
    }
    val keepBefore = existingBefore != null && !existingTextIsStale
    val keepAfter = existingAfter != null && !existingTextIsStale
    return normalized.copy(
        status = candidate.status,
        additions = candidate.additions,
        deletions = candidate.deletions,
        beforeText = if (keepBefore) normalized.beforeText else candidate.beforeText,
        afterText = if (keepAfter) normalized.afterText else candidate.afterText,
        beforeExists = if (keepBefore) normalized.beforeExists else candidate.beforeExists,
        afterExists = if (keepAfter) normalized.afterExists else candidate.afterExists,
        hasFullSnapshot = true,
        isMove = normalized.isMove || candidate.isMove,
    ).normalizedTurnCounts()
}

/**
 * Repair counts from the backend's per-turn diff. The patch is authoritative for
 * line counts; it is not used as full before/after text because a unified hunk
 * cannot be written back as a complete file.
 */
internal fun applyTurnDiffCounts(
    snapshot: TurnChangeSnapshot,
    diffs: List<DevEcoHttpApi.FileEditDiff>,
    basePath: String?,
): TurnChangeSnapshot {
    if (snapshot.undone || diffs.isEmpty() || !snapshot.needsTurnCountRecovery()) return snapshot
    val byPath = diffs.associateBy { panelPath(basePath, it.path) }
    var changed = false
    val repaired = snapshot.changes.map { change ->
        if (!change.needsTurnCountRecovery()) return@map change
        val diff = byPath[panelPath(basePath, change.path)] ?: return@map change
        val counts = effectiveDiffCounts(diff)
        if (counts[0] < 0 || counts[1] < 0 || (counts[0] == 0 && counts[1] == 0)) {
            return@map change
        }
        changed = true
        change.copy(additions = counts[0], deletions = counts[1])
    }
    return if (changed) snapshot.copy(changes = repaired) else snapshot
}

/**
 * Applies this turn's completed edit calls for [path] to [initial].
 * Returns null when the turn carries no operation that can advance the text,
 * so callers keep the honest "snapshot unavailable" state instead of guessing.
 */
private fun applyWindowEdits(
    window: List<ConversationItem>,
    path: String,
    initial: ChangeFileSide?,
    basePath: String?,
): ChangeFileSide? {
    val key = panelPath(basePath, path)
    var current = initial
    var applied = false
    window.asSequence()
        .filterIsInstance<ToolItem>()
        .filter { it.isFileEdit() }
        .sortedBy { it.createdAt }
        .forEach { card ->
            val failed = card.status() == ToolCallStatus.FAILED
            if (!failed && card.status() != null && card.status() != ToolCallStatus.COMPLETED) {
                return@forEach
            }
            val tracked = card.displayFileEdits().firstOrNull {
                panelPath(basePath, it.path) == key && it.hasFullText
            }
            if (tracked != null) {
                current = ChangeFileSide(tracked.afterExists == true, tracked.afterText)
                applied = true
                return@forEach
            }
            // A failed call's own arguments describe the write it intended, not
            // the file it left behind.
            if (failed) return@forEach
            val displayPath = card.displayPath()?.takeIf { it.isNotBlank() } ?: return@forEach
            if (panelPath(basePath, displayPath) != key) return@forEach
            val body = writtenContent(card)
            if (body != null) {
                current = ChangeFileSide(true, body)
                applied = true
                return@forEach
            }
            val replacement = textReplacement(card) ?: return@forEach
            val base = current?.takeIf { it.exists }?.text ?: return@forEach
            val next = applyReplacement(base, replacement) ?: return@forEach
            current = ChangeFileSide(true, next)
            applied = true
        }
    return if (applied) current else null
}

private data class TextReplacement(val old: String, val new: String, val all: Boolean)

/**
 * Line counts from an explicit old/new replacement.
 *
 * This is separate from [AcpToolInputParser.computeLineDiff], which counts the
 * whole new and old strings. For an append such as `old="222\n"` and
 * `new="222\n222\n222\n"` the old side contributes zero removed lines, while
 * counting both strings independently would report one deletion.
 */
private fun exactInputCounts(card: ToolItem): IntArray? {
    val replacement = textReplacement(card)?.takeUnless { it.all } ?: return null
    val counts = ToolEditTracker.diffLineCounts(replacement.old, replacement.new)
    return counts.takeIf { it[0] >= 0 && it[1] >= 0 }?.let { intArrayOf(it[0], it[1]) }
}

private fun textReplacement(card: ToolItem): TextReplacement? {
    val input = card.rawInput() as? JsonObject ?: return null
    // A regex replacement cannot be replayed as a literal substring, so its
    // arguments never describe the text the file ended up with.
    if ((input["regex"] as? JsonPrimitive)?.booleanOrNull == true) return null
    val pairs = listOf(
        "old_text" to "new_text",
        "oldText" to "newText",
        "before" to "after",
        "old_string" to "new_string",
        "oldString" to "newString",
        "previous" to "next",
        "old" to "new",
    )
    val pair = pairs.firstNotNullOfOrNull { (oldKey, newKey) ->
        val old = (input[oldKey] as? JsonPrimitive)?.contentOrNull
        val new = (input[newKey] as? JsonPrimitive)?.contentOrNull
        if (old == null || new == null) null else old to new
    } ?: return null
    // The IDE MCP replace tool replaces every occurrence unless told otherwise;
    // the agent's own edit tools replace the first match.
    val all = (input["replaceAll"] as? JsonPrimitive)?.booleanOrNull
        ?: (normalizeToolName(card.name()) == "replace_text_in_file")
    return TextReplacement(pair.first, pair.second, all)
}

private fun applyReplacement(text: String, replacement: TextReplacement): String? {
    if (replacement.old.isEmpty()) return null
    val index = text.indexOf(replacement.old)
    if (index < 0) return null
    return if (replacement.all) {
        text.replace(replacement.old, replacement.new)
    } else {
        text.substring(0, index) + replacement.new + text.substring(index + replacement.old.length)
    }
}

/**
 * `+N/-M` of the unified diff an edit tool carries in `state.metadata.diff`.
 *
 * The edit tool reports no `filediff` block, only this patch text, and the
 * tracker's own counts come out 0/0 when it had no base to compare against — so
 * without this the panel could show "+0 -0" and then no numbers at all for the
 * very same file.
 */
private fun unifiedDiffCounts(card: ToolItem, path: String): IntArray? {
    val text = metadataDiffText(card) ?: return null
    val bodyPath = unifiedDiffPath(text)
    // One card can only describe the file it names; anything else is a mismatch.
    if (bodyPath != null && !samePath(bodyPath, path)) return null
    var additions = 0
    var deletions = 0
    var inHunk = false
    for (line in text.lineSequence()) {
        when {
            line.startsWith("@@") -> inHunk = true
            !inHunk -> continue
            // A hunk body may legitimately start with "++"/"--", so only the
            // three-character headers are excluded, and those live before @@.
            line.startsWith("\\") -> continue
            line.startsWith("+") -> additions++
            line.startsWith("-") -> deletions++
        }
    }
    return if (inHunk) intArrayOf(additions, deletions) else null
}

private fun metadataDiffText(card: ToolItem): String? {
    val root = card.rawOutput() as? JsonObject ?: return null
    val body = (root.obj("state") ?: root).obj("metadata") ?: return null
    return body.str("diff")
}

/** `+++ b/path` (or an absolute path) from a unified diff header. */
private fun unifiedDiffPath(text: String): String? = text.lineSequence()
    .firstOrNull { it.startsWith("+++ ") }
    ?.removePrefix("+++ ")
    ?.substringBefore('\t')
    ?.trim()
    ?.removePrefix("b/")
    ?.takeIf { it.isNotBlank() && it != "/dev/null" }

private fun samePath(a: String, b: String): Boolean {
    val left = a.replace('\\', '/').trimEnd('/')
    val right = b.replace('\\', '/').trimEnd('/')
    // One side is absolute and the other project-relative in practice, so the
    // file name is what has to match; a card describes a single file anyway.
    return left == right || left.substringAfterLast('/') == right.substringAfterLast('/')
}

/** Body of a whole-file write; null for patch-style edits and non-write tools. */
private fun writtenContent(card: ToolItem): String? {
    if (!AcpToolInputParser.isWholeFileWrite(card.rawInput())) return null
    val input = card.rawInput() as? JsonObject ?: return null
    return listOf("content", "text", "file_text").firstNotNullOfOrNull { key ->
        (input[key] as? JsonPrimitive)?.contentOrNull
    }
}

private fun statusOf(
    card: ToolItem,
    patchType: String?,
    existedBefore: Boolean?,
    trackedBeforeExists: Boolean?,
    trustArguments: Boolean = true,
): ChangeStatus {
    // A failed call's arguments describe the write it intended, so they cannot
    // decide whether the file existed before it.
    val wholeFileWrite = trustArguments && AcpToolInputParser.isWholeFileWrite(card.rawInput())
    // `create_new_file(overwrite=true)` replaces an existing file, so its arguments
    // prove no create. Without a tracker snapshot or a reported existence the
    // pre-write state is unknown; claiming ADDED would make an undo delete the
    // file that was overwritten.
    val overwriteCreate = trustArguments && overwritesExistingFile(card)
    return when {
        patchType == "add" -> ChangeStatus.ADDED

        patchType == "delete" -> ChangeStatus.DELETED

        // The write tool reports whether its target existed before writing;
        // that report outranks every heuristic below.
        existedBefore == true -> ChangeStatus.MODIFIED

        existedBefore == false -> ChangeStatus.ADDED

        trackedBeforeExists == false -> ChangeStatus.ADDED

        trackedBeforeExists == true -> ChangeStatus.MODIFIED

        // No patch and no flag: a whole-file write is the create shape, an
        // oldString/newString pair is an edit of a file that already existed.
        wholeFileWrite && !overwriteCreate -> ChangeStatus.ADDED

        else -> ChangeStatus.MODIFIED
    }
}

/** `create_new_file` explicitly allowed to replace a file that already existed. */
private fun overwritesExistingFile(card: ToolItem): Boolean {
    val input = card.rawInput() as? JsonObject ?: return false
    return (input["overwrite"] as? JsonPrimitive)?.booleanOrNull == true
}

/**
 * Merges every touch of one file into a single entry. The first touch keeps the
 * original status and before side; the latest touch supplies the current after
 * side. Counts are therefore the difference between the session's first and
 * last full contents, never a sum of per-turn deltas.
 */
private class FileAccumulator(val path: String) {
    private var status = ChangeStatus.MODIFIED
    private var touchCount = 0
    private var beforeText: String? = null
    private var afterText: String? = null
    private var beforeExists: Boolean? = null
    private var afterExists: Boolean? = null
    private var fullBefore = false
    private var fullAfter = false
    private var isMove = false
    private var lastAdditions: Int? = null
    private var lastDeletions: Int? = null
    private var firstTextCountsStale = false

    fun add(
        status: ChangeStatus,
        additions: Int,
        deletions: Int,
        before: String?,
        after: String?,
        fullBefore: Boolean,
        fullAfter: Boolean,
        beforeExists: Boolean,
        afterExists: Boolean,
        isMove: Boolean,
        textCountsStale: Boolean,
    ) {
        if (touchCount == 0) {
            this.status = status
            beforeText = before
            this.fullBefore = fullBefore
            this.beforeExists = beforeExists
            // The merged diff always starts from the first touch's before side.
            // If that side was recorded as unchanged while independent evidence
            // says otherwise, it cannot anchor a whole-file count.
            firstTextCountsStale = textCountsStale
        }
        touchCount++
        // A later card without a full after side invalidates the earlier copy:
        // keeping it would present an intermediate version as the latest one.
        afterText = after
        this.fullAfter = fullAfter
        this.afterExists = afterExists
        this.isMove = this.isMove || isMove
        lastAdditions = additions.takeIf { it >= 0 }
        lastDeletions = deletions.takeIf { it >= 0 }
    }

    fun toEntry(): ChangeEntry {
        // An absent side is a complete empty side, not unknown content. This is
        // what makes "create a file, then edit part of it" diff from "" to the
        // final text instead of falling back to the last local edit's counts.
        val before = when {
            beforeExists == false -> ""
            beforeText != null -> beforeText
            else -> null
        }
        val after = when {
            afterExists == false -> ""
            afterText != null -> afterText
            else -> null
        }
        val derived = if (!firstTextCountsStale && fullBefore && fullAfter && before != null && after != null) {
            ToolEditTracker.diffLineCounts(before, after)
        } else {
            null
        }
        val counts = when {
            derived != null && derived[0] >= 0 && derived[1] >= 0 -> derived

            // Otherwise the newest touch that reported numbers wins: a create
            // followed by an edit is one file, and the edit's unified diff is the
            // most recent truth about it.
            lastAdditions != null && lastDeletions != null -> intArrayOf(lastAdditions!!, lastDeletions!!)

            else -> intArrayOf(-1, -1)
        }
        return ChangeEntry(
            path = path,
            status = when {
                beforeExists == false && afterExists == true -> ChangeStatus.ADDED
                beforeExists == true && afterExists == false -> ChangeStatus.DELETED
                beforeExists != null && afterExists != null -> ChangeStatus.MODIFIED
                else -> status
            },
            additions = counts[0],
            deletions = counts[1],
            beforeText = beforeText,
            afterText = afterText,
            hasFullSnapshot = fullBefore && fullAfter,
            beforeExists = beforeExists,
            afterExists = afterExists,
            isMove = isMove,
        )
    }
}

/** Per-file patch records of one tool call: `metadata.filediff` or `metadata.files`. */
private fun toolPatches(rawOutput: Any?): Map<String, JsonObject> {
    // Live ACP rawOutput is `{output, metadata}`; a replayed card carries the
    // persisted part state, which nests the same body one level deeper.
    val root = rawOutput as? JsonObject ?: return emptyMap()
    val body = (root.obj("state") ?: root).obj("metadata") ?: return emptyMap()
    val result = LinkedHashMap<String, JsonObject>()
    body.obj("filediff")?.let { diff ->
        val file = diff.str("file") ?: diff.str("filePath")
        if (file != null) result[file] = diff
    }
    (body["files"] as? JsonArray)?.forEach { item ->
        val file = item as? JsonObject ?: return@forEach
        val path = file.str("movePath") ?: file.str("filePath") ?: return@forEach
        result[path] = file
    }
    return result
}

/**
 * Project-relative form of a tool path, matching the backend diff's `file`
 * field. Paths outside the project keep their absolute form: the panel still
 * lists them, and the file icon/open actions accept both.
 */
internal fun panelPath(base: String?, path: String): String {
    val raw = runCatching { Path.of(path) }.getOrNull() ?: return path
    val root = base?.let { runCatching { Path.of(it).toAbsolutePath().normalize() }.getOrNull() }
    val absolute = when {
        raw.isAbsolute -> raw.normalize()
        root != null -> root.resolve(raw).normalize()
        else -> return path
    }
    if (root == null || !absolute.startsWith(root)) return absolute.toString().replace('\\', '/')
    return root.relativize(absolute).toString().replace('\\', '/')
}

private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

private fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
