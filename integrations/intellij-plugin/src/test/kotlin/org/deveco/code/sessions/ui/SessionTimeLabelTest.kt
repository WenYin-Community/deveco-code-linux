package org.deveco.code.sessions.ui

import org.deveco.code.MyMessageBundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Duration
import java.time.Instant

class SessionTimeLabelTest {

    private val now = Instant.parse("2026-12-09T10:00:00Z")

    @Test
    fun `recent timestamps use relative units`() {
        assertEquals(
            MyMessageBundle.message("time.justNow"),
            sessionUpdatedLabel(now.minusSeconds(30).toString(), now),
        )
        assertEquals(
            MyMessageBundle.message("time.minutesAgo", 20),
            sessionUpdatedLabel(now.minus(Duration.ofMinutes(20)).toString(), now),
        )
        assertEquals(
            MyMessageBundle.message("time.hoursAgo", 12),
            sessionUpdatedLabel(now.minus(Duration.ofHours(12)).toString(), now),
        )
        assertEquals(
            MyMessageBundle.message("time.daysAgo", 2),
            sessionUpdatedLabel(now.minus(Duration.ofDays(2)).toString(), now),
        )
    }

    @Test
    fun `invalid or missing timestamps produce no label`() {
        assertNull(sessionUpdatedLabel(null, now))
        assertNull(sessionUpdatedLabel("not-a-timestamp", now))
    }

    @Test
    fun `tooltip timestamp uses a full local date and time`() {
        assertEquals("2026/12/08 21:59:32", sessionUpdatedTimestamp("2026-12-08T21:59:32"))
        assertNull(sessionUpdatedTimestamp(null))
        assertNull(sessionUpdatedTimestamp("not-a-timestamp"))
    }
}
