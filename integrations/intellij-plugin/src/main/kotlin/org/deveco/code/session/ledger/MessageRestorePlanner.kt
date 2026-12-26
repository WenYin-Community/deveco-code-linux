package org.deveco.code.session.ledger

import java.nio.file.Path

internal class MessageRestorePlanner(
    private val store: FileLedgerStore,
    private val workingDirectory: Path?,
    private val events: () -> List<LedgerEvent>,
    private val effectiveMutations: (String) -> List<FileMutationRecord>,
    private val messageSequence: (String, String) -> Long?,
    private val messageOrder: (String) -> Map<String, Long>,
) {
    fun prepare(parentBranchId: String, messageId: String, turnId: String): MessageRestorePlan {
        val order = messageOrder(parentBranchId)
        val markedBoundary = order[messageId]
        val boundary = markedBoundary ?: messageSequence(parentBranchId, messageId)
            ?: effectiveMutations(parentBranchId).filter { it.turnId == turnId }.minOfOrNull { it.sequence }
            ?: (
                events().maxOfOrNull { event ->
                    maxOf(event.sequence, event.mutation?.sequence ?: 0L)
                } ?: 0L
                ) + 1
        val mutations = effectiveMutations(parentBranchId)
        val removedTurnIds = LinkedHashSet<String>()
        if (markedBoundary != null) {
            order.filterValues { it >= markedBoundary }.keys.forEach(removedTurnIds::add)
        } else {
            mutations.filter { it.sequence >= boundary && !it.turnId.isNullOrBlank() }
                .forEach { removedTurnIds += it.turnId.orEmpty() }
        }
        if (turnId.isNotBlank()) removedTurnIds += turnId
        val removedMutations = mutations.filter { it.turnId in removedTurnIds }
        val continuity = ledgerMutationContinuity(removedMutations, workingDirectory)
        val discontinuous = continuity.brokenPaths
        val before = continuity.before.mapValuesTo(LinkedHashMap()) { (_, state) ->
            PathVersion(state.pathRaw, state.versionId)
        }
        val after = LinkedHashMap<String, PathVersion>()
        mutations.forEach { applyToState(after, it) }
        val affected = LinkedHashSet<String>()
        removedMutations.forEach { mutation ->
            affected += ledgerPathKey(mutation.pathRaw, workingDirectory)
            mutation.previousPathRaw?.let { affected += ledgerPathKey(it, workingDirectory) }
        }
        val actions = ArrayList<LedgerRestoreAction>()
        val items = ArrayList<MessageRestoreItem>()
        for (key in affected) {
            val targetState = before[key]
            val expectedState = after[key]
            val pathRaw = expectedState?.pathRaw ?: targetState?.pathRaw ?: key
            val path = resolveLedgerPath(pathRaw, workingDirectory)
            val current = path?.let(store::snapshot)
            if (path == null || current == null) {
                items += MessageRestoreItem(pathRaw, MessageRestoreDisposition.UNSUPPORTED)
                continue
            }
            val target = targetState?.versionId ?: MISSING_FILE_VERSION
            val expected = expectedState?.versionId ?: MISSING_FILE_VERSION
            when {
                current.versionId == target -> items += MessageRestoreItem(pathRaw, MessageRestoreDisposition.UNCHANGED)

                key in discontinuous -> items += MessageRestoreItem(
                    pathRaw,
                    MessageRestoreDisposition.UNSUPPORTED,
                )

                !store.hasVersion(target) || !store.hasVersion(expected) ->
                    items += MessageRestoreItem(pathRaw, MessageRestoreDisposition.UNSUPPORTED)

                current.versionId != expected -> items += MessageRestoreItem(
                    pathRaw,
                    MessageRestoreDisposition.KEEP_CURRENT,
                )

                target == MISSING_FILE_VERSION -> {
                    items += MessageRestoreItem(pathRaw, MessageRestoreDisposition.DELETE)
                    actions += LedgerRestoreAction(pathRaw, path, expected, target)
                }

                !current.exists -> {
                    items += MessageRestoreItem(pathRaw, MessageRestoreDisposition.RECREATE)
                    actions += LedgerRestoreAction(pathRaw, path, expected, target)
                }

                else -> {
                    items += MessageRestoreItem(pathRaw, MessageRestoreDisposition.RESTORE)
                    actions += LedgerRestoreAction(pathRaw, path, expected, target)
                }
            }
        }
        val hasUnrestorable = items.any {
            it.disposition == MessageRestoreDisposition.KEEP_CURRENT ||
                it.disposition == MessageRestoreDisposition.UNSUPPORTED
        }
        return MessageRestorePlan(
            parentBranchId = parentBranchId,
            messageId = messageId,
            forkSequence = boundary,
            excludedTurnIds = removedTurnIds,
            actions = if (hasUnrestorable) emptyList() else actions,
            items = items,
        )
    }

    private fun applyToState(
        state: MutableMap<String, PathVersion>,
        mutation: FileMutationRecord,
    ) {
        if (mutation.operation == FileCaptureOperation.MOVE) {
            mutation.previousPathRaw?.let {
                state[ledgerPathKey(it, workingDirectory)] = PathVersion(it, MISSING_FILE_VERSION)
            }
        }
        state[ledgerPathKey(mutation.pathRaw, workingDirectory)] =
            PathVersion(mutation.pathRaw, mutation.afterVersionId)
    }

    private data class PathVersion(val pathRaw: String, val versionId: String)
}
