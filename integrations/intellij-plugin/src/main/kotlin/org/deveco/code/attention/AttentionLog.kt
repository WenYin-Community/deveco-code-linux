package org.deveco.code.attention

import java.nio.file.Path

/**
 * Stable identifiers shared by every `attention` log line for one delivery, so
 * `idea.log` can be filtered by session or request id when a notification never
 * shows up.
 *
 * Only opaque ids and the event name belong here. Titles, prompts, command text
 * and reply bodies must never be logged: they are user content and end up in
 * support bundles.
 */
internal fun deliveryContext(target: AttentionTarget?, event: AttentionEvent): String =
    "event=${event.name.lowercase()} session=${target?.sessionId ?: "none"} request=${target?.requestId ?: "none"}"

/**
 * Support-bundle-safe label for a path: the last segment only. Full paths stay
 * at DEBUG because `idea.log` ships in support bundles.
 */
internal fun shortPath(path: String?): String = path
    ?.takeIf { it.isNotBlank() }
        ?.let { runCatching { Path.of(it).fileName?.toString() }.getOrNull() }
        ?: "none"
