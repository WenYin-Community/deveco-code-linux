package org.deveco.code.sessions.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class SessionCardStatusTest {

    @Test
    fun `completed normal session has no trailing status`() {
        assertEquals(SessionCardStatus(), sessionCardStatus(running = false, abnormal = false, unread = false))
    }

    @Test
    fun `running abnormal and unread states compose independently`() {
        assertEquals(
            SessionCardStatus(running = true, abnormal = true, unread = true),
            sessionCardStatus(running = true, abnormal = true, unread = true),
        )
    }

    @Test
    fun `unread and abnormal remain visible without running`() {
        assertEquals(
            SessionCardStatus(abnormal = true, unread = true),
            sessionCardStatus(running = false, abnormal = true, unread = true),
        )
    }
}
