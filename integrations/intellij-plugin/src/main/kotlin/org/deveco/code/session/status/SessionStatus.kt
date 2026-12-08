package org.deveco.code.session.status

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

@Stable
internal class SessionStatus(initialStatusText: String) {
    var statusText by mutableStateOf(initialStatusText)
        private set

    var ready by mutableStateOf(false)
        private set

    var stopping by mutableStateOf(false)
        private set

    var sessionLoading by mutableStateOf(false)
        private set

    var serverTurn by mutableStateOf(false)
        private set

    var retryNotice by mutableStateOf<String?>(null)
        private set

    @Volatile
    var retryNextAt: Long? = null
        private set

    fun loadStarted(statusText: String) {
        sessionLoading = true
        this.statusText = statusText
    }

    fun loadProgressCleared() {
        sessionLoading = false
    }

    fun loadReady(statusText: String) {
        ready = true
        this.statusText = statusText
    }

    fun loadFinished(statusText: String) {
        loadReady(statusText)
        loadProgressCleared()
    }

    fun loadFailed(statusText: String) {
        sessionLoading = false
        ready = false
        this.statusText = statusText
    }

    fun statusChanged(statusText: String) {
        this.statusText = statusText
    }

    fun settleStatus(promptActive: Boolean, respondingText: String, connectedText: String) {
        statusText = if (promptActive) respondingText else connectedText
    }

    fun promptStarted(statusText: String) {
        ready = false
        stopping = false
        this.statusText = statusText
    }

    fun promptSettled(readiness: Boolean, statusText: String) {
        ready = readiness
        stopping = false
        this.statusText = statusText
    }

    fun stopRequested(statusText: String) {
        stopping = true
        this.statusText = statusText
    }

    fun stopReleased() {
        stopping = false
    }

    fun serverTurnChanged(active: Boolean) {
        serverTurn = active
    }

    fun retryNoticeChanged(value: String?, next: Long? = null) {
        retryNotice = value
        retryNextAt = next
    }

    fun clearRetryNotice() {
        retryNotice = null
        retryNextAt = null
    }

    fun recoverySettled(readiness: Boolean) {
        ready = readiness
    }

    fun resetConversation() {
        stopping = false
    }

    fun updateReady(value: Boolean) {
        ready = value
    }

    fun updateStopping(value: Boolean) {
        stopping = value
    }

    fun updateSessionLoading(value: Boolean) {
        sessionLoading = value
    }

    fun updateServerTurn(value: Boolean) {
        serverTurn = value
    }

    fun updateRetryNotice(value: String?) {
        retryNotice = value
        if (value == null) retryNextAt = null
    }
}
