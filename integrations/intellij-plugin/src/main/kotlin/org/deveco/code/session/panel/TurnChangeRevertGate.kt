package org.deveco.code.session.panel

/**
 * Why a turn's change card cannot be reverted, as an existing message key.
 *
 * The card writes the whole turn as one group, so a single file that is a
 * move, or that lacks two distinct complete sides, blocks every file of that
 * turn. Callers surface the returned key instead of a silent disabled button.
 */
internal fun turnChangeRevertBlockedKey(changes: List<ChangeEntry>): String? = when {
    changes.isEmpty() -> "session.action.error.turnChangesData"

    changes.any { it.isMove } -> "session.action.error.turnChangesMove"

    changes.any { !it.hasReversibleSides() || it.hasIdenticalSides() } ->
        "session.action.error.turnChangesData"

    else -> null
}
