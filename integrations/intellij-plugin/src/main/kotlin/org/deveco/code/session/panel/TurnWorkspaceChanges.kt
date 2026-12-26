package org.deveco.code.session.panel

import org.deveco.code.acp.DevEcoHttpApi
import org.deveco.code.session.tool.ToolEditTracker
import java.util.concurrent.ConcurrentHashMap

/**
 * Worktree files touched while a turn runs.
 *
 * Edit cards only describe read/edit/write/apply_patch calls. A shell command
 * or an external tool can write the same worktree without producing one. VFS
 * events are the only local signal for those writes, so the panel records them
 * here and folds them into the turn snapshot at capture time.
 */
internal class TurnWorkspaceObserver {
    private val changes = ConcurrentHashMap<String, ObservedWorkspaceChange>()
    private val beforeSnapshots = ConcurrentHashMap<String, ChangeFileSide>()

    @Synchronized
    fun captureBefore(path: String, before: ChangeFileSide) {
        beforeSnapshots.putIfAbsent(path, before)
    }

    @Synchronized
    fun record(path: String, status: ChangeStatus, evidence: List<ChangeEvidence> = emptyList()) {
        val before = beforeSnapshots.remove(path)
        changes.compute(path) { _, previous ->
            val nextStatus = nextObservedStatus(previous?.status, status) ?: return@compute null
            ObservedWorkspaceChange(
                status = nextStatus,
                before = previous?.before ?: before
                    ?: ChangeFileSide(false, null).takeIf { nextStatus == ChangeStatus.ADDED },
                evidence = normalizedChangeEvidence(previous?.evidence.orEmpty() + evidence),
            )
        }
    }

    /** Snapshot and reset in one step so the next turn does not inherit these. */
    @Synchronized
    fun drain(): Map<String, ObservedWorkspaceChange> {
        beforeSnapshots.clear()
        if (changes.isEmpty()) return emptyMap()
        val drained = changes.toMap()
        changes.clear()
        return drained
    }

    @Synchronized
    fun clear() {
        changes.clear()
        beforeSnapshots.clear()
    }
}

internal data class ObservedWorkspaceChange(
    val status: ChangeStatus,
    val before: ChangeFileSide? = null,
    val evidence: List<ChangeEvidence> = emptyList(),
)

/** IDE project metadata is not a model edit and must not block turn undo. */
internal fun isTurnWorkspaceMetadataPath(path: String): Boolean = path.split('/').any { it == ".git" || it == ".idea" }

/**
 * Net effect of repeated events on one path. Create-then-delete leaves no
 * change; delete-then-create is a modification of the original file.
 */
internal fun nextObservedStatus(previous: ChangeStatus?, next: ChangeStatus): ChangeStatus? = when {
    previous == null -> next
    previous == ChangeStatus.ADDED && next == ChangeStatus.DELETED -> null
    previous == ChangeStatus.DELETED && next == ChangeStatus.ADDED -> ChangeStatus.MODIFIED
    previous == ChangeStatus.ADDED -> ChangeStatus.ADDED
    next == ChangeStatus.DELETED -> ChangeStatus.DELETED
    else -> ChangeStatus.MODIFIED
}

/**
 * Merges a turn's tool entries with observed worktree writes and the backend's
 * turn diff.
 *
 * Precedence: a previously stored snapshot for the same turn keeps entries the
 * fresh capture no longer sees; a fresh tool entry replaces the stored one but
 * keeps a complete stored snapshot when it only carries a hunk; the backend
 * diff may repair counts or add files no tool card knew about; VFS observations
 * supply complete sides when their before-events captured them. A diff hunk
 * alone is never promoted to a complete file snapshot.
 */
internal fun mergeWorkspaceTurnChanges(
    previous: List<ChangeEntry>,
    entries: List<ChangeEntry>,
    observed: Map<String, ObservedWorkspaceChange>,
    diffs: List<DevEcoHttpApi.FileEditDiff>,
    basePath: String?,
    readCurrentFile: (String) -> ChangeFileSide? = { path ->
        resolveTurnChangePath(basePath, path)?.let(::readTurnChangeFile)
    },
): List<ChangeEntry> {
    if (entries.isEmpty() && previous.isEmpty() && observed.isEmpty() && diffs.isEmpty()) return emptyList()
    val merged = LinkedHashMap<String, ChangeEntry>()
    previous.forEach { merged[panelPath(basePath, it.path)] = it.copy(path = panelPath(basePath, it.path)) }
    entries.forEach { entry ->
        val key = panelPath(basePath, entry.path)
        val fresh = entry.copy(path = key)
        val stored = merged[key]
        merged[key] = if (stored != null && stored.hasFullSnapshot && !fresh.hasFullSnapshot) {
            stored.withRefreshedSnapshot(fresh, readCurrentFile(key))
        } else {
            fresh
        }
    }
    diffs.forEach { diff ->
        val key = panelPath(basePath, diff.path)
        val existing = merged[key]
        merged[key] = if (existing != null) {
            existing.withDiff(diff, readCurrentFile(key))
        } else {
            entryFromDiff(key, diff, readCurrentFile(key))
        }
    }
    observed.forEach { (rawPath, observation) ->
        val key = panelPath(basePath, rawPath)
        val observedEntry = entryFromObserved(key, observation, readCurrentFile(key))
            ?: return@forEach
        val existing = merged[key]
        merged[key] = if (existing != null) {
            existing.withObservedSnapshot(observedEntry)
        } else {
            observedEntry
        }
    }
    return merged.values.sortedBy { it.path }
}

/**
 * A turn can be captured more than once. The first pass may drain the VFS
 * observer and store complete sides; the later pass sees no observation and a
 * tool entry built from a hunk. Keep the stored complete before side (still the
 * turn's start) and take the final file content for the after side instead of
 * downgrading the card to non-reversible.
 */
private fun ChangeEntry.withRefreshedSnapshot(fresh: ChangeEntry, current: ChangeFileSide?): ChangeEntry {
    if (isMove || fresh.isMove) return fresh.withEvidence(*evidence.toTypedArray())
    val before = beforeSide() ?: return fresh
    val after = when {
        fresh.status == ChangeStatus.DELETED -> ChangeFileSide(false, null)
        current?.exists == true && current.text != null -> ChangeFileSide(true, current.text)
        fresh.afterText != null && fresh.afterText == afterText -> afterSide() ?: return fresh
        else -> return fresh
    }
    if (before.exists == after.exists && before.text.orEmpty() == after.text.orEmpty()) return fresh
    return fresh.copy(
        beforeText = before.text,
        afterText = after.text,
        hasFullSnapshot = true,
        beforeExists = before.exists,
        afterExists = after.exists,
        isMove = isMove,
        evidence = normalizedChangeEvidence(evidence + fresh.evidence),
    ).normalizedTurnCounts()
}

/**
 * A full-context diff carries complete before/after sides, so it can make an
 * entry reversible even when VFS only saw the file after the write. A hunk-only
 * diff may repair counts but must never be promoted to a snapshot.
 */
private fun ChangeEntry.withDiff(diff: DevEcoHttpApi.FileEditDiff, current: ChangeFileSide?): ChangeEntry {
    val withEvidence = withEvidence(turnDiffEvidence())
    val withCounts = if (!needsTurnCountRecovery()) {
        withEvidence
    } else {
        val additions = diff.additions
        val deletions = diff.deletions
        if (additions < 0 || deletions < 0 || (additions == 0 && deletions == 0)) {
            withEvidence
        } else {
            withEvidence.copy(additions = additions, deletions = deletions)
        }
    }
    if (!diff.fullContext) return withCounts
    val full = entryFromDiff(path, diff, current)
    if (!full.hasFullSnapshot) return withCounts
    return withCounts.copy(
        status = full.status,
        beforeText = preferSnapshotText(withCounts.beforeText, full.beforeText),
        afterText = preferSnapshotText(withCounts.afterText, full.afterText),
        hasFullSnapshot = true,
        beforeExists = full.beforeExists,
        afterExists = full.afterExists,
    ).normalizedTurnCounts()
}

private fun ChangeEntry.withObservedSnapshot(observed: ChangeEntry): ChangeEntry {
    // A later capture of this same turn has the authoritative VFS before/
    // after. Never let an older hunk or identical sides hide it.
    val withEvidence = withEvidence(*observed.evidence.toTypedArray())
    if (!observed.hasReversibleSides() || observed.hasIdenticalSides()) return withEvidence
    val existingAfter = afterSide()
    val observedBefore = observed.beforeSide()
    if (evidenceConfidence == ChangeEvidenceConfidence.AUTHORITATIVE &&
        existingAfter?.exists == true &&
        observed.status == ChangeStatus.MODIFIED
    ) {
        val continuous = observedBefore != null &&
            existingAfter.exists == observedBefore.exists &&
            existingAfter.text != null &&
            existingAfter.text == observedBefore.text
        if (!continuous) return withEvidence
        return withEvidence.copy(
            afterText = observed.afterText,
            afterExists = observed.afterExists,
            hasFullSnapshot = true,
        ).normalizedTurnCounts()
    }
    return withEvidence.copy(
        status = observed.status,
        additions = observed.additions,
        deletions = observed.deletions,
        beforeText = observed.beforeText,
        afterText = observed.afterText,
        hasFullSnapshot = true,
        beforeExists = observed.beforeExists,
        afterExists = observed.afterExists,
    ).normalizedTurnCounts()
}

private fun entryFromDiff(path: String, diff: DevEcoHttpApi.FileEditDiff, current: ChangeFileSide?): ChangeEntry {
    val status = when (diff.status) {
        "added" -> ChangeStatus.ADDED
        "deleted" -> ChangeStatus.DELETED
        else -> ChangeStatus.MODIFIED
    }
    val additions = diff.additions.coerceAtLeast(0)
    val deletions = diff.deletions.coerceAtLeast(0)
    return when (status) {
        ChangeStatus.ADDED -> {
            val after = current?.takeIf { it.exists }?.text
            ChangeEntry(
                path = path,
                status = status,
                additions = additions,
                deletions = deletions,
                beforeText = null,
                afterText = after ?: diff.afterText,
                hasFullSnapshot = after != null,
                beforeExists = false,
                afterExists = true,
                evidence = listOf(turnDiffEvidence()),
            )
        }

        ChangeStatus.DELETED -> {
            val before = diff.beforeText
            val fullBefore = before != null &&
                diff.additions == 0 &&
                textLineCount(before) == diff.deletions
            ChangeEntry(
                path = path,
                status = status,
                additions = additions,
                deletions = deletions,
                beforeText = before,
                afterText = null,
                hasFullSnapshot = fullBefore,
                beforeExists = true,
                afterExists = false,
                evidence = listOf(turnDiffEvidence()),
            )
        }

        ChangeStatus.MODIFIED -> {
            val currentText = current?.takeIf { it.exists }?.text
            ChangeEntry(
                path = path,
                status = status,
                additions = additions,
                deletions = deletions,
                beforeText = carryLeadingBom(diff.beforeText, currentText ?: diff.afterText),
                afterText = preferSnapshotText(currentText, diff.afterText),
                hasFullSnapshot = diff.fullContext && diff.beforeText != null && diff.afterText != null,
                beforeExists = true,
                afterExists = current?.exists ?: true,
                evidence = listOf(turnDiffEvidence()),
            )
        }
    }
}

/**
 * A file the worktree reported but the backend has no diff for. A modification
 * or deletion is reversible only when the before-event supplied its old text.
 */
private fun entryFromObserved(
    path: String,
    observed: ObservedWorkspaceChange,
    current: ChangeFileSide?,
): ChangeEntry? {
    if (observed.status == ChangeStatus.DELETED) {
        val before = observed.before?.takeIf { it.exists }?.text
        val counts = ToolEditTracker.diffLineCounts(before, null)
        return ChangeEntry(
            path = path,
            status = observed.status,
            additions = 0,
            deletions = counts[1].coerceAtLeast(0),
            beforeText = before,
            afterText = null,
            hasFullSnapshot = before != null,
            beforeExists = observed.before?.exists ?: true,
            afterExists = false,
            evidence = observed.evidence,
        )
    }
    return when (observed.status) {
        ChangeStatus.ADDED -> {
            val after = current?.takeIf { it.exists }?.text
            val counts = ToolEditTracker.diffLineCounts("", after)
            ChangeEntry(
                path = path,
                status = observed.status,
                additions = counts[0].coerceAtLeast(0),
                deletions = 0,
                beforeText = null,
                afterText = after,
                hasFullSnapshot = after != null,
                beforeExists = false,
                afterExists = true,
                evidence = observed.evidence,
            )
        }

        ChangeStatus.DELETED -> error("Handled above")

        ChangeStatus.MODIFIED -> {
            val beforeSide = observed.before?.takeIf { it.exists }
            val afterSide = current?.takeIf { it.exists }
            val before = beforeSide?.text
            val after = afterSide?.text
            if (before != null && after != null && before == after) return null
            val complete = before != null && after != null && before != after
            val counts = if (complete) ToolEditTracker.diffLineCounts(before, after) else intArrayOf(0, 0)
            ChangeEntry(
                path = path,
                status = observed.status,
                additions = counts[0].coerceAtLeast(0),
                deletions = counts[1].coerceAtLeast(0),
                beforeText = before,
                afterText = after,
                hasFullSnapshot = complete,
                beforeExists = observed.before?.exists ?: true,
                afterExists = current?.exists ?: true,
                evidence = observed.evidence,
            )
        }
    }
}

private fun textLineCount(text: String): Int =
    if (text.isEmpty()) 0 else text.count { it == '\n' } + if (text.endsWith('\n')) 0 else 1

/**
 * The backend diff text is decoded without a UTF-8 BOM. When the plugin's own
 * snapshot describes the same bytes, keep that snapshot instead: writing the
 * diff text back on undo would silently remove the BOM.
 */
private fun preferSnapshotText(snapshotText: String?, diffText: String?): String? = if (snapshotText != null &&
    diffText != null &&
    canonicalTurnChangeText(snapshotText) == canonicalTurnChangeText(diffText)
) {
    snapshotText
} else {
    diffText
}

/**
 * A modified file that still starts with a BOM almost certainly started with
 * one before the edit. The backend diff drops the marker, so carry it onto the
 * before side rather than making undo write a BOM-less file.
 */
private fun carryLeadingBom(beforeText: String?, afterText: String?): String? {
    if (beforeText == null || afterText == null) return beforeText
    if (afterText.startsWith('\uFEFF') && !beforeText.startsWith('\uFEFF')) {
        return "\uFEFF$beforeText"
    }
    return beforeText
}

private fun canonicalTurnChangeText(text: String): String =
    text.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
