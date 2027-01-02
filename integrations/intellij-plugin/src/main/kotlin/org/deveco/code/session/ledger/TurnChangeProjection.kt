package org.deveco.code.session.ledger

import org.deveco.code.session.panel.ChangeEntry
import org.deveco.code.session.panel.ChangeStatus
import org.deveco.code.session.tool.ToolEditTracker
import org.deveco.code.util.TextFileSnapshot
import org.deveco.code.util.readTextFileSnapshot

internal data class TurnMutationGroup(
    val pathRaw: String,
    val mutations: List<FileMutationRecord>,
    val continuous: Boolean,
)

internal data class TurnProjectionResult(val changes: List<ChangeEntry>, val ledgerBacked: Boolean)

internal class TurnChangeProjection(
    private val store: FileLedgerStore,
    private val workingDirectory: java.nio.file.Path?,
) {
    fun groups(mutations: List<FileMutationRecord>, turnId: String): List<TurnMutationGroup> {
        val moves = mutations.filter {
            it.state == FileMutationState.COMMITTED &&
                it.role == FileMutationRole.EDIT &&
                it.operation == FileCaptureOperation.MOVE &&
                it.turnId == turnId
        }
        return mutations.filter {
            it.state == FileMutationState.COMMITTED &&
                it.role == FileMutationRole.EDIT &&
                it.operation != FileCaptureOperation.MOVE &&
                it.turnId == turnId
        }.groupBy { ledgerPathKey(it.pathRaw, workingDirectory) }
            .filter { (pathKey, values) ->
                val lastSequence = values.maxOf { it.sequence }
                moves.none { mutation ->
                    mutation.sequence > lastSequence &&
                        (
                            ledgerPathKey(mutation.pathRaw, workingDirectory) == pathKey ||
                                mutation.previousPathRaw?.let {
                                    ledgerPathKey(it, workingDirectory) == pathKey
                                } == true
                            )
                }
            }
            .values.map { values ->
                TurnMutationGroup(
                    pathRaw = values.last().pathRaw,
                    mutations = values,
                    continuous = values.zipWithNext().all { (previous, next) ->
                        previous.afterVersionId == next.beforeVersionId
                    },
                )
            }.sortedBy { it.mutations.first().sequence }
    }

    fun projectResult(mutations: List<FileMutationRecord>, turnId: String): TurnProjectionResult {
        val groups = groups(mutations, turnId)
        val changes = groups.mapNotNull(::entry)
        return TurnProjectionResult(changes, changes.isNotEmpty())
    }

    /**
     * Projects session-wide live workspace changes for non-Git projects by
     * comparing each file's earliest pre-session ledger version against its
     * current content on disk. Files reverted back to their original version
     * are omitted automatically.
     */
    fun projectSessionLive(mutations: List<FileMutationRecord>): List<ChangeEntry> {
        val edits = mutations.filter {
            it.state == FileMutationState.COMMITTED &&
                it.role == FileMutationRole.EDIT &&
                it.operation != FileCaptureOperation.MOVE
        }
        if (edits.isEmpty()) return emptyList()
        return edits
            .groupBy { ledgerPathKey(it.pathRaw, workingDirectory) }
            .values
            .mapNotNull { values ->
                val ordered = values.sortedBy { it.sequence }
                val first = ordered.first()
                val latest = ordered.last()
                val beforeId = first.beforeVersionId
                val before = store.readVersion(beforeId)
                if (!before.exists && beforeId != MISSING_FILE_VERSION) return@mapNotNull null
                val resolved = resolveLedgerPath(latest.pathRaw, workingDirectory) ?: return@mapNotNull null
                val current = store.snapshot(resolved) ?: return@mapNotNull null
                if (beforeId == current.versionId) return@mapNotNull null
                if (before.exists == current.exists && isEmptyContent(before, current)) return@mapNotNull null
                val status = when {
                    !before.exists && current.exists -> ChangeStatus.ADDED
                    before.exists && !current.exists -> ChangeStatus.DELETED
                    else -> ChangeStatus.MODIFIED
                }
                val beforeText = if (before.exists) before.bytes?.let(::textOrNull) else null
                val afterText = if (current.exists) current.bytes?.let(::textOrNull) else null
                val isBinary = (before.exists && beforeText == null) || (current.exists && afterText == null)
                if (isBinary) {
                    ChangeEntry(
                        path = latest.pathRaw,
                        status = status,
                        additions = 0,
                        deletions = 0,
                        beforeText = null,
                        afterText = null,
                        hasFullSnapshot = false,
                        beforeExists = before.exists,
                        afterExists = current.exists,
                        binary = true,
                        ledgerManaged = true,
                        ledgerReversible = false,
                    )
                } else {
                    val counts = ToolEditTracker.diffLineCounts(beforeText.orEmpty(), afterText.orEmpty())
                    ChangeEntry(
                        path = latest.pathRaw,
                        status = status,
                        additions = counts[0],
                        deletions = counts[1],
                        beforeText = beforeText,
                        afterText = afterText,
                        hasFullSnapshot = true,
                        beforeExists = before.exists,
                        afterExists = current.exists,
                        binary = false,
                        noTextDiff = beforeText.orEmpty().isEmpty() && afterText.orEmpty().isEmpty(),
                        ledgerManaged = true,
                        ledgerReversible = false,
                    )
                }
            }
            .sortedBy { it.path }
    }

    /**
     * A card row is a confirmed, content-bearing text change that can be restored
     * as part of the turn. Continuity is scoped to mutations within this turn:
     * an external edit before the turn is that turn's before version, not a
     * reason to suppress its card. Binary, intra-turn discontinuous,
     * missing-version and empty changes stay in the ledger but never enter the
     * card or its undo scope.
     */
    fun isCardEligible(group: TurnMutationGroup): Boolean = resolveEligibleText(group) != null

    private fun entry(group: TurnMutationGroup): ChangeEntry? {
        val content = resolveEligibleText(group) ?: return null
        val latest = group.mutations.last()
        val counts = ToolEditTracker.diffLineCounts(content.beforeText.orEmpty(), content.afterText.orEmpty())
        return ChangeEntry(
            path = group.pathRaw,
            status = when {
                !content.before.exists && content.after.exists -> ChangeStatus.ADDED
                content.before.exists && !content.after.exists -> ChangeStatus.DELETED
                else -> ChangeStatus.MODIFIED
            },
            additions = counts[0],
            deletions = counts[1],
            beforeText = content.beforeText,
            afterText = content.afterText,
            hasFullSnapshot = true,
            beforeExists = content.before.exists,
            afterExists = content.after.exists,
            binary = false,
            ledgerManaged = true,
            ledgerReversible = true,
        )
    }

    private fun resolveEligibleText(group: TurnMutationGroup): EligibleText? {
        if (!group.continuous) return null
        val beforeId = group.mutations.first().beforeVersionId
        val afterId = group.mutations.last().afterVersionId
        if (beforeId == afterId) return null
        val before = store.readVersion(beforeId)
        if (!before.exists && beforeId != MISSING_FILE_VERSION) return null
        val after = store.readVersion(afterId)
        if (!after.exists && afterId != MISSING_FILE_VERSION) return null
        if (isEmptyContent(before, after)) return null
        val beforeText = if (before.exists) before.bytes?.let(::textOrNull) ?: return null else null
        val afterText = if (after.exists) after.bytes?.let(::textOrNull) ?: return null else null
        return EligibleText(before, after, beforeText, afterText)
    }

    private fun isEmptyContent(before: FileContentVersion, after: FileContentVersion): Boolean {
        val beforeEmpty = !before.exists || before.bytes?.isEmpty() == true
        val afterEmpty = !after.exists || after.bytes?.isEmpty() == true
        return beforeEmpty && afterEmpty
    }

    private data class EligibleText(
        val before: FileContentVersion,
        val after: FileContentVersion,
        val beforeText: String?,
        val afterText: String?,
    )
}

internal fun ledgerPathKey(raw: String, workingDirectory: java.nio.file.Path? = null): String {
    val normalizedPath = resolveLedgerPath(raw, workingDirectory)?.toString() ?: raw
    val normalized = normalizedPath.replace('\\', '/').trimEnd('/')
    return if (java.io.File.separatorChar == '\\') normalized.lowercase() else normalized
}

private fun textOrNull(bytes: ByteArray): String? = (readTextFileSnapshot(bytes) as? TextFileSnapshot.Text)?.value
