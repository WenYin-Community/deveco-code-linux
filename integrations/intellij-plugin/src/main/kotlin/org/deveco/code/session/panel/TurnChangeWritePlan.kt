package org.deveco.code.session.panel

import java.nio.file.Path

internal data class TurnChangeTarget(
    val displayPath: String,
    val path: Path,
    val leave: ChangeFileSide,
    val target: ChangeFileSide,
)

internal data class TurnChangeWrite(
    val displayPath: String,
    val path: Path,
    /** Real content on disk before the write, restored on failure. */
    val backup: ChangeFileSide,
    val target: ChangeFileSide,
)

internal enum class TurnChangeRejectReason {
    DUPLICATE_PATH,
    CONFLICT,
    MIXED_STATE,
}

internal sealed interface TurnChangeWritePlan {
    data class Apply(val writes: List<TurnChangeWrite>) : TurnChangeWritePlan
    data object NoOp : TurnChangeWritePlan
    data class Reject(val reason: TurnChangeRejectReason, val paths: List<String> = emptyList()) : TurnChangeWritePlan
}

/**
 * Plans a card or edit rollback without performing I/O.
 *
 * Every target is checked against the side the card claims is on disk. A card
 * whose files are all already at the target side is an idempotent state sync;
 * a mix of leave/target sides is ambiguous and rejected, never partially
 * written.
 */
internal fun planTurnChangeWrites(
    targets: List<TurnChangeTarget>,
    read: (Path) -> ChangeFileSide?,
): TurnChangeWritePlan {
    if (targets.isEmpty()) return TurnChangeWritePlan.NoOp
    val seen = HashMap<Path, TurnChangeTarget>()
    val unique = ArrayList<TurnChangeTarget>(targets.size)
    for (target in targets) {
        val previous = seen.putIfAbsent(target.path, target)
        if (previous == null) {
            unique += target
        } else if (previous.leave != target.leave || previous.target != target.target) {
            return TurnChangeWritePlan.Reject(
                TurnChangeRejectReason.DUPLICATE_PATH,
                listOf(target.displayPath),
            )
        }
    }

    var allLeave = true
    var allTarget = true
    val writes = ArrayList<TurnChangeWrite>(unique.size)
    for (target in unique) {
        val current = read(target.path)
            ?: return TurnChangeWritePlan.Reject(TurnChangeRejectReason.CONFLICT, listOf(target.displayPath))
        val atLeave = current == target.leave
        val atTarget = current == target.target
        if (!atLeave && !atTarget) {
            return TurnChangeWritePlan.Reject(TurnChangeRejectReason.CONFLICT, listOf(target.displayPath))
        }
        allLeave = allLeave && atLeave
        allTarget = allTarget && atTarget
        if (current.exists && current.text == null) {
            return TurnChangeWritePlan.Reject(TurnChangeRejectReason.CONFLICT, listOf(target.displayPath))
        }
        writes += TurnChangeWrite(
            displayPath = target.displayPath,
            path = target.path,
            backup = current,
            target = target.target,
        )
    }
    return when {
        allTarget -> TurnChangeWritePlan.NoOp

        allLeave -> TurnChangeWritePlan.Apply(writes)

        else -> TurnChangeWritePlan.Reject(
            TurnChangeRejectReason.MIXED_STATE,
            unique.map { it.displayPath },
        )
    }
}
