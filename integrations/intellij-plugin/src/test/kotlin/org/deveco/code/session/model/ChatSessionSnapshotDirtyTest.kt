package org.deveco.code.session.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ChatSessionSnapshotDirtyTest {

    @Test
    fun `a mark raised while a refresh runs keeps the session dirty`() {
        val session = ChatSession("s1")
        assertFalse(session.snapshotDirty)
        assertEquals(0L, session.snapshotDirtyToken())

        session.markSnapshotDirty()
        val startedWith = session.snapshotDirtyToken()
        session.markSnapshotDirty()

        session.clearSnapshotDirty(startedWith)

        assertTrue("a newer mark must survive the older refresh", session.snapshotDirty)
    }

    @Test
    fun `the refresh that sees the newest mark clears it`() {
        val session = ChatSession("s1")
        session.markSnapshotDirty()
        session.markSnapshotDirty()

        session.clearSnapshotDirty(session.snapshotDirtyToken())

        assertFalse(session.snapshotDirty)
        assertEquals(0L, session.snapshotDirtyToken())
    }

    @Test
    fun `clearing a clean session is a no-op`() {
        val session = ChatSession("s1")

        session.clearSnapshotDirty(0L)

        assertFalse(session.snapshotDirty)
    }
}
