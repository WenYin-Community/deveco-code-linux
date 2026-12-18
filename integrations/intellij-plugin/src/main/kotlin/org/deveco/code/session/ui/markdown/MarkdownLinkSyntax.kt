package org.deveco.code.session.ui.markdown

internal data class ParsedLinkDestination(val ok: Boolean = false, val pos: Int = 0, val text: String = "")

internal data class ParsedLinkTitle(
    val ok: Boolean = false,
    val canContinue: Boolean = false,
    val pos: Int = 0,
    val text: String = "",
    val marker: Char = '\u0000',
)

internal fun parseLinkDestination(src: String, start: Int, max: Int): ParsedLinkDestination {
    var pos = start
    if (pos >= max) return ParsedLinkDestination()

    if (src[pos] == '<') {
        pos++
        while (pos < max) {
            when (src[pos]) {
                '\n', '<' -> return ParsedLinkDestination()

                '>' -> return ParsedLinkDestination(true, pos + 1, unescapeMarkdown(src.substring(start + 1, pos)))

                '\\' -> {
                    if (pos + 1 < max) pos++
                }
            }
            pos++
        }
        return ParsedLinkDestination()
    }

    var level = 0
    while (pos < max) {
        val ch = src[pos]
        if (ch == ' ') break
        if (ch.code < 0x20 || ch.code == 0x7F) break
        if (ch == '\\' && pos + 1 < max) {
            if (src[pos + 1] == ' ') break
            pos += 2
            continue
        }
        if (ch == '(') {
            level++
            if (level > 32) return ParsedLinkDestination()
        }
        if (ch == ')') {
            if (level == 0) break
            level--
        }
        pos++
    }

    if (start == pos || level != 0) return ParsedLinkDestination()
    return ParsedLinkDestination(true, pos, unescapeMarkdown(src.substring(start, pos)))
}

internal fun parseLinkTitle(src: String, start: Int, max: Int, previous: ParsedLinkTitle? = null): ParsedLinkTitle {
    var pos = start
    var text = ""
    var marker = previous?.marker ?: '\u0000'
    if (previous == null) {
        if (pos >= max) return ParsedLinkTitle()
        marker = src[pos]
        if (marker != '"' && marker != '\'' && marker != '(') return ParsedLinkTitle()
        pos++
        if (marker == '(') marker = ')'
    } else {
        text = previous.text
    }
    val contentStart = start + if (previous == null) 1 else 0

    while (pos < max) {
        when (src[pos]) {
            marker -> return ParsedLinkTitle(
                ok = true,
                pos = pos + 1,
                text = text + unescapeMarkdown(src.substring(contentStart, pos)),
                marker = marker,
            )

            '(' -> if (marker == ')') return ParsedLinkTitle()

            '\\' -> if (pos + 1 < max) pos++
        }
        pos++
    }

    return ParsedLinkTitle(
        canContinue = true,
        text = text + unescapeMarkdown(src.substring(contentStart, pos)),
        marker = marker,
    )
}
