package org.deveco.code.session.ledger

import java.nio.file.Path

internal class TurnRestorePlanner(
    private val workingDirectory: Path?,
    private val store: FileLedgerStore,
    private val projection: TurnChangeProjection,
    private val effectiveMutations: (String) -> List<FileMutationRecord>,
) {
    fun prepare(branchId: String, turnId: String, undo: Boolean): LedgerRestorePlan {
        val mutations = effectiveMutations(branchId)
        val groups = projection.groups(mutations, turnId).filter(projection::isCardEligible)
        if (groups.isEmpty()) {
            return LedgerRestorePlan(
                branchId = branchId,
                turnId = turnId,
                actions = emptyList(),
                blocked = emptyMap(),
            )
        }
        val blocked = LinkedHashMap<String, LedgerRestoreBlock>()
        val actions = ArrayList<LedgerRestoreAction>()
        for (group in groups) {
            val expected = if (undo) group.mutations.last().afterVersionId else group.mutations.first().beforeVersionId
            val target = if (undo) group.mutations.first().beforeVersionId else group.mutations.last().afterVersionId
            if (!store.hasVersion(expected) || !store.hasVersion(target)) {
                blocked[group.pathRaw] = LedgerRestoreBlock.Unsupported(group.pathRaw)
                continue
            }
            val path = resolveLedgerPath(group.pathRaw, workingDirectory)
            val current = path?.let(store::snapshot)
            if (path == null || current == null) {
                blocked[group.pathRaw] = LedgerRestoreBlock.Unsupported(group.pathRaw)
                continue
            }
            val head = headVersion(mutations, ledgerPathKey(group.pathRaw, workingDirectory))
            val expectedHead = expected
            if (head != expectedHead && head != target) {
                blocked[group.pathRaw] = LedgerRestoreBlock.LaterTurnConflict(group.pathRaw)
                continue
            }
            if (current.versionId == target) continue
            if ((head == expectedHead && current.versionId != expected) ||
                (head == target && current.versionId != target)
            ) {
                blocked[group.pathRaw] = LedgerRestoreBlock.Conflict(group.pathRaw)
                continue
            }
            actions += LedgerRestoreAction(group.pathRaw, path, expected, target)
        }
        return LedgerRestorePlan(branchId, turnId, null, actions, blocked)
    }

    private fun headVersion(
        mutations: List<FileMutationRecord>,
        pathKey: String,
    ): String? {
        var head: String? = null
        for (mutation in mutations) {
            if (mutation.role == FileMutationRole.EDIT &&
                mutation.previousPathRaw != null &&
                ledgerPathKey(mutation.previousPathRaw, workingDirectory) == pathKey
            ) {
                head = MISSING_FILE_VERSION
            }
            if (ledgerPathKey(mutation.pathRaw, workingDirectory) == pathKey) {
                head = mutation.afterVersionId
            }
        }
        return head
    }
}
