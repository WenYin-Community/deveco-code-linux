package org.deveco.code.session.model

import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Paths

internal sealed interface SessionLinkTarget {
    data class Http(val url: String) : SessionLinkTarget

    data class Mail(val url: String) : SessionLinkTarget

    data class File(val path: String, val line: Int? = null, val endLine: Int? = null, val column: Int? = null) :
        SessionLinkTarget

    data class IdeAction(val raw: String) : SessionLinkTarget
}

private val HTML_PAGE_EXTENSIONS = setOf("html", "htm", "xhtml")

/**
 * Classifies a Markdown link without opening it. HTTP(S) and mailto are the
 * executable web schemes, `file:` opens a local file or page, and the internal
 * [ProfilerJumpLink] scheme dispatches an IDE action; everything else with a
 * scheme is rejected.
 * A link without a scheme is treated as a project file reference, with an
 * optional `#L12-L18`, `#L12C4`, or `:12:4` line/column suffix.
 */
internal fun parseSessionLink(raw: String): SessionLinkTarget? {
    val text = raw.trim().removeSurrounding("<", ">").trim()
    if (text.isEmpty()) return null

    if (!isWindowsPath(text)) {
        val uri = runCatching { URI(text) }.getOrNull()
        val scheme = uri?.scheme?.lowercase()
        // A single-letter "scheme" followed by an encoded separator is a
        // percent-encoded Windows drive (D:%5C...), not a protocol.
        val encodedDrive = scheme?.length == 1 && text.drop(2).startsWith("%5C", ignoreCase = true)
        if (uri != null && scheme != null && !encodedDrive) {
            return when (scheme) {
                "http", "https" -> httpTarget(uri)

                // Keep the scheme: Desktop.mail / the OS handler require an absolute
                // mailto URI, and dropping it made every mail link silently fail.
                "mailto" -> text.takeIf { it.substringAfter(':', "").isNotBlank() }?.let(SessionLinkTarget::Mail)

                "file" -> parseFileUri(uri)

                ProfilerJumpLink.SCHEME ->
                    text.takeIf { ProfilerJumpLink.parse(it) != null }?.let(SessionLinkTarget::IdeAction)

                else -> null
            }
        }
    }
    if (ProfilerJumpLink.parse(text) != null) return SessionLinkTarget.IdeAction(text)

    // Local candidates can arrive percent-encoded (`\` -> %5C). Decode once,
    // then re-check: only a revealed Windows drive path may continue; any other
    // decoded scheme stays rejected so encoded `javascript%3A` / `file%3A`
    // cannot bypass the policy above.
    val decoded = decodeLocalLinkPath(text)
    val decodedScheme = runCatching { URI(decoded) }.getOrNull()?.scheme?.lowercase()
    if (decodedScheme != null && !isWindowsPath(decoded)) return null

    val suffix = parseLocalLocation(decoded) ?: return null
    if (suffix.path.isBlank() || isVersionedPackage(suffix.path)) return null
    return suffix
}

internal val SessionLinkTarget.File.isHtmlPage: Boolean
    get() {
        if (line != null || endLine != null || column != null) return false
        val name = path.substringAfterLast('/').substringAfterLast('\\')
        return name.substringAfterLast('.', "").lowercase() in HTML_PAGE_EXTENSIONS
    }

// Shared with MarkdownLinks preview resolution. `+` is protected so literal
// plus signs in file names survive; invalid %NN sequences fall back to the
// original value instead of failing the whole link.
internal fun decodeLocalLinkPath(value: String): String = runCatching {
    URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8)
}.getOrDefault(value)

internal fun linkScheme(value: String): String? = runCatching { URI(value) }.getOrNull()?.scheme?.lowercase()

internal fun isWindowsPath(value: String): Boolean = value.length >= 3 &&
    (value[0] in 'a'..'z' || value[0] in 'A'..'Z') &&
    value[1] == ':' &&
    (value[2] == '/' || value[2] == '\\')

internal fun parseHashLocationSuffix(text: String, requireL: Boolean): SessionLinkTarget.File? {
    val hash = text.lastIndexOf('#')
    if (hash < 0) return null
    val range = parseLocationRange(text.substring(hash + 1), requireL) ?: return null
    return SessionLinkTarget.File(
        path = text.substring(0, hash),
        line = range.line,
        endLine = range.endLine,
        column = range.column,
    )
}

internal fun parseColonLocationSuffix(text: String): SessionLinkTarget.File? {
    val lastColon = text.lastIndexOf(':')
    if (lastColon < 0) return null
    val lastPart = text.substring(lastColon + 1)
    if (lastPart.isEmpty() || !lastPart.all { it in '0'..'9' }) return null

    val before = text.substring(0, lastColon)
    val previousColon = before.lastIndexOf(':')
    if (previousColon >= 0) {
        val middle = before.substring(previousColon + 1)
        if (middle.isNotEmpty() && middle.all { it in '0'..'9' }) {
            val line = middle.toIntOrNull()
            return SessionLinkTarget.File(
                path = before.substring(0, previousColon),
                line = line,
                endLine = line,
                column = lastPart.toIntOrNull(),
            )
        }
    }
    val line = lastPart.toIntOrNull()
    return SessionLinkTarget.File(before, line, line)
}

internal fun parseFileUri(value: String): SessionLinkTarget.File? {
    val uri = runCatching { URI(value) }.getOrNull() ?: return null
    return parseFileUri(uri)
}

private fun parseFileUri(uri: URI): SessionLinkTarget.File? {
    if (!uri.scheme.equals("file", ignoreCase = true)) return null
    val rawPath = uri.path?.takeIf { it.isNotBlank() } ?: return null
    val range = parseFragment(uri.fragment)
    val colon = if (range == null) parseColonLocationSuffix(rawPath) else null
    val cleanPath = colon?.path ?: rawPath
    if (cleanPath.isBlank()) return null
    val host = uri.host?.takeIf { it.isNotBlank() && !it.equals("localhost", ignoreCase = true) }
    val path = runCatching {
        Paths.get(URI("file", host, cleanPath, null, null)).toAbsolutePath().normalize().toString()
    }.getOrDefault(cleanPath)
    val line = range?.line ?: colon?.line?.takeIf { it > 0 }
    val column = range?.column ?: colon?.column?.takeIf { it > 0 }
    return SessionLinkTarget.File(
        path = path,
        line = line,
        endLine = range?.endLine ?: line,
        column = column,
    )
}

private fun parseLocalLocation(value: String): SessionLinkTarget.File? {
    val hash = parseHashLocationSuffix(value, requireL = true)
    val hashLine = hash?.line?.takeIf { it > 0 }
    val hashEnd = hash?.endLine?.takeIf { it > 0 }?.takeIf { hashLine != null && it >= hashLine } ?: hashLine
    val colon = parseColonLocationSuffix(hash?.path ?: value)
    val path = colon?.path ?: hash?.path ?: value
    val line = hashLine ?: colon?.line?.takeIf { it > 0 }
    val endLine = if (hash != null) hashEnd ?: line else line
    val column = hash?.column?.takeIf { it > 0 } ?: colon?.column?.takeIf { it > 0 }
    return SessionLinkTarget.File(path, line, endLine, column)
}

private fun parseLocationRange(spec: String, requireL: Boolean): SessionLinkTarget.File? {
    if (spec.isEmpty()) return null
    val bounds = spec.split('-', limit = 2)
    val start = parseLineColumn(bounds[0], requireL) ?: return null
    val end = bounds.getOrNull(1)?.let { parseLineColumn(it, requireL = false) }
    if (bounds.size == 2 && end == null) return null
    return SessionLinkTarget.File("", start.first, end?.first, start.second)
}

private fun parseLineColumn(part: String, requireL: Boolean): Pair<Int?, Int?>? {
    if (part.isEmpty()) return null
    val body = when (part[0]) {
        'L', 'l' -> part.substring(1)
        else -> if (requireL) return null else part
    }
    if (body.isEmpty()) return null
    val columnMarker = body.indexOfFirst { it == 'C' || it == 'c' }
    val lineText = if (columnMarker >= 0) body.substring(0, columnMarker) else body
    val columnText = if (columnMarker >= 0) body.substring(columnMarker + 1) else null
    if (lineText.isEmpty() || !lineText.all { it in '0'..'9' }) return null
    if (columnText != null && (columnText.isEmpty() || !columnText.all { it in '0'..'9' })) return null
    return lineText.toIntOrNull() to columnText?.toIntOrNull()
}

private fun parseFragment(fragment: String?): SessionLinkTarget.File? {
    val value = fragment?.trim().orEmpty()
    if (value.isEmpty()) return null
    val parsed = parseLocationRange(value, requireL = false) ?: return null
    val line = parsed.line?.takeIf { it > 0 } ?: return null
    val rawEnd = parsed.endLine?.takeIf { it > 0 }
    val endLine = rawEnd?.takeIf { it >= line } ?: line
    return SessionLinkTarget.File("", line, endLine, parsed.column?.takeIf { it > 0 })
}

private fun isVersionedPackage(path: String): Boolean {
    val value = path.trim()
    if (!value.startsWith('@')) return false
    val slash = value.indexOf('/')
    if (slash <= 1) return false
    return value.indexOf('@', slash + 1) > slash + 1
}

private fun httpTarget(uri: URI): SessionLinkTarget.Http? {
    if (uri.host.isNullOrBlank()) return null
    return SessionLinkTarget.Http(uri.toString())
}
