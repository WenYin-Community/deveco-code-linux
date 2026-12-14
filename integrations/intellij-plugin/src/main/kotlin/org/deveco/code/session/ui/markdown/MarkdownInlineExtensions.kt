package org.deveco.code.session.ui.markdown

internal fun parseSubscript(state: MarkdownInlineState, silent: Boolean): Boolean =
    parseScript(state, silent, '~', "sub_open", "sub_close", "sub")

internal fun parseSuperscript(state: MarkdownInlineState, silent: Boolean): Boolean =
    parseScript(state, silent, '^', "sup_open", "sup_close", "sup")

internal fun parseInserted(state: MarkdownInlineState, silent: Boolean): Boolean {
    if (silent || state.src[state.pos] != '+') return false
    val scanned = state.scanDelims(state.pos, true)
    var length = scanned.length
    if (length < 2) return false
    if (length % 2 == 1) {
        state.push("text", "", 0).content = "+"
        length--
    }
    repeat(length / 2) {
        state.push("text", "", 0).content = "++"
        if (scanned.canOpen || scanned.canClose) {
            state.delimiters.add(
                MarkdownDelimiter(
                    marker = '+',
                    length = 0,
                    token = state.tokens.lastIndex,
                    open = scanned.canOpen,
                    close = scanned.canClose,
                ),
            )
        }
    }
    state.pos += scanned.length
    return true
}

internal fun parseFootnoteRef(state: MarkdownInlineState, silent: Boolean): Boolean {
    if (state.src[state.pos] != '[' || state.src.getOrNull(state.pos + 1) != '^') return false
    val close = state.src.indexOf(']', state.pos + 2)
    if (close < 0 || close >= state.posMax) return false
    val label = state.src.substring(state.pos + 2, close)
    if (label.isEmpty() || label.any { it.isWhitespace() }) return false
    if (normalizeReference(label) !in state.footnotes) return false
    if (!silent) {
        state.push("footnote_ref", "", 0).apply {
            attrs["label"] = label
            markup = "[^$label]"
        }
    }
    state.pos = close + 1
    return true
}

internal fun parseInlineFootnote(state: MarkdownInlineState, parser: MarkdownInlineParser, silent: Boolean): Boolean {
    val start = state.pos
    if (start + 2 >= state.posMax) return false
    if (state.src[start] != '^' || state.src[start + 1] != '[') return false
    val labelEnd = parser.parseLinkLabel(state, start + 1)
    if (labelEnd < 0) return false
    if (!silent) {
        val content = state.src.substring(start + 2, labelEnd)
        state.push("footnote_ref", "", 0).apply {
            attrs["label"] = "\u0000inline:${state.inlineFootnoteGroup}:${state.inlineFootnoteId++}"
            meta["footnoteContent"] = content
            markup = "^[$content]"
        }
    }
    state.pos = labelEnd + 1
    return true
}

private fun parseScript(
    state: MarkdownInlineState,
    silent: Boolean,
    marker: Char,
    openType: String,
    closeType: String,
    tag: String,
): Boolean {
    if (silent || state.src[state.pos] != marker) return false
    val max = state.posMax
    val start = state.pos
    if (start + 2 >= max) return false
    state.pos = start + 1
    var found = false
    while (state.pos < max) {
        if (state.src[state.pos] == marker) {
            found = true
            break
        }
        state.skipToken?.invoke(state)
    }
    if (!found || start + 1 == state.pos) {
        state.pos = start
        return false
    }

    val content = state.src.substring(start + 1, state.pos)
    if (UNESCAPED_SPACE.containsMatchIn(content)) {
        state.pos = start
        return false
    }

    state.posMax = state.pos
    state.pos = start + 1
    val open = state.push(openType, tag, 1)
    open.markup = marker.toString()
    state.push("text", "", 0).content = content.replace(SCRIPT_UNESCAPE, "$1")
    state.push(closeType, tag, -1).markup = open.markup
    state.pos = state.posMax + 1
    state.posMax = max
    return true
}

private val UNESCAPED_SPACE = Regex("""(^|[^\\])(\\\\)*\s""")
private val SCRIPT_UNESCAPE = Regex("""\\([ \\!"#$%&'()*+,./:;<=>?@\[\]^_`{|}~-])""")
