@file:OptIn(UnstableApi::class)

package org.deveco.code.sessions.ui

import com.agentclientprotocol.annotations.UnstableApi
import org.deveco.code.session.SessionSortMode

internal data class SessionSidebarSections(val pinned: List<SessionItem>, val recent: List<SessionItem>)

internal fun sessionSidebarSections(
    sessions: List<SessionItem>,
    newSessionIds: Set<String>,
    pinnedSortMode: SessionSortMode = SessionSortMode.RECENT,
    pinnedManualOrder: List<String> = emptyList(),
    recentSortMode: SessionSortMode = SessionSortMode.RECENT,
    recentManualOrder: List<String> = emptyList(),
): SessionSidebarSections {
    val pinned = orderedSessions(
        sessions = sessions.filter { it.pinned },
        newSessionIds = emptySet(),
        sortMode = pinnedSortMode,
        manualOrder = pinnedManualOrder,
    )
    val recent = orderedSessions(
        sessions = sessions.filterNot { it.pinned },
        newSessionIds = newSessionIds,
        sortMode = recentSortMode,
        manualOrder = recentManualOrder,
    )
    return SessionSidebarSections(pinned = pinned, recent = recent)
}

private fun orderedSessions(
    sessions: List<SessionItem>,
    newSessionIds: Set<String>,
    sortMode: SessionSortMode,
    manualOrder: List<String>,
): List<SessionItem> = when (sortMode) {
    SessionSortMode.RECENT -> sessions.sortedWith(byUpdatedAt(newSessionIds))

    SessionSortMode.MANUAL -> {
        val order = manualOrder.withIndex().associate { it.value to it.index }
        sessions.sortedWith(
            compareByDescending<SessionItem> { it.info.sessionId.value in newSessionIds }
                .thenBy { order[it.info.sessionId.value] ?: -1 }
                .thenByDescending { it.info.updatedAt ?: "" }
                .thenBy { it.info.sessionId.value },
        )
    }
}

private fun byUpdatedAt(newSessionIds: Set<String>) = compareByDescending<SessionItem> {
    it.info.sessionId.value in newSessionIds
}.thenByDescending {
    it.info.updatedAt ?: ""
}.thenBy {
    it.info.sessionId.value
}
