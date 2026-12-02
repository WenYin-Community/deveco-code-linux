package org.deveco.code.session.ui.messages

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

internal class MessageTimeFormatterTest {
    private fun timestamp(year: Int, month: Int, day: Int, hour: Int = 10): Long =
        LocalDateTime.of(year, month, day, hour, 20).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    @Test
    fun `compact timestamps match result panel time ladder`() {
        val now = timestamp(2026, 11, 30, 18)

        assertEquals("10:20", MessageTimeFormatter.formatCompact(timestamp(2026, 11, 30), now))
        assertEquals("Yesterday 10:20", MessageTimeFormatter.formatCompact(timestamp(2026, 11, 29), now))
        assertEquals("Nov 14", MessageTimeFormatter.formatCompact(timestamp(2026, 11, 14), now))
        assertEquals("Nov 14, 2025", MessageTimeFormatter.formatCompact(timestamp(2025, 11, 14), now))
    }
}
