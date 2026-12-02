package org.deveco.code.attention

import java.security.MessageDigest

/**
 * Native notification identity for one delivery.
 *
 * Windows caps `ToastNotification.Tag` at 64 characters and rejects longer
 * values, which would silently drop the toast. Both backends therefore share one
 * key builder: a request id when it fits; otherwise a short hash that is unique
 * per delivery for events without a request id (macOS only re-alerts for a new
 * identifier).
 */
internal fun notificationKey(target: AttentionTarget?, event: AttentionEvent): String {
    val requestId = target?.requestId?.takeIf { it.isNotBlank() }
    if (requestId != null) return clampNotificationKey(requestId)
    // One entry per delivery: macOS only re-alerts for a new identifier, and the
    // host-side dedupe only collapses the same (session, event, detail) inside
    // its window. Later completions therefore stack in the notification center.
    return shortHash("${target?.sessionId ?: "none"}:${event.name.lowercase()}:${System.nanoTime()}")
}

private const val MAX_KEY_LENGTH = 64
private const val HASH_PREFIX = "deveco-"
private const val HASH_HEX_CHARS = 40

/**
 * Maps a raw request id (or any key) to the tag a toast is stored under. Show
 * and close both go through it, so an over-long id can still be closed.
 */
internal fun clampNotificationKey(key: String): String = if (key.length <= MAX_KEY_LENGTH) key else shortHash(key)

private fun shortHash(value: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
    return HASH_PREFIX + digest.joinToString("") { "%02x".format(it) }.take(HASH_HEX_CHARS)
}
