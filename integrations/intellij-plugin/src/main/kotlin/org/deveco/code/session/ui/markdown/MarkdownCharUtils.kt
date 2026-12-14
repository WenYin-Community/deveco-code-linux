package org.deveco.code.session.ui.markdown

import org.jsoup.parser.Parser

internal val HTML_LINK_OPEN = Regex("""^<a[>\s]""", RegexOption.IGNORE_CASE)
internal val HTML_LINK_CLOSE = Regex("""^</a\s*>""", RegexOption.IGNORE_CASE)

internal fun isMdAsciiPunctuation(ch: Char): Boolean = when (ch) {
    '!', '"', '#', '$', '%', '&', '\'', '(', ')', '*', '+', ',', '-', '.', '/', ':', ';', '<', '=', '>', '?', '@',
    '[', '\\', ']', '^', '_', '`', '{', '|', '}', '~',
    -> true

    else -> false
}

internal fun isUnicodePunctuation(code: Int): Boolean = when (Character.getType(code).toByte()) {
    Character.CONNECTOR_PUNCTUATION,
    Character.DASH_PUNCTUATION,
    Character.END_PUNCTUATION,
    Character.FINAL_QUOTE_PUNCTUATION,
    Character.INITIAL_QUOTE_PUNCTUATION,
    Character.OTHER_PUNCTUATION,
    Character.START_PUNCTUATION,
    Character.CURRENCY_SYMBOL,
    Character.MODIFIER_SYMBOL,
    Character.MATH_SYMBOL,
    Character.OTHER_SYMBOL,
    -> true

    else -> false
}

internal fun isMarkdownWhitespace(code: Int): Boolean = when (code) {
    0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x20, 0xA0, 0x1680, 0x202F, 0x205F, 0x3000 -> true
    in 0x2000..0x200A -> true
    else -> false
}

internal fun isEscapable(ch: Char): Boolean = when (ch) {
    '\\', '!', '"', '#', '$', '%', '&', '\'', '(', ')', '*', '+', ',', '.', '/', ':', ';', '<', '=', '>', '?',
    '@', '[', ']', '^', '_', '`', '{', '|', '}', '~', '-',
    -> true

    else -> false
}

internal fun decodeNumericEntity(value: String, invalidAsReplacement: Boolean = true): String? {
    val code = when {
        value.startsWith("x", ignoreCase = true) ->
            value.drop(1).toIntOrNull(16)

        else -> value.toIntOrNull(10)
    } ?: return null
    if (!isValidEntityCode(code)) return if (invalidAsReplacement) "\uFFFD" else null
    return String(Character.toChars(code))
}

internal fun decodeNamedEntity(name: String): String? {
    val entity = "&$name;"
    val decoded = Parser.unescapeEntities(entity, false)
    return decoded.takeIf { it != entity }
}

internal fun unescapeMarkdown(value: String): String {
    if (!value.contains('\\') && !value.contains('&')) return value
    val output = StringBuilder(value.length)
    var index = 0
    while (index < value.length) {
        val ch = value[index]
        if (ch == '\\' && index + 1 < value.length && isEscapable(value[index + 1])) {
            output.append(value[index + 1])
            index += 2
            continue
        }
        if (ch == '&') {
            val match = UNESCAPE_ENTITY.matchAt(value, index)
            if (match != null) {
                val decoded = decodeEntity(match.groupValues[1], invalidAsReplacement = false)
                if (decoded != null) {
                    output.append(decoded)
                    index = match.range.last + 1
                    continue
                }
            }
        }
        output.append(ch)
        index++
    }
    return output.toString()
}

private fun decodeEntity(value: String, invalidAsReplacement: Boolean): String? {
    if (value.startsWith('#')) return decodeNumericEntity(value.drop(1), invalidAsReplacement)
    return decodeNamedEntity(value)
}

private val UNESCAPE_ENTITY = Regex("""&([a-z#][a-z0-9]{1,31});""", RegexOption.IGNORE_CASE)

private fun isValidEntityCode(code: Int): Boolean {
    if (code in 0xD800..0xDFFF) return false
    if (code in 0xFDD0..0xFDEF) return false
    if (code and 0xFFFF == 0xFFFF || code and 0xFFFF == 0xFFFE) return false
    if (code in 0x00..0x08 || code == 0x0B || code in 0x0E..0x1F || code in 0x7F..0x9F) return false
    return code <= 0x10FFFF
}
