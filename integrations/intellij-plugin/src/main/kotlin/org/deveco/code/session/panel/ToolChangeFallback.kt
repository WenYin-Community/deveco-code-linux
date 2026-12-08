package org.deveco.code.session.panel

import com.agentclientprotocol.model.ToolCallStatus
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
import org.deveco.code.session.model.conversation.displayFileEdits
import org.deveco.code.session.model.conversation.displayPath
import org.deveco.code.session.model.conversation.isFileEdit
import org.deveco.code.session.model.conversation.rawInput
import org.deveco.code.session.model.conversation.rawOutput
import org.deveco.code.session.model.conversation.status
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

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
    readCurrentText: (String) -> String? = { path -> readCurrentTurnChangeText(basePath, path) },
): List<ChangeEntry> {
    val completedTurns = cards.count { (it as? ConversationItem.User)?.internalOnly == false } -
        if (turnActive) 1 else 0
    turnWindowsNewestFirst(cards, turnActive).forEachIndexed { index, window ->
        val ordinal = completedTurns - 1 - index
        val snapshot = turnChanges[ordinal]
        if (snapshot?.undone == true) {
            return liveChangesForUndoneTurn(snapshot.changes, readCurrentText)
        }
        if (!hasEditRecords(window)) return@forEachIndexed
        val entries = toolChangeEntries(window)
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
    readCurrentText: (String) -> String?,
): List<ChangeEntry> = changes.mapNotNull { change ->
    if (!change.hasFullSnapshot) return@mapNotNull null
    val before = change.beforeText ?: return@mapNotNull null
    val after = readCurrentText(change.path) ?: return@mapNotNull null
    if (before == after) return@mapNotNull null
    val counts = ToolEditTracker.diffLineCounts(before, after)
    change.copy(
        additions = counts[0],
        deletions = counts[1],
        afterText = after,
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
    readCurrentText: (String) -> String? = { path -> readCurrentTurnChangeText(basePath, path) },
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
            when {
                touch.entry.status == ChangeStatus.ADDED && touch.entry.hasFullSnapshot -> ""
                touch.entry.hasFullSnapshot -> touch.entry.beforeText
                else -> null
            }
        }
        val current = readCurrentText(path)
        if (baseline != null && current != null) {
            liveEntry(path, first?.entry?.status ?: merged[path]?.status ?: ChangeStatus.MODIFIED, baseline, current)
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
                val before = last.entry.takeIf { it.hasFullSnapshot }?.beforeText
                if (before != null && current != null) {
                    liveEntry(path, last.entry.status, before, current)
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

private fun liveEntry(path: String, status: ChangeStatus, before: String, after: String): ChangeEntry? {
    if (before == after) return null
    val counts = ToolEditTracker.diffLineCounts(before, after)
    return ChangeEntry(
        path = path,
        status = when {
            status == ChangeStatus.ADDED && before.isEmpty() -> ChangeStatus.ADDED
            after.isEmpty() -> ChangeStatus.DELETED
            else -> ChangeStatus.MODIFIED
        },
        additions = counts[0],
        deletions = counts[1],
        beforeText = before,
        afterText = after,
        hasFullSnapshot = true,
    )
}

private fun readCurrentTurnChangeText(basePath: String?, path: String): String? {
    val resolved = runCatching {
        val raw = Path.of(path)
        if (raw.isAbsolute) {
            raw.normalize()
        } else {
            basePath?.let { Path.of(it).toAbsolutePath().normalize().resolve(raw).normalize() }
        }
    }.getOrNull() ?: return null
    return runCatching {
        if (!Files.exists(resolved)) {
            ""
        } else if (!Files.isRegularFile(resolved)) {
            null
        } else {
            Files.readString(resolved, StandardCharsets.UTF_8)
        }
    }.getOrNull()
}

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
        (it.status() == null || it.status() == ToolCallStatus.COMPLETED)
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
)

private fun analyzeToolItem(
    card: ToolItem,
    recoverApproximateCounts: Boolean,
): List<ToolItemChange> {
    if (!card.isFileEdit()) return emptyList()
    if (card.status() != null && card.status() != ToolCallStatus.COMPLETED) return emptyList()

    val counts = card.displayFileEdits().associateBy { it.path }
    val patches = toolPatches(card.rawOutput())
    val types = AcpToolInputParser.patchedFileTypes(card.rawOutput())
    val existedBefore = AcpToolInputParser.wroteExistingFile(card.rawOutput())
    val writtenBody = writtenContent(card)
    val paths = LinkedHashSet<String>().apply {
        addAll(patches.keys)
        addAll(types.keys)
        addAll(counts.keys)
        card.displayPath()?.takeIf { it.isNotBlank() }?.let(::add)
    }
    return paths.map { path ->
        val patch = patches[path]
        val parsed = DevEcoHttpApi.patchTexts(patch?.str("patch"))
        val status = statusOf(card, types[path], existedBefore, parsed.first)
        val edit = counts[path]
        val before = edit?.beforeText
            ?: parsed.first
            ?: if (writtenBody != null && status == ChangeStatus.ADDED) "" else null
        val after = edit?.afterText ?: parsed.second ?: writtenBody
        val fullBefore = edit?.beforeText != null ||
            (writtenBody != null && status == ChangeStatus.ADDED && before == "")
        val fullAfter = edit?.afterText != null || (writtenBody != null && after == writtenBody)

        val fromText = if (before != null && after != null) {
            ToolEditTracker.diffLineCounts(before, after).let { intArrayOf(it[0], it[1]) }
        } else {
            null
        }
        val hasCompleteTrackerText = edit?.beforeText != null && edit.afterText != null
        val suspiciousTrackerZero = writtenBody != null &&
            !hasCompleteTrackerText &&
            edit?.additions == 0 &&
            edit.deletions == 0
        val trustedTextCounts = fromText?.takeUnless {
            suspiciousTrackerZero && it[0] == 0 && it[1] == 0
        }
        val fromDiff = unifiedDiffCounts(card, path)
        val fromProtocol = patch?.let { intArrayOf(it.int("additions") ?: -1, it.int("deletions") ?: -1) }
        val fromInput = if (recoverApproximateCounts || suspiciousTrackerZero) {
            AcpToolInputParser.computeLineDiff(card.rawInput())?.let {
                intArrayOf(it.added, it.removed)
            }
        } else {
            null
        }
        val fromTracker = intArrayOf(edit?.additions ?: -1, edit?.deletions ?: -1)
        val countPair = listOfNotNull(trustedTextCounts, fromDiff, fromProtocol, fromInput, fromTracker)
            .firstOrNull { it[0] >= 0 && it[1] >= 0 }
            ?: intArrayOf(-1, -1)
        ToolItemChange(
            path = path,
            status = status,
            additions = countPair[0],
            deletions = countPair[1],
            before = before,
            after = after,
            fullBefore = fullBefore,
            fullAfter = fullAfter,
        )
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
    val latestFull = HashMap<String, String>()
    val result = LinkedHashMap<Int, List<ChangeEntry>>()
    turnWindows(cards).forEachIndexed { ordinal, window ->
        val entries = toolChangeEntries(window, recoverApproximateCounts = true)
        if (entries.isEmpty()) return@forEachIndexed
        val rebuilt = entries.map { entry ->
            val key = panelPath(basePath, entry.path)
            val prior = latestFull[key]
            val before = when {
                entry.hasFullSnapshot && entry.beforeText != null -> entry.beforeText
                prior != null -> prior
                entry.status == ChangeStatus.ADDED -> ""
                else -> entry.beforeText.takeIf { entry.hasFullSnapshot }
            }
            val after = when {
                entry.hasFullSnapshot && entry.afterText != null -> entry.afterText
                entry.status == ChangeStatus.DELETED -> ""
                else -> applyWindowEdits(window, entry.path, before, basePath)
            }
            val complete = before != null && after != null
            val derivedCounts = if (complete) ToolEditTracker.diffLineCounts(before, after) else null
            val counts = derivedCounts
                ?.takeIf { it[0] >= 0 && it[1] >= 0 }
                ?: intArrayOf(entry.additions, entry.deletions)
            if (after != null) {
                if (entry.status == ChangeStatus.DELETED) latestFull.remove(key) else latestFull[key] = after
            }
            entry.copy(
                path = key,
                additions = counts[0],
                deletions = counts[1],
                beforeText = before ?: entry.beforeText,
                afterText = after ?: entry.afterText,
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
    val before = beforeText ?: return this
    val after = afterText ?: return this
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

private fun preferredTurnChange(existing: ChangeEntry, rebuilt: ChangeEntry?): ChangeEntry {
    val normalized = existing.normalizedTurnCounts()
    if (rebuilt == null) return normalized
    val candidate = rebuilt.normalizedTurnCounts()
    val existingHasCounts = normalized.hasTurnChangeCounts()
    val candidateHasCounts = candidate.hasTurnChangeCounts()
    val existingTextIsStale = normalized.hasFullSnapshot &&
        normalized.beforeText == normalized.afterText
    if (existingHasCounts && !existingTextIsStale) {
        if (!normalized.hasFullSnapshot && candidate.hasFullSnapshot && candidateTextIsUsable(candidate)) {
            return candidate
        }
        return normalized
    }
    if (candidate.hasFullSnapshot && candidateTextIsUsable(candidate)) return candidate
    if (candidateHasCounts) {
        return normalized.copy(
            status = candidate.status,
            additions = candidate.additions,
            deletions = candidate.deletions,
        )
    }
    return normalized
}

private fun candidateTextIsUsable(change: ChangeEntry): Boolean {
    val before = change.beforeText ?: return false
    val after = change.afterText ?: return false
    return before != after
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
    initial: String?,
    basePath: String?,
): String? {
    val key = panelPath(basePath, path)
    var current = initial
    var applied = false
    window.asSequence()
        .filterIsInstance<ToolItem>()
        .filter { it.isFileEdit() }
        .filter { it.status() == null || it.status() == ToolCallStatus.COMPLETED }
        .sortedBy { it.createdAt }
        .forEach { card ->
            val tracked = card.displayFileEdits().firstOrNull {
                panelPath(basePath, it.path) == key && it.hasFullText
            }
            if (tracked != null) {
                current = tracked.afterText
                applied = true
                return@forEach
            }
            val displayPath = card.displayPath()?.takeIf { it.isNotBlank() } ?: return@forEach
            if (panelPath(basePath, displayPath) != key) return@forEach
            val body = writtenContent(card)
            if (body != null) {
                current = body
                applied = true
                return@forEach
            }
            val replacement = textReplacement(card) ?: return@forEach
            val base = current ?: return@forEach
            val next = applyReplacement(base, replacement) ?: return@forEach
            current = next
            applied = true
        }
    return if (applied) current else null
}

private data class TextReplacement(val old: String, val new: String, val all: Boolean)

private fun textReplacement(card: ToolItem): TextReplacement? {
    val input = card.rawInput() as? JsonObject ?: return null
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
    val all = (input["replaceAll"] as? JsonPrimitive)?.booleanOrNull == true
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

private fun statusOf(card: ToolItem, patchType: String?, existedBefore: Boolean?, before: String?): ChangeStatus {
    val wholeFileWrite = AcpToolInputParser.isWholeFileWrite(card.rawInput())
    return when {
        patchType == "add" -> ChangeStatus.ADDED

        patchType == "delete" -> ChangeStatus.DELETED

        // The write tool reports whether its target existed before writing;
        // that report outranks every heuristic below.
        existedBefore == true -> ChangeStatus.MODIFIED

        existedBefore == false -> ChangeStatus.ADDED

        before != null && before.isEmpty() -> ChangeStatus.ADDED

        // No patch and no flag: a whole-file write is the create shape, an
        // oldString/newString pair is an edit of a file that already existed.
        wholeFileWrite -> ChangeStatus.ADDED

        else -> ChangeStatus.MODIFIED
    }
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
    private var fullBefore = false
    private var fullAfter = false
    private var lastAdditions: Int? = null
    private var lastDeletions: Int? = null

    fun add(
        status: ChangeStatus,
        additions: Int,
        deletions: Int,
        before: String?,
        after: String?,
        fullBefore: Boolean,
        fullAfter: Boolean,
    ) {
        if (touchCount == 0) {
            this.status = status
            beforeText = before
            this.fullBefore = fullBefore
        }
        touchCount++
        // A later card without a full after side invalidates the earlier copy:
        // keeping it would present an intermediate version as the latest one.
        afterText = after
        this.fullAfter = fullAfter
        lastAdditions = additions.takeIf { it >= 0 }
        lastDeletions = deletions.takeIf { it >= 0 }
    }

    fun toEntry(): ChangeEntry {
        val derived = if (beforeText != null && afterText != null) {
            ToolEditTracker.diffLineCounts(beforeText, afterText)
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
            status = status,
            additions = counts[0],
            deletions = counts[1],
            beforeText = beforeText,
            afterText = afterText,
            hasFullSnapshot = fullBefore && fullAfter,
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
