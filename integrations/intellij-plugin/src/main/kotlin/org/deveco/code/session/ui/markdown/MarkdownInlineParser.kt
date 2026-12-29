package org.deveco.code.session.ui.markdown

private val AUTOLINK = Regex("""^([a-zA-Z][a-zA-Z0-9+.-]{1,31}):([^<>\x00-\x20]*)$""")
private val EMAIL = Regex(
    """^([a-zA-Z0-9.!#$%&'*+/=?^_`{|}~-]+@[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?(?:\.[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?)*)$""",
)
private val LINKIFY_SCHEME = Regex("""(?:^|[^a-z0-9.+-])([a-z][a-z0-9.+-]*)$""", RegexOption.IGNORE_CASE)
private const val HTML_ATTR_NAME = "[a-zA-Z_:][a-zA-Z0-9:._-]*"
private const val HTML_UNQUOTED = """[^"'=<>`\x00-\x20]+"""
private const val HTML_ATTRIBUTE = """(?:\s+$HTML_ATTR_NAME(?:\s*=\s*(?:$HTML_UNQUOTED|'[^']*'|"[^"]*"))?)"""
private const val HTML_OPEN_TAG = """<[A-Za-z][A-Za-z0-9\-]*$HTML_ATTRIBUTE*\s*/?>"""
private const val HTML_CLOSE_TAG = """</[A-Za-z][A-Za-z0-9\-]*\s*>"""
private val HTML_INLINE = Regex(
    """(?:$HTML_OPEN_TAG|$HTML_CLOSE_TAG|<!---?>|<!--(?:[^-]|-[^-]|--[^>])*-->|<[?][\s\S]*?[?]>|<![A-Za-z][^>]*>|<!\[CDATA\[[\s\S]*?\]\]>)""",
)
private val NUMERIC_ENTITY = Regex("""^&#(x[a-f0-9]{1,6}|[0-9]{1,7});""", RegexOption.IGNORE_CASE)
private val NAMED_ENTITY = Regex("""^&([a-z][a-z0-9]{1,31});""", RegexOption.IGNORE_CASE)

internal class MarkdownInlineParser(
    private val source: String,
    private val references: Map<String, MarkdownReference> = emptyMap(),
    private val options: MarkdownOptions = MarkdownOptions(),
    private val footnotes: Set<String> = emptySet(),
    private val inlineFootnoteGroup: Int = 0,
) {
    private val rules: List<(MarkdownInlineState, Boolean) -> Boolean> = listOf(
        ::parseText,
        ::parseLinkify,
        ::parseNewline,
        ::parseEscape,
        ::parseMathInline,
        ::parseBackticks,
        ::parseMark,
        ::parseStrikethrough,
        ::parseEmphasis,
        ::parseSubscript,
        ::parseSuperscript,
        ::parseInserted,
        { state, silent -> parseLink(state, this, silent) },
        { state, silent -> parseImage(state, this, silent) },
        { state, silent -> parseInlineFootnote(state, this, silent) },
        ::parseFootnoteRef,
        ::parseAutolink,
        ::parseHtmlInline,
        ::parseEntity,
    )

    fun parse(): MutableList<MarkdownToken> {
        val tokens = mutableListOf<MarkdownToken>()
        val state = MarkdownInlineState(source, tokens, references, options, footnotes)
        state.skipToken = { skipToken(it) }
        state.inlineFootnoteGroup = inlineFootnoteGroup
        tokenize(state)
        balancePairs(state)
        strikethroughPostProcess(state)
        emphasisPostProcess(state)
        fragmentsJoin(state)
        return tokens
    }

    fun tokenize(state: MarkdownInlineState) {
        val end = state.posMax
        while (state.pos < end) {
            val previousPos = state.pos
            var matched = false
            if (state.level < options.maxNesting) {
                matched = rules.any { rule ->
                    rule(state, false).also { ok ->
                        if (ok) check(state.pos > previousPos) { "Inline rule did not advance" }
                    }
                }
            }
            if (matched) {
                if (state.pos >= end) break
                continue
            }
            state.pending += state.src[state.pos++]
        }
        state.pushPending()
    }

    fun skipToken(state: MarkdownInlineState) {
        val position = state.pos
        state.cache[position]?.let {
            state.pos = it
            return
        }

        var matched = false
        if (state.level < options.maxNesting) {
            matched = rules.any { rule ->
                state.level++
                rule(state, true).also { ok ->
                    state.level--
                    if (ok) check(state.pos > position) { "Inline rule did not advance" }
                }
            }
        } else {
            state.pos = state.posMax
        }

        if (!matched) state.pos++
        state.cache[position] = state.pos
    }

    fun parseLinkLabel(state: MarkdownInlineState, start: Int, disableNested: Boolean = false): Int {
        val oldPos = state.pos
        val max = state.posMax
        var level = 1
        var found = false
        state.pos = start + 1

        while (state.pos < max) {
            val marker = state.src[state.pos]
            if (marker == ']') {
                level--
                if (level == 0) {
                    found = true
                    break
                }
            }

            val previousPos = state.pos
            skipToken(state)
            if (marker != '[') continue
            if (previousPos == state.pos - 1) {
                level++
                continue
            }
            if (disableNested) {
                state.pos = oldPos
                return -1
            }
        }

        val labelEnd = if (found) state.pos else -1
        state.pos = oldPos
        return labelEnd
    }

    private fun parseText(state: MarkdownInlineState, silent: Boolean): Boolean {
        var pos = state.pos
        while (pos < state.posMax && !isInlineTerminator(state.src[pos])) pos++
        if (pos == state.pos) return false
        if (!silent) state.pending += state.src.substring(state.pos, pos)
        state.pos = pos
        return true
    }

    private fun parseLinkify(state: MarkdownInlineState, silent: Boolean): Boolean {
        if (!options.linkify || state.linkLevel > 0) return false
        val pos = state.pos
        val max = state.posMax
        if (pos + 3 > max) return false
        if (state.src[pos] != ':' || state.src[pos + 1] != '/' || state.src[pos + 2] != '/') return false

        val scheme = LINKIFY_SCHEME.find(state.pending) ?: return false
        val protocol = scheme.groupValues[1]
        val link = MarkdownLinkify.matchAtStart(state.src.substring(pos - protocol.length)) ?: return false
        var url = link.url
        if (url.length <= protocol.length) return false
        url = url.replace(Regex("""\*+$"""), "")
        val fullUrl = normalizeMarkdownLink(url)
        if (!validLink(fullUrl)) return false

        if (!silent) {
            state.pending = state.pending.dropLast(protocol.length)
            val open = state.push("link_open", "a", 1)
            open.attrs["href"] = fullUrl
            open.markup = "linkify"
            open.info = "auto"
            state.push("text", "", 0).content = normalizeMarkdownLinkText(url)
            state.push("link_close", "a", -1).apply {
                markup = "linkify"
                info = "auto"
            }
        }

        state.pos += url.length - protocol.length
        return true
    }

    private fun parseNewline(state: MarkdownInlineState, silent: Boolean): Boolean {
        if (state.src[state.pos] != '\n') return false
        val pending = state.pending
        if (!silent) {
            when {
                pending.length >= 2 && pending.endsWith("  ") -> {
                    state.pending = pending.substring(0, pending.indexOfLast { it != ' ' } + 1)
                    state.push("hardbreak", "br", 0)
                }

                pending.endsWith(" ") -> {
                    state.pending = pending.dropLast(1)
                    state.push("softbreak", "br", 0)
                }

                else -> state.push("softbreak", "br", 0)
            }
        }

        var pos = state.pos + 1
        while (pos < state.posMax && isMarkdownSpace(state.src[pos])) pos++
        state.pos = pos
        return true
    }

    private fun parseEscape(state: MarkdownInlineState, silent: Boolean): Boolean {
        var pos = state.pos
        if (state.src[pos] != '\\') return false
        val max = state.posMax
        pos++
        if (pos >= max) return false

        val escaped = state.src[pos]
        if (escaped == '\n') {
            if (!silent) state.push("hardbreak", "br", 0)
            pos++
            while (pos < max && isMarkdownSpace(state.src[pos])) pos++
            state.pos = pos
            return true
        }

        if (escaped == ' ') {
            if (!silent) {
                state.push("text_special", "", 0).apply {
                    content = "\\"
                    markup = "\\"
                    info = "escape"
                }
            }
            state.pos = pos
            return true
        }

        if (!silent) {
            state.push("text_special", "", 0).apply {
                val escapedText = if (escaped.isHighSurrogate() && pos + 1 < max &&
                    state.src[pos + 1].isLowSurrogate()
                ) {
                    state.src.substring(pos, pos + 2)
                } else {
                    escaped.toString()
                }
                content = if (escaped.code < 256 && isEscapable(escaped)) escapedText else "\\$escapedText"
                markup = "\\$escapedText"
                info = "escape"
            }
        }
        state.pos =
            pos + if (escaped.isHighSurrogate() && pos + 1 < max && state.src[pos + 1].isLowSurrogate()) 2 else 1
        return true
    }

    private fun parseBackticks(state: MarkdownInlineState, silent: Boolean): Boolean {
        val start = state.pos
        if (state.src[start] != '`') return false
        var pos = start + 1
        while (pos < state.posMax && state.src[pos] == '`') pos++
        val marker = state.src.substring(start, pos)
        val openerLength = marker.length

        var matchEnd = pos
        while (true) {
            val matchStart = state.src.indexOf('`', matchEnd)
            if (matchStart < 0 || matchStart >= state.posMax) break
            matchEnd = matchStart + 1
            while (matchEnd < state.src.length && state.src[matchEnd] == '`') matchEnd++
            if (matchEnd > state.posMax) break
            if (matchEnd - matchStart != openerLength) continue

            if (!silent) {
                val token = state.push("code_inline", "code", 0)
                token.markup = marker
                var content = state.src.substring(pos, matchStart).replace('\n', ' ')
                if (content.startsWith(' ') && content.endsWith(' ') && content.any { it != ' ' }) {
                    content = content.substring(1, content.length - 1)
                }
                token.content = content
            }
            state.pos = matchEnd
            return true
        }

        if (!silent) state.pending += marker
        state.pos = pos
        return true
    }

    private fun parseAutolink(state: MarkdownInlineState, silent: Boolean): Boolean {
        if (state.src[state.pos] != '<') return false
        var pos = state.pos
        val max = state.posMax
        while (true) {
            pos++
            if (pos >= max) return false
            if (state.src[pos] == '<') return false
            if (state.src[pos] == '>') break
        }

        val url = state.src.substring(state.pos + 1, pos)
        val emailMatch = EMAIL.matchEntire(url)
        if (emailMatch != null) {
            val href = normalizeMarkdownLink("mailto:$url")
            if (!validLink(href)) return false
            if (!silent) emitAutolink(state, href, normalizeMarkdownLinkText(url))
            state.pos = pos + 1
            return true
        }

        val urlMatch = AUTOLINK.matchEntire(url)
        if (urlMatch == null) return false
        val href = normalizeMarkdownLink(url)
        if (!validLink(href)) return false
        if (!silent) emitAutolink(state, href, normalizeMarkdownLinkText(url))
        state.pos = pos + 1
        return true
    }

    private fun parseHtmlInline(state: MarkdownInlineState, silent: Boolean): Boolean {
        if (!options.html) return false
        if (state.pos + 2 >= state.posMax || state.src[state.pos] != '<') return false
        val next = state.src[state.pos + 1]
        if (next != '!' && next != '?' && next != '/' && !isAsciiAlpha(next)) return false
        val match = HTML_INLINE.matchAt(state.src, state.pos) ?: return false
        if (!silent) {
            val token = state.push("html_inline", "", 0)
            token.content = match.value
            if (HTML_LINK_OPEN.containsMatchIn(token.content)) state.linkLevel++
            if (HTML_LINK_CLOSE.containsMatchIn(token.content)) state.linkLevel--
        }
        state.pos = match.range.last + 1
        return true
    }

    private fun parseEntity(state: MarkdownInlineState, silent: Boolean): Boolean {
        if (state.src[state.pos] != '&') return false
        val remaining = state.src.substring(state.pos, state.posMax)
        val numeric = NUMERIC_ENTITY.matchAt(remaining, 0)
        if (numeric != null) {
            val decoded = decodeNumericEntity(numeric.groupValues[1])
            if (decoded == null) return false
            if (!silent) {
                state.push("text_special", "", 0).apply {
                    content = decoded
                    markup = numeric.value
                    info = "entity"
                }
            }
            state.pos += numeric.value.length
            return true
        }

        val named = NAMED_ENTITY.matchAt(remaining, 0) ?: return false
        val decoded = decodeNamedEntity(named.groupValues[1]) ?: return false
        if (!silent) {
            state.push("text_special", "", 0).apply {
                content = decoded
                markup = named.value
                info = "entity"
            }
        }
        state.pos += named.value.length
        return true
    }

    private fun emitAutolink(state: MarkdownInlineState, href: String, text: String) {
        val open = state.push("link_open", "a", 1)
        open.attrs["href"] = href
        open.markup = "autolink"
        open.info = "auto"
        state.push("text", "", 0).content = text
        state.push("link_close", "a", -1).apply {
            markup = "autolink"
            info = "auto"
        }
    }
}

private fun isInlineTerminator(ch: Char): Boolean = when (ch) {
    '\n', '!', '#', '$', '%', '&', '*', '+', '-', ':', '<', '=', '>', '@', '[', '\\', ']', '^', '_', '`', '{', '}', '~',
    -> true

    else -> false
}

private fun isAsciiAlpha(ch: Char): Boolean = ch in 'a'..'z' || ch in 'A'..'Z'

internal fun validLink(url: String): Boolean {
    val lower = url.trim().lowercase()
    if (lower.startsWith("vbscript:") || lower.startsWith("javascript:")) return false
    if (!lower.startsWith("data:")) return true
    return lower.startsWith("data:image/gif;") ||
        lower.startsWith("data:image/png;") ||
        lower.startsWith("data:image/jpeg;") ||
        lower.startsWith("data:image/webp;")
}

internal fun validImage(url: String): Boolean {
    if (url.trim().startsWith("file:", ignoreCase = true)) return false
    return validLink(url)
}
