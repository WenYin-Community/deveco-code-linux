package org.deveco.code.session.ui.markdown

private data class MathDelimiter(val canOpen: Boolean, val canClose: Boolean)

internal fun parseMathInline(state: MarkdownInlineState, silent: Boolean): Boolean {
    if (state.src[state.pos] != '$') return false

    val open = mathDelimiter(state.src, state.pos, state.posMax)
    if (!open.canOpen) {
        if (!silent) state.pending += "$"
        state.pos++
        return true
    }

    val start = state.pos + 1
    var match = start
    while (true) {
        match = state.src.indexOf('$', match)
        if (match < 0) {
            if (!silent) state.pending += "$"
            state.pos = start
            return true
        }

        var previous = match - 1
        while (previous >= 0 && state.src[previous] == '\\') previous--
        if ((match - previous) % 2 == 1) break
        match++
    }

    if (match == start) {
        if (!silent) state.pending += "$$"
        state.pos = start + 1
        return true
    }

    if (!mathDelimiter(state.src, match, state.posMax).canClose) {
        if (!silent) state.pending += "$"
        state.pos = start
        return true
    }

    if (!silent) {
        val token = state.push("math_inline", "math", 0)
        token.markup = "$"
        token.content = state.src.substring(start, match)
    }
    state.pos = match + 1
    return true
}

private fun mathDelimiter(source: String, position: Int, max: Int): MathDelimiter {
    val previous = if (position > 0) source[position - 1].code else -1
    val next = if (position + 1 <= max) source.getOrNull(position + 1)?.code ?: -1 else -1
    return MathDelimiter(
        canOpen = next != ' '.code && next != '\t'.code,
        canClose = previous != ' '.code &&
            previous != '\t'.code &&
            next !in '0'.code..'9'.code,
    )
}
