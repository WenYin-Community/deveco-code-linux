package org.deveco.code.session.model

import java.net.URI

internal sealed interface SessionLinkTarget {
    data class Http(val url: String) : SessionLinkTarget

    data class Mail(val url: String) : SessionLinkTarget

    data class File(val path: String, val line: Int? = null, val endLine: Int? = null) : SessionLinkTarget
}

private val URI_SCHEME = Regex("^([A-Za-z][A-Za-z0-9+.-]*):")
private val WINDOWS_PATH = Regex("^[A-Za-z]:[\\\\/]")
private val HASH_LINE = Regex("""#L(\d+)(?:-L?(\d+))?$""", RegexOption.IGNORE_CASE)
private val COLON_LINE = Regex(""":(\d+)(?::\d+)?$""")

/**
 * Classifies a Markdown link without opening it. HTTP(S) and mailto are the
 * only executable web schemes; everything else with a scheme is rejected.
 * A link without a scheme is treated as a project file reference, with an
 * optional `#L12-L18` or `:12` line suffix.
 */
internal fun parseSessionLink(raw: String): SessionLinkTarget? {
    val text = raw.trim().removeSurrounding("<", ">").trim()
    if (text.isEmpty()) return null

    val scheme = URI_SCHEME.find(text)?.groupValues?.get(1)?.lowercase()
    if (scheme != null && !WINDOWS_PATH.containsMatchIn(text)) {
        return when (scheme) {
            "http", "https" -> httpTarget(text)

            // Keep the scheme: Desktop.mail / the OS handler require an absolute
            // mailto URI, and dropping it made every mail link silently fail.
            "mailto" -> text.takeIf { it.substringAfter(':', "").isNotBlank() }?.let(SessionLinkTarget::Mail)

            else -> null
        }
    }

    val (pathWithoutHash, hashLine, hashEndLine) = splitHashLine(text)
    val colon = COLON_LINE.find(pathWithoutHash)
    val path = colon?.let { pathWithoutHash.removeRange(it.range) } ?: pathWithoutHash
    val line = hashLine ?: colon?.groupValues?.get(1)?.toIntOrNull()
    val endLine = hashEndLine ?: line
    if (path.isBlank()) return null
    return SessionLinkTarget.File(
        path = path,
        line = line?.takeIf { it > 0 },
        endLine = endLine?.takeIf { it > 0 },
    )
}

private fun httpTarget(url: String): SessionLinkTarget.Http? {
    val uri = runCatching { URI(url) }.getOrNull() ?: return null
    if (uri.host.isNullOrBlank()) return null
    return SessionLinkTarget.Http(uri.toString())
}

private fun splitHashLine(text: String): Triple<String, Int?, Int?> {
    val match = HASH_LINE.find(text) ?: return Triple(text, null, null)
    val start = match.groupValues[1].toIntOrNull()
    val end = match.groupValues[2].toIntOrNull() ?: start
    return Triple(text.substring(0, match.range.first), start, end)
}
