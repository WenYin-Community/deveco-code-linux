package org.deveco.code.sessions.ui

import com.intellij.DynamicBundle
import org.deveco.code.MyMessageBundle
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal fun sessionUpdatedLabel(updatedAt: String?, now: Instant = Instant.now()): String? {
    val instant = parseSessionInstant(updatedAt) ?: return null
    val elapsed = Duration.between(instant, now).let { if (it.isNegative) Duration.ZERO else it }
    val minutes = elapsed.toMinutes()
    val hours = elapsed.toHours()
    val days = elapsed.toDays()
    return when {
        minutes < 1 -> MyMessageBundle.message("time.justNow")
        minutes < 60 -> MyMessageBundle.message("time.minutesAgo", minutes)
        hours < 24 -> MyMessageBundle.message("time.hoursAgo", hours)
        days < 7 -> MyMessageBundle.message("time.daysAgo", days)
        else -> formatDate(instant, now)
    }
}

internal fun sessionUpdatedTimestamp(updatedAt: String?): String? {
    val instant = parseSessionInstant(updatedAt) ?: return null
    return instant.atZone(ZoneId.systemDefault()).format(SESSION_TOOLTIP_TIMESTAMP)
}

private fun parseSessionInstant(updatedAt: String?): Instant? {
    if (updatedAt.isNullOrBlank()) return null
    val zone = ZoneId.systemDefault()
    return runCatching { Instant.parse(updatedAt) }.getOrNull()
        ?: runCatching { OffsetDateTime.parse(updatedAt).toInstant() }.getOrNull()
        ?: runCatching { LocalDateTime.parse(updatedAt).atZone(zone).toInstant() }.getOrNull()
        ?: runCatching { LocalDate.parse(updatedAt).atStartOfDay(zone).toInstant() }.getOrNull()
}

private val SESSION_TOOLTIP_TIMESTAMP = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss")

private fun formatDate(instant: Instant, now: Instant): String {
    val locale = DynamicBundle.getLocale()
    val zone = ZoneId.systemDefault()
    val date = instant.atZone(zone).toLocalDate()
    val currentYear = now.atZone(zone).year
    val patternKey = if (date.year == currentYear) {
        "time.pattern.compact.thisYear"
    } else {
        "time.pattern.compact.earlier"
    }
    return date.format(DateTimeFormatter.ofPattern(MyMessageBundle.message(patternKey), locale))
}
