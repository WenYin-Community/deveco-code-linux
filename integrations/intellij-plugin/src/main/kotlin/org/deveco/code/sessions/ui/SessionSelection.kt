package org.deveco.code.sessions.ui

// Multi-select view state for the sessions list. `shiftRange` remembers the
// rows added by the last shift-click so the next shift-click can replace that
// range instead of accumulating stale selections.
internal data class SessionSelection(
    val checkedIds: Set<String> = emptySet(),
    val anchorId: String? = null,
    val shiftRange: Set<String> = emptySet(),
)

internal fun sessionSelectionClick(
    orderedIds: List<String>,
    current: SessionSelection,
    targetId: String,
    shift: Boolean,
): SessionSelection {
    val range = if (shift) shiftSelectionRange(orderedIds, current.anchorId, targetId) else null
    return when {
        range == null -> current.copy(
            checkedIds = if (targetId in current.checkedIds) {
                current.checkedIds - targetId
            } else {
                current.checkedIds + targetId
            },
            anchorId = targetId,
            shiftRange = emptySet(),
        )

        // Repeating the same shift-click clears the range again.
        range == current.shiftRange -> current.copy(
            checkedIds = current.checkedIds - range,
            shiftRange = emptySet(),
        )

        else -> current.copy(
            checkedIds = (current.checkedIds - current.shiftRange) + range,
            shiftRange = range,
        )
    }
}

// Inclusive range between the anchor and target in the visible row order.
// Returns null when shift-click cannot extend a range, for example when the
// anchor was hidden by collapsing its group.
internal fun shiftSelectionRange(orderedIds: List<String>, anchorId: String?, targetId: String): Set<String>? {
    val anchorIndex = anchorId?.let(orderedIds::indexOf)?.takeIf { it >= 0 } ?: return null
    val targetIndex = orderedIds.indexOf(targetId).takeIf { it >= 0 } ?: return null
    return orderedIds.subList(minOf(anchorIndex, targetIndex), maxOf(anchorIndex, targetIndex) + 1).toSet()
}
