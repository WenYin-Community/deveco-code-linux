package org.deveco.code.session.ui.markdown

import java.nio.charset.StandardCharsets

/**
 * The URL part of markdown-it's CommonMark pipeline. This is a small port of
 * mdurl's parse/format/encode/decode behaviour, with the punycode conversions
 * that markdown-it performs for http(s), mailto and protocol-relative links.
 */
internal fun normalizeMarkdownLink(url: String): String {
    val parsed = parseMarkdownUrl(url)
    val protocol = parsed.protocol
    if (parsed.hostname != null &&
        (protocol == null || protocol.lowercase() in RECODE_HOSTNAME_PROTOCOLS)
    ) {
        parsed.hostname = runCatching { MarkdownPunycode.toAscii(parsed.hostname.orEmpty()) }
            .getOrDefault(parsed.hostname.orEmpty())
    }
    return encodeMarkdownUrl(formatMarkdownUrl(parsed))
}

internal fun normalizeMarkdownLinkText(url: String): String {
    val parsed = parseMarkdownUrl(url)
    val protocol = parsed.protocol
    if (parsed.hostname != null &&
        (protocol == null || protocol.lowercase() in RECODE_HOSTNAME_PROTOCOLS)
    ) {
        parsed.hostname = runCatching { MarkdownPunycode.toUnicode(parsed.hostname.orEmpty()) }
            .getOrDefault(parsed.hostname.orEmpty())
    }
    return decodeMarkdownUrl(formatMarkdownUrl(parsed), MARKDOWN_DECODE_CHARS + "%")
}

private val RECODE_HOSTNAME_PROTOCOLS = setOf("http:", "https:", "mailto:")
private val MARKDOWN_ENCODE_CHARS = ";/?:@&=+$,-_.!~*'()#"
private val MARKDOWN_DECODE_CHARS = ";/?:@&=+$,#"
private val HOSTLESS_PROTOCOLS = setOf("javascript:", "javascript")
private val SLASHED_PROTOCOLS = setOf("http", "https", "ftp", "gopher", "file", "http:", "https:", "ftp:", "gopher:", "file:")
private val URL_PROTOCOL = Regex("^([a-z0-9.+-]+:)", RegexOption.IGNORE_CASE)
private val URL_PORT = Regex(":[0-9]*$")
private val SIMPLE_PATH = Regex("""^(//?(?!/)[^?\s]*)(\?[^\s]*)?$""")
private val HOST_END_CHARS = charArrayOf('/', '?', '#')
private val NON_HOST_CHARS = charArrayOf('%', '/', '?', ';', '#', '\'', '<', '>', '"', '`', ' ', '\r', '\n', '\t', '{', '}', '|', '\\', '^')
private val PERCENT_SEQUENCE = Regex("""(?i)(?:%[0-9a-f]{2})+""")

private data class MarkdownUrlParts(
    var protocol: String? = null,
    var slashes: Boolean = false,
    var auth: String? = null,
    var hostname: String? = null,
    var port: String? = null,
    var pathname: String? = null,
    var search: String? = null,
    var hash: String? = null,
)

private fun parseMarkdownUrl(value: String): MarkdownUrlParts {
    val parsed = MarkdownUrlParts()
    var rest = value.trim()

    val protocol = URL_PROTOCOL.find(rest)
    if (protocol != null) {
        parsed.protocol = protocol.value
        rest = rest.substring(protocol.value.length)
    }

    val parsedProtocol = parsed.protocol
    val slashes = rest.startsWith("//") && parsedProtocol?.lowercase() !in HOSTLESS_PROTOCOLS
    if (slashes) {
        parsed.slashes = true
        rest = rest.substring(2)
    }

    if (parsedProtocol?.lowercase() !in HOSTLESS_PROTOCOLS &&
        (slashes || (parsedProtocol != null && parsedProtocol.lowercase() !in SLASHED_PROTOCOLS))
    ) {
        var hostEnd = rest.indexOfAny(HOST_END_CHARS)
        if (hostEnd < 0) hostEnd = rest.length

        val atSign = rest.lastIndexOf('@', (hostEnd - 1).coerceAtLeast(0))
        if (atSign >= 0) {
            parsed.auth = rest.substring(0, atSign)
            rest = rest.substring(atSign + 1)
            hostEnd -= atSign + 1
        }

        var nonHostEnd = rest.indexOfAny(NON_HOST_CHARS)
        if (nonHostEnd < 0) nonHostEnd = rest.length
        if (nonHostEnd > 0 && rest[nonHostEnd - 1] == ':') nonHostEnd--

        val host = rest.substring(0, nonHostEnd.coerceIn(0, rest.length))
        rest = rest.substring(host.length)
        rest = parseMarkdownHost(host, parsed) + rest
    }

    val hash = rest.indexOf('#')
    if (hash >= 0) {
        parsed.hash = rest.substring(hash)
        rest = rest.substring(0, hash)
    }
    val query = rest.indexOf('?')
    if (query >= 0) {
        parsed.search = rest.substring(query)
        rest = rest.substring(0, query)
    }
    if (rest.isNotEmpty()) parsed.pathname = rest
    return parsed
}

private fun parseMarkdownHost(value: String, parsed: MarkdownUrlParts): String {
    var host = value
    val port = URL_PORT.find(host)
    if (port != null) {
        if (port.value != ":") parsed.port = port.value.drop(1)
        host = host.dropLast(port.value.length)
    }
    if (host.isEmpty()) return ""

    if (host.startsWith('[') && host.endsWith(']')) {
        parsed.hostname = host.substring(1, host.length - 1)
        if (parsed.hostname.orEmpty().length > HOSTNAME_MAX_LENGTH) parsed.hostname = ""
        return ""
    }

    val hostParts = host.split('.')
    val validParts = mutableListOf<String>()
    val invalidParts = mutableListOf<String>()
    var hostSplit = false
    hostParts.forEachIndexed { index, part ->
        if (hostSplit) return@forEachIndexed
        val asciiLike = part.map { if (it.code > 127) 'x' else it }.joinToString("")
        if (part.isEmpty() || asciiLike.matches(HOST_PART)) {
            validParts.add(part)
            return@forEachIndexed
        }
        val split = part.indexOfFirst { !it.isHostPartCharacter() }
        if (split > 0) validParts.add(part.substring(0, split))
        invalidParts.add(part.substring(split.coerceAtLeast(0)))
        invalidParts.addAll(hostParts.drop(index + 1))
        hostSplit = true
    }
    parsed.hostname = validParts.joinToString(".")
    if (parsed.hostname.orEmpty().length > HOSTNAME_MAX_LENGTH) parsed.hostname = ""
    return invalidParts.joinToString(".")
}

private fun formatMarkdownUrl(parts: MarkdownUrlParts): String = buildString {
    append(parts.protocol.orEmpty())
    if (parts.slashes) append("//")
    if (!parts.auth.isNullOrEmpty()) append(parts.auth).append('@')
    val hostname = parts.hostname.orEmpty()
    if (hostname.contains(':')) append('[').append(hostname).append(']') else append(hostname)
    if (!parts.port.isNullOrEmpty()) append(':').append(parts.port)
    append(parts.pathname.orEmpty())
    append(parts.search.orEmpty())
    append(parts.hash.orEmpty())
}

private fun encodeMarkdownUrl(value: String): String = buildString(value.length) {
    var index = 0
    while (index < value.length) {
        val ch = value[index]
        if (ch == '%' && index + 2 < value.length &&
            value[index + 1].isHexDigit() && value[index + 2].isHexDigit()
        ) {
            append(value, index, index + 3)
            index += 3
            continue
        }

        if (ch.code < 128) {
            if (ch.isLetterOrDigit() && ch.code < 128 || ch in MARKDOWN_ENCODE_CHARS) {
                append(ch)
            } else {
                append('%')
                append(ch.code.toString(16).uppercase().padStart(2, '0'))
            }
            index++
            continue
        }

        val next = if (ch.isHighSurrogate() && index + 1 < value.length && value[index + 1].isLowSurrogate()) {
            value.substring(index, index + 2)
        } else if (ch.isSurrogate()) {
            "\uFFFD"
        } else {
            ch.toString()
        }
        next.toByteArray(StandardCharsets.UTF_8).forEach { byte ->
            append('%')
            append((byte.toInt() and 0xFF).toString(16).uppercase().padStart(2, '0'))
        }
        index += next.length
    }
}

private fun decodeMarkdownUrl(value: String, exclude: String): String =
    PERCENT_SEQUENCE.replace(value) { match ->
        val bytes = match.value.chunked(3).map { it.drop(1).toInt(16).toByte() }.toByteArray()
        val decoded = String(bytes, StandardCharsets.UTF_8)
        if (decoded.length == bytes.size && bytes.all { it.toInt() and 0x80 == 0 }) {
            buildString {
                bytes.forEach { byte ->
                    val ch = (byte.toInt() and 0xFF).toChar()
                    if (ch in exclude) {
                        append('%')
                        append((ch.code).toString(16).uppercase().padStart(2, '0'))
                    } else {
                        append(ch)
                    }
                }
            }
        } else {
            decoded
        }
    }

private fun Char.isHexDigit(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

private val HOST_PART = Regex("""^[+a-zA-Z0-9_-]{0,63}$""")
private const val HOSTNAME_MAX_LENGTH = 255

private fun Char.isHostPartCharacter(): Boolean =
    this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9' || this == '+' || this == '-' || this == '_'
