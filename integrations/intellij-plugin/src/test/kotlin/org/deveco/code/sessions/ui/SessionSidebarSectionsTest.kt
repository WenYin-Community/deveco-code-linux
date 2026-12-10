package org.deveco.code.sessions.ui

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.SessionInfo
import org.deveco.code.session.SessionSortMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(UnstableApi::class)
class SessionSidebarSectionsTest {

    @Test
    fun `pinned and recent are disjoint and sorted by updated time`() {
        val sections = sessionSidebarSections(
            sessions = listOf(
                item("pinned-old", "2026-12-01T10:00:00Z", pinned = true),
                item("recent-old", "2026-12-02T10:00:00Z"),
                item("pinned-new", "2026-12-04T10:00:00Z", pinned = true),
                item("recent-new", "2026-12-03T10:00:00Z"),
            ),
            newSessionIds = emptySet(),
        )

        assertEquals(listOf("pinned-new", "pinned-old"), sections.pinned.map { it.info.sessionId.value })
        assertEquals(listOf("recent-new", "recent-old"), sections.recent.map { it.info.sessionId.value })
        assertTrue(
            sections.pinned.map { it.info.sessionId.value }.intersect(
                sections.recent.map { it.info.sessionId.value }.toSet(),
            ).isEmpty(),
        )
    }

    @Test
    fun `new session stays at the top of recent`() {
        val sections = sessionSidebarSections(
            sessions = listOf(
                item("steady", "2026-12-09T10:00:00Z"),
                item("new", "2026-12-01T10:00:00Z"),
            ),
            newSessionIds = setOf("new"),
        )

        assertEquals(listOf("new", "steady"), sections.recent.map { it.info.sessionId.value })
    }

    @Test
    fun `empty session list produces empty sections`() {
        val sections = sessionSidebarSections(emptyList(), emptySet())

        assertTrue(sections.pinned.isEmpty())
        assertTrue(sections.recent.isEmpty())
    }

    @Test
    fun `manual order overrides updated time`() {
        val sections = sessionSidebarSections(
            sessions = listOf(
                item("old", "2026-12-01T10:00:00Z"),
                item("new", "2026-12-09T10:00:00Z"),
            ),
            newSessionIds = emptySet(),
            recentSortMode = SessionSortMode.MANUAL,
            recentManualOrder = listOf("old", "new"),
        )

        assertEquals(listOf("old", "new"), sections.recent.map { it.info.sessionId.value })
    }

    @Test
    fun `sessions missing from manual order stay at the top`() {
        val sections = sessionSidebarSections(
            sessions = listOf(
                item("ordered", "2026-12-09T10:00:00Z"),
                item("newcomer", "2026-12-01T10:00:00Z"),
            ),
            newSessionIds = emptySet(),
            recentSortMode = SessionSortMode.MANUAL,
            recentManualOrder = listOf("ordered"),
        )

        assertEquals(listOf("newcomer", "ordered"), sections.recent.map { it.info.sessionId.value })
    }

    @Test
    fun `pinned manual order is independent from recent order`() {
        val sections = sessionSidebarSections(
            sessions = listOf(
                item("pinned-old", "2026-12-01T10:00:00Z", pinned = true),
                item("pinned-new", "2026-12-09T10:00:00Z", pinned = true),
                item("recent-old", "2026-12-02T10:00:00Z"),
                item("recent-new", "2026-12-08T10:00:00Z"),
            ),
            newSessionIds = emptySet(),
            pinnedSortMode = SessionSortMode.MANUAL,
            pinnedManualOrder = listOf("pinned-old", "pinned-new"),
            recentSortMode = SessionSortMode.MANUAL,
            recentManualOrder = listOf("recent-old", "recent-new"),
        )

        assertEquals(listOf("pinned-old", "pinned-new"), sections.pinned.map { it.info.sessionId.value })
        assertEquals(listOf("recent-old", "recent-new"), sections.recent.map { it.info.sessionId.value })
    }

    private fun item(id: String, updatedAt: String, pinned: Boolean = false) = SessionItem(
        info = SessionInfo(SessionId(id), "/work", "Title $id", updatedAt),
        pinned = pinned,
    )
}
