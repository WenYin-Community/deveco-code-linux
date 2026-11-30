package org.deveco.code.session.usage

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.deveco.code.session.model.configuration.SessionConfiguration

@Stable
internal class TokenUsage(private val configuration: SessionConfiguration) {
    // Server-reported session context usage: the last UsageUpdate, or the value
    // restored from the ACP cache / HTTP replay. Model changes deliberately keep
    // these — they remain the session's best known numbers (exact while an
    // in-flight turn still runs the old model) and the next UsageUpdate overwrites
    // them, so the context ring never blanks out across a model switch.
    var usedTokens by mutableLongStateOf(0L)
        private set
    var totalTokens by mutableLongStateOf(0L)
        private set
    var memoryLimitReached by mutableStateOf(false)
        private set

    val customTokenLimit: Long
        get() = configuration.tokenLimit

    val effectiveTotalTokens: Long
        get() = if (customTokenLimit > 0) customTokenLimit else totalTokens

    fun accept(used: Long, size: Long): Boolean {
        if (used == 0L && usedTokens > 0L) {
            if (size > 0L) totalTokens = size
            return false
        }
        usedTokens = used
        totalTokens = size
        recalculateMemoryLimit()
        return true
    }

    fun setCustomLimit(limit: Long) {
        configuration.tokenLimit = limit
        recalculateMemoryLimit()
    }

    fun restore(used: Long, total: Long, customLimit: Long) {
        usedTokens = used
        totalTokens = total
        if (customLimit > 0) configuration.tokenLimit = customLimit
        recalculateMemoryLimit()
    }

    fun recalculateMemoryLimit() {
        val effectiveTotal = effectiveTotalTokens
        memoryLimitReached = effectiveTotal > 0 &&
            usedTokens > 0 &&
            usedTokens.toDouble() / effectiveTotal.toDouble() >= 1.0
    }

    fun clear() {
        usedTokens = 0L
        totalTokens = 0L
        configuration.tokenLimit = 0L
        memoryLimitReached = false
    }
}
