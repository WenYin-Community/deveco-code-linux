package org.deveco.code.session.ui.markdown

internal fun parseLink(state: MarkdownInlineState, parser: MarkdownInlineParser, silent: Boolean): Boolean {
    val oldPos = state.pos
    if (state.src[state.pos] != '[') return false

    val max = state.posMax
    val labelStart = state.pos + 1
    val labelEnd = parser.parseLinkLabel(state, state.pos, true)
    if (labelEnd < 0) return false

    var href = ""
    var title = ""
    var label = ""
    var pos = labelEnd + 1
    var parseReference = true

    if (pos < max && state.src[pos] == '(') {
        parseReference = false
        pos++
        while (pos < max && (isMarkdownSpace(state.src[pos]) || state.src[pos] == '\n')) pos++
        if (pos >= max) return false

        val destination = parseLinkDestination(state.src, pos, max)
        if (destination.ok) {
            href = normalizeMarkdownLink(destination.text)
            if (validLink(href)) {
                pos = destination.pos
            } else {
                href = ""
            }

            val titleStart = pos
            while (pos < max && (isMarkdownSpace(state.src[pos]) || state.src[pos] == '\n')) pos++
            val parsedTitle = parseLinkTitle(state.src, pos, max)
            if (pos < max && titleStart != pos && parsedTitle.ok) {
                title = parsedTitle.text
                pos = parsedTitle.pos
                while (pos < max && (isMarkdownSpace(state.src[pos]) || state.src[pos] == '\n')) pos++
            }
        }

        if (pos >= max || state.src[pos] != ')') {
            parseReference = true
            pos = labelEnd + 1
        } else {
            pos++
        }
    }

    if (parseReference) {
        if (state.references.isEmpty()) return false
        if (pos < max && state.src[pos] == '[') {
            val referenceStart = pos + 1
            val referenceEnd = parser.parseLinkLabel(state, pos, false)
            if (referenceEnd >= 0) {
                label = state.src.substring(referenceStart, referenceEnd)
                pos = referenceEnd + 1
            } else {
                pos = labelEnd + 1
            }
        } else {
            pos = labelEnd + 1
        }

        if (label.isEmpty()) label = state.src.substring(labelStart, labelEnd)
        val reference = state.references[normalizeReference(label)]
        if (reference == null) {
            state.pos = oldPos
            return false
        }
        href = reference.href
        title = reference.title
    }

    if (!silent) {
        state.pos = labelStart
        state.posMax = labelEnd
        val open = state.push("link_open", "a", 1)
        open.attrs["href"] = href
        if (title.isNotEmpty()) open.attrs["title"] = title
        state.linkLevel++
        parser.tokenize(state)
        state.linkLevel--
        state.push("link_close", "a", -1)
    }

    state.pos = pos
    state.posMax = max
    return true
}

internal fun parseImage(state: MarkdownInlineState, parser: MarkdownInlineParser, silent: Boolean): Boolean {
    val oldPos = state.pos
    if (state.src[state.pos] != '!' || state.pos + 1 >= state.posMax || state.src[state.pos + 1] != '[') return false

    val max = state.posMax
    val labelStart = state.pos + 2
    val labelEnd = parser.parseLinkLabel(state, state.pos + 1, false)
    if (labelEnd < 0) return false

    var href = ""
    var title = ""
    var pos = labelEnd + 1

    if (pos < max && state.src[pos] == '(') {
        pos++
        while (pos < max && (isMarkdownSpace(state.src[pos]) || state.src[pos] == '\n')) pos++
        if (pos >= max) return false

        val destination = parseLinkDestination(state.src, pos, max)
        if (destination.ok) {
            href = normalizeMarkdownLink(destination.text)
            if (validImage(href)) {
                pos = destination.pos
            } else {
                href = ""
            }
        }

        val titleStart = pos
        while (pos < max && (isMarkdownSpace(state.src[pos]) || state.src[pos] == '\n')) pos++
        val parsedTitle = parseLinkTitle(state.src, pos, max)
        if (pos < max && titleStart != pos && parsedTitle.ok) {
            title = parsedTitle.text
            pos = parsedTitle.pos
            while (pos < max && (isMarkdownSpace(state.src[pos]) || state.src[pos] == '\n')) pos++
        } else {
            title = ""
        }

        if (pos >= max || state.src[pos] != ')') return false
        pos++
    } else {
        if (state.references.isEmpty()) return false
        var label = ""
        if (pos < max && state.src[pos] == '[') {
            val referenceStart = pos + 1
            val referenceEnd = parser.parseLinkLabel(state, pos, false)
            if (referenceEnd >= 0) {
                label = state.src.substring(referenceStart, referenceEnd)
                pos = referenceEnd + 1
            } else {
                pos = labelEnd + 1
            }
        } else {
            pos = labelEnd + 1
        }
        if (label.isEmpty()) label = state.src.substring(labelStart, labelEnd)
        val reference = state.references[normalizeReference(label)]
        if (reference == null) {
            state.pos = oldPos
            return false
        }
        href = reference.href
        title = reference.title
        if (!validImage(href)) {
            state.pos = oldPos
            return false
        }
    }

    if (!silent) {
        val alt = state.src.substring(labelStart, labelEnd)
        val altTokens = MarkdownInlineParser(alt, state.references, state.options).parse()
        val token = state.push("image", "img", 0)
        token.attrs["src"] = href
        token.attrs["alt"] = ""
        if (title.isNotEmpty()) token.attrs["title"] = title
        token.content = alt
        token.children = altTokens
    }

    state.pos = pos
    state.posMax = max
    return true
}
