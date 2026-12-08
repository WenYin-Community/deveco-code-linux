package org.deveco.code.attention

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * The session a desktop notification should reopen when its toast is clicked.
 *
 * Only identifiers travel through the OS: the renderer-side notification is
 * still validated against the live session list before anything is opened.
 */
data class AttentionTarget(
    val sessionId: String,
    val projectPath: String? = null,
    val title: String? = null,
    val requestId: String? = null,
)

/**
 * The activation URI carried by a Windows toast.
 *
 * Kept as a pure object so the format can be tested without starting the IDE
 * or touching the registry. The URI is deliberately small: session id, project
 * path, optional title/request id. All values are URL encoded because project
 * paths routinely contain spaces and backslashes.
 */
internal object AttentionActivation {
    const val SCHEME: String = "deveco-attention"

    private const val HOST: String = "open"
    private const val MAX_PROJECT_PATH = 4096
    private const val MAX_TITLE = 80
    private const val MAX_REQUEST_ID = 512

    /**
     * Option ids that can round-trip through a toast activation. Both builders
     * must only render buttons whose id satisfies this, otherwise the click is
     * accepted by the renderer and rejected by [parseAction].
     */
    internal val ATTENTION_OPTION_ID = Regex("[A-Za-z0-9._:-]{1,64}")

    fun uri(target: AttentionTarget): String {
        val params =
            buildList {
                add("sessionId" to target.sessionId)
                target.projectPath?.takeIf { it.isNotBlank() }?.let { add("projectPath" to it) }
                target.title?.takeIf { it.isNotBlank() }?.let { add("title" to it) }
                target.requestId?.takeIf { it.isNotBlank() }?.let { add("requestId" to it) }
            }.joinToString("&") { (key, value) ->
                "$key=${URLEncoder.encode(value, StandardCharsets.UTF_8)}"
            }
        return "$SCHEME://$HOST?$params"
    }

    fun parse(url: String): AttentionTarget? {
        if (url.length > 8192) return null
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        if (!uri.scheme.equals(SCHEME, ignoreCase = true)) return null
        if (!uri.host.equals(HOST, ignoreCase = true)) return null
        val query = parseQuery(uri.rawQuery ?: return null)
        val sessionId =
            query["sessionId"]?.takeIf { it.startsWith("ses") && it.length <= 256 } ?: return null
        val projectPath = query["projectPath"]
        if (projectPath != null &&
            (projectPath.isBlank() || projectPath.length > MAX_PROJECT_PATH || projectPath.hasControlCharacter())
        ) {
            return null
        }
        val title = query["title"]
        if (title != null && (title.isBlank() || title.length > MAX_TITLE || title.hasControlCharacter())) {
            return null
        }
        val requestId = query["requestId"]
        if (requestId != null &&
            (requestId.isBlank() || requestId.length > MAX_REQUEST_ID || requestId.hasControlCharacter())
        ) {
            return null
        }
        return AttentionTarget(sessionId, projectPath, title, requestId)
    }

    /**
     * Parses the action a toast activation asks for. `Answer` carries the ACP
     * option id; a URI with no answer is a plain body click. Completion/error
     * toasts carry no controls, so any leftover `reply` argument is ignored.
     */
    fun parseAction(url: String): Pair<AttentionTarget, AttentionAction>? {
        val target = parse(url) ?: return null
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val query = parseQuery(uri.rawQuery ?: return null)
        val answer = query["answer"]
        if (answer != null) {
            // An answer whose id cannot round-trip is a forged/stale activation.
            return answer.takeIf { ATTENTION_OPTION_ID.matches(it) }
                ?.let { target to AttentionAction.Answer(it) }
        }
        return target to AttentionAction.Open
    }

    private fun parseQuery(raw: String): Map<String, String> = raw.split("&").mapNotNull { part ->
        val separator = part.indexOf('=')
        if (separator <= 0) return@mapNotNull null
        val key = decode(part.substring(0, separator)) ?: return@mapNotNull null
        val value = decode(part.substring(separator + 1)) ?: return@mapNotNull null
        key to value
    }.toMap()

    private fun decode(value: String): String? = runCatching {
        URLDecoder.decode(value, StandardCharsets.UTF_8)
    }.getOrNull()

    private fun String.hasControlCharacter(): Boolean = any { it.code < 0x20 || it.code == 0x7f }
}
