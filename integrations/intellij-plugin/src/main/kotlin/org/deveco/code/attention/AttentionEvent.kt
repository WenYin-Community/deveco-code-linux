package org.deveco.code.attention

/** Session events that can raise a desktop notification. */
internal enum class AttentionEvent {
    DONE,
    ERROR,
    PERMISSION,
    QUESTION,
}

/**
 * One attention request raised by the session layer.
 *
 * [detail] is optional user-facing context (for example the localized permission
 * prompt title); for questions it may carry the backend's question title, which
 * is model-generated. The notifier builds the notification text from the event
 * and uses [detail] as a fallback body.
 */
internal data class AttentionRequest(
    val event: AttentionEvent,
    val sessionId: String,
    val detail: String? = null,
    /**
     * Stable id of the underlying request (permission prompt id). Distinct
     * requests with the same localized title must still notify separately;
     * a replay of the same request collapses.
     */
    val requestId: String? = null,
    /** Buttons rendered on a PERMISSION toast; empty for every other event. */
    val choices: List<AttentionChoice> = emptyList(),
)
