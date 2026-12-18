package org.deveco.code.session.panel

/**
 * Stored card entries merged with the same turn rebuilt from the transcript.
 *
 * A path the stored card never recorded can still be a file the turn really
 * changed, so every rebuilt path joins the group. Callers must reject the whole
 * group when one of those paths cannot be completed safely: writing back the
 * files the card knows about would report a partial revert as success.
 */
internal fun mergeStoredAndRebuiltTurnChanges(
    stored: List<ChangeEntry>,
    rebuilt: List<ChangeEntry>,
    basePath: String?,
): List<ChangeEntry> {
    val rebuiltByPath = rebuilt.associateBy { turnChangeKey(basePath, it.path) }
    val storedPaths = stored.map { turnChangeKey(basePath, it.path) }.toSet()
    val kept = stored.map { change ->
        val key = turnChangeKey(basePath, change.path)
        preferredTurnChange(change.copy(path = key), rebuiltByPath[key]).copy(path = key)
    }
    val extra = rebuilt
        .filter { turnChangeKey(basePath, it.path) !in storedPaths }
        .map { it.copy(path = turnChangeKey(basePath, it.path)) }
    return kept + extra
}

/**
 * One path form for comparing a stored card with the rebuilt turn.
 *
 * [panelPath] returns the raw path when no project root is known, so a Windows
 * card would otherwise never match the same file rebuilt with forward slashes
 * and would join the group twice.
 */
internal fun turnChangeKey(basePath: String?, path: String): String = panelPath(basePath, path).replace('\\', '/')

internal sealed interface TurnChangeUndoResolution {
    data class Ready(val changes: List<ChangeEntry>) : TurnChangeUndoResolution

    /** The whole turn is refused; [detail] names the first unsafe path. */
    data class Rejected(val key: String, val detail: String?) : TurnChangeUndoResolution
}

/**
 * Resolves the group a card may write back.
 *
 * A path the transcript added to this turn is only accepted when it carries
 * two distinct complete sides. A move, a missing side or an identical pair
 * rejects the whole turn before any file is written, so a card can never
 * revert fewer files than the turn changed while reporting success.
 */
internal fun resolveTurnChangesForUndo(
    stored: List<ChangeEntry>,
    rebuilt: List<ChangeEntry>,
    basePath: String?,
): TurnChangeUndoResolution {
    val merged = mergeStoredAndRebuiltTurnChanges(stored, rebuilt, basePath)
    val storedPaths = stored.map { turnChangeKey(basePath, it.path) }.toSet()
    val unsafe = merged.firstOrNull { change ->
        turnChangeKey(basePath, change.path) !in storedPaths &&
            (!change.hasReversibleSides() || change.hasIdenticalSides() || change.isMove)
    } ?: return TurnChangeUndoResolution.Ready(merged)
    return TurnChangeUndoResolution.Rejected(
        key = "session.action.error.turnChangesData",
        detail = turnChangeKey(basePath, unsafe.path),
    )
}
