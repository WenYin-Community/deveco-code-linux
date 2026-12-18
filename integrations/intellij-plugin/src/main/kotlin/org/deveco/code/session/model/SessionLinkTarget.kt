package org.deveco.code.session.model

import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

internal sealed interface SessionLinkTarget {
    data class Http(val url: String) : SessionLinkTarget

    data class Mail(val url: String) : SessionLinkTarget

    data class File(val path: String, val line: Int? = null, val endLine: Int? = null) : SessionLinkTarget
}

private val URI_SCHEME = Regex("^([A-Za-z][A-Za-z0-9+.-]*):")
private val WINDOWS_PATH = Regex("^[A-Za-z]:[\\\\/]")
private val HASH_LINE = Regex("""#L(\d+)(?:-L?(\d+))?$""", RegexOption.IGNORE_CASE)
private val COLON_LINE = Regex(""":(\d+)(?::\d+)?$""")
private val NPM_VERSIONED_PACKAGE =
    Regex("""^@[^/\s]+/[^/\s]+@(?:[~^]|>=|<=|>|<|=)?\d+(?:\.\d+){0,2}(?:[-+][0-9A-Za-z.-]+)?$""")
private val HTML_PAGE_EXTENSIONS = setOf("html", "htm", "xhtml")

/**
 * Classifies a Markdown link without opening it. HTTP(S) and mailto are the
 * only executable web schemes; everything else with a scheme is rejected.
 * A link without a scheme is treated as a project file reference, with an
 * optional `#L12-L18` or `:12` line suffix.
 */
internal fun parseSessionLink(raw: String): SessionLinkTarget? {
    val text = raw.trim().removeSurrounding("<", ">").trim()
    if (text.isEmpty()) return null

    if (!WINDOWS_PATH.containsMatchIn(text)) {
        val scheme = URI_SCHEME.find(text)?.groupValues?.get(1)?.lowercase()
        // A single-letter "scheme" followed by an encoded separator is a
        // percent-encoded Windows drive (D:%5C...), not a protocol.
        val encodedDrive = scheme?.length == 1 && text.drop(2).startsWith("%5C", ignoreCase = true)
        if (scheme != null && !encodedDrive) {
            return when (scheme) {
                "http", "https" -> httpTarget(text)

                // Keep the scheme: Desktop.mail / the OS handler require an absolute
                // mailto URI, and dropping it made every mail link silently fail.
                "mailto" -> text.takeIf { it.substringAfter(':', "").isNotBlank() }?.let(SessionLinkTarget::Mail)

                else -> null
            }
        }
    }

    // Local candidates can arrive percent-encoded (`\` -> %5C). Decode once,
    // then re-check: only a revealed Windows drive path may continue; any other
    // decoded scheme stays rejected so encoded `javascript%3A` / `file%3A`
    // cannot bypass the policy above.
    val decoded = decodeLocalLinkPath(text)
    val decodedScheme = URI_SCHEME.find(decoded)?.groupValues?.get(1)?.lowercase()
    if (decodedScheme != null && !WINDOWS_PATH.containsMatchIn(decoded)) return null

    val (pathWithoutHash, hashLine, hashEndLine) = splitHashLine(decoded)
    val colon = COLON_LINE.find(pathWithoutHash)
    val path = colon?.let { pathWithoutHash.removeRange(it.range) } ?: pathWithoutHash
    val line = hashLine ?: colon?.groupValues?.get(1)?.toIntOrNull()
    val endLine = hashEndLine ?: line
    if (path.isBlank()) return null
    if (NPM_VERSIONED_PACKAGE.matches(path.trim())) return null
    return SessionLinkTarget.File(
        path = path,
        line = line?.takeIf { it > 0 },
        endLine = endLine?.takeIf { it > 0 },
    )
}

internal val SessionLinkTarget.File.isHtmlPage: Boolean
    get() {
        if (line != null || endLine != null) return false
        val name = path.substringAfterLast('/').substringAfterLast('\\')
        return name.substringAfterLast('.', "").lowercase() in HTML_PAGE_EXTENSIONS
    }

// Shared with MarkdownLinks preview resolution. `+` is protected so literal
// plus signs in file names survive; invalid %NN sequences fall back to the
// original value instead of failing the whole link.
internal fun decodeLocalLinkPath(value: String): String = runCatching {
    URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8)
}.getOrDefault(value)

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
