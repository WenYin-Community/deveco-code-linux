package org.deveco.code.session.ui.markdown

internal fun parseEmphasis(state: MarkdownInlineState, silent: Boolean): Boolean {
    if (silent) return false
    val marker = state.src[state.pos]
    if (marker != '_' && marker != '*') return false

    val scanned = state.scanDelims(state.pos, marker == '*')
    repeat(scanned.length) {
        state.push("text", "", 0).content = marker.toString()
        state.delimiters.add(
            MarkdownDelimiter(
                marker = marker,
                length = scanned.length,
                token = state.tokens.lastIndex,
                open = scanned.canOpen,
                close = scanned.canClose,
            ),
        )
    }
    state.pos += scanned.length
    return true
}

internal fun parseStrikethrough(state: MarkdownInlineState, silent: Boolean): Boolean {
    if (silent) return false
    if (state.src[state.pos] != '~') return false

    val scanned = state.scanDelims(state.pos, true)
    var length = scanned.length
    if (length < 2) return false
    if (length % 2 == 1) {
        state.push("text", "", 0).content = "~"
        length--
    }

    repeat(length / 2) {
        state.push("text", "", 0).content = "~~"
        state.delimiters.add(
            MarkdownDelimiter(
                marker = '~',
                length = 0,
                token = state.tokens.lastIndex,
                open = scanned.canOpen,
                close = scanned.canClose,
            ),
        )
    }
    state.pos += scanned.length
    return true
}

internal fun parseMark(state: MarkdownInlineState, silent: Boolean): Boolean {
    if (silent) return false
    if (state.src[state.pos] != '=') return false

    val scanned = state.scanDelims(state.pos, true)
    var length = scanned.length
    if (length < 2) return false
    if (length % 2 == 1) {
        state.push("text", "", 0).content = "="
        length--
    }

    repeat(length / 2) {
        state.push("text", "", 0).content = "=="
        if (scanned.canOpen || scanned.canClose) {
            state.delimiters.add(
                MarkdownDelimiter(
                    marker = '=',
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

internal fun balancePairs(state: MarkdownInlineState) {
    processDelimiters(state.delimiters)
    state.tokenDelimiters.forEach { delimiters ->
        if (delimiters != null) processDelimiters(delimiters)
    }
}

private fun processDelimiters(delimiters: MutableList<MarkdownDelimiter>) {
    val max = delimiters.size
    if (max == 0) return

    val openersBottom = mutableMapOf<Char, IntArray>()
    var headerIndex = 0
    var lastTokenIndex = -2
    val jumps = IntArray(max)

    for (closerIndex in 0 until max) {
        val closer = delimiters[closerIndex]
        if (delimiters[headerIndex].marker != closer.marker || lastTokenIndex != closer.token - 1) {
            headerIndex = closerIndex
        }
        lastTokenIndex = closer.token
        if (!closer.close) continue

        val bottoms = openersBottom.getOrPut(closer.marker) { IntArray(6) { -1 } }
        val minOpenerIndex = bottoms[(if (closer.open) 3 else 0) + closer.length % 3]
        var openerIndex = headerIndex - jumps[headerIndex] - 1
        var newMinOpenerIndex = openerIndex

        while (openerIndex > minOpenerIndex) {
            val opener = delimiters[openerIndex]
            if (opener.marker != closer.marker) {
                openerIndex -= jumps[openerIndex] + 1
                continue
            }

            if (opener.open && opener.end < 0) {
                var oddMatch = false
                if (opener.close || closer.open) {
                    if ((opener.length + closer.length) % 3 == 0) {
                        if (opener.length % 3 != 0 || closer.length % 3 != 0) oddMatch = true
                    }
                }

                if (!oddMatch) {
                    val lastJump = if (openerIndex > 0 && !delimiters[openerIndex - 1].open) {
                        jumps[openerIndex - 1] + 1
                    } else {
                        0
                    }
                    jumps[closerIndex] = closerIndex - openerIndex + lastJump
                    jumps[openerIndex] = lastJump
                    closer.open = false
                    opener.end = closerIndex
                    opener.close = false
                    newMinOpenerIndex = -1
                    lastTokenIndex = -2
                    break
                }
            }
            openerIndex -= jumps[openerIndex] + 1
        }

        if (newMinOpenerIndex != -1) {
            bottoms[(if (closer.open) 3 else 0) + closer.length % 3] = newMinOpenerIndex
        }
    }
}

internal fun emphasisPostProcess(state: MarkdownInlineState) {
    processEmphasis(state, state.delimiters)
    state.tokenDelimiters.forEach { delimiters ->
        if (delimiters != null) processEmphasis(state, delimiters)
    }
}

private fun processEmphasis(state: MarkdownInlineState, delimiters: List<MarkdownDelimiter>) {
    var index = delimiters.lastIndex
    while (index >= 0) {
        val start = delimiters[index]
        if (start.marker != '_' && start.marker != '*' && start.marker != '=' && start.marker != '+') {
            index--
            continue
        }
        if (start.end == -1) {
            index--
            continue
        }

        val end = delimiters[start.end]
        val strong = start.marker != '=' && start.marker != '+' &&
            index > 0 &&
            delimiters[index - 1].end == start.end + 1 &&
            delimiters[index - 1].marker == start.marker &&
            delimiters[index - 1].token == start.token - 1 &&
            start.end + 1 < delimiters.size &&
            delimiters[start.end + 1].token == end.token + 1

        val marker = start.marker.toString()
        val openType = when {
            start.marker == '=' -> "mark_open"
            start.marker == '+' -> "ins_open"
            strong -> "strong_open"
            else -> "em_open"
        }
        val closeType = when {
            start.marker == '=' -> "mark_close"
            start.marker == '+' -> "ins_close"
            strong -> "strong_close"
            else -> "em_close"
        }
        val tag = when {
            start.marker == '=' -> "mark"
            start.marker == '+' -> "ins"
            strong -> "strong"
            else -> "em"
        }
        state.tokens[start.token].apply {
            type = openType
            this.tag = tag
            nesting = 1
            markup = if (strong || start.marker == '=' || start.marker == '+') "$marker$marker" else marker
            content = ""
        }
        state.tokens[end.token].apply {
            type = closeType
            this.tag = tag
            nesting = -1
            markup = if (strong || start.marker == '=' || start.marker == '+') "$marker$marker" else marker
            content = ""
        }

        if (strong) {
            state.tokens[delimiters[index - 1].token].content = ""
            state.tokens[delimiters[start.end + 1].token].content = ""
            index--
        }
        index--
    }
    relocateLoneMarkers(state, delimiters, '=', "mark_close")
    relocateLoneMarkers(state, delimiters, '+', "ins_close")
}

private fun relocateLoneMarkers(
    state: MarkdownInlineState,
    delimiters: List<MarkdownDelimiter>,
    marker: Char,
    closeType: String,
) {
    val loneMarkers = delimiters.mapNotNull { start ->
        if (start.marker != marker || start.end == -1) return@mapNotNull null
        val end = delimiters[start.end]
        (end.token - 1).takeIf {
            state.tokens.getOrNull(it)?.let { token ->
                token.type == "text" && token.content == marker.toString()
            } == true
        }
    }.toMutableList()
    while (loneMarkers.isNotEmpty()) {
        val index = loneMarkers.removeLast()
        var target = index + 1
        while (target < state.tokens.size && state.tokens[target].type == closeType) target++
        target--
        if (index == target) continue
        val token = state.tokens[target]
        state.tokens[target] = state.tokens[index]
        state.tokens[index] = token
    }
}

internal fun strikethroughPostProcess(state: MarkdownInlineState) {
    processStrikethrough(state, state.delimiters)
    state.tokenDelimiters.forEach { delimiters ->
        if (delimiters != null) processStrikethrough(state, delimiters)
    }
}

private fun processStrikethrough(state: MarkdownInlineState, delimiters: List<MarkdownDelimiter>) {
    val loneMarkers = mutableListOf<Int>()
    delimiters.forEach { start ->
        if (start.marker != '~' || start.end == -1) return@forEach
        val end = delimiters[start.end]
        state.tokens[start.token].apply {
            type = "s_open"
            tag = "s"
            nesting = 1
            markup = "~~"
            content = ""
        }
        state.tokens[end.token].apply {
            type = "s_close"
            tag = "s"
            nesting = -1
            markup = "~~"
            content = ""
        }
        val previous = state.tokens.getOrNull(end.token - 1)
        if (previous?.type == "text" && previous.content == "~") loneMarkers.add(end.token - 1)
    }

    while (loneMarkers.isNotEmpty()) {
        val index = loneMarkers.removeLast()
        var target = index + 1
        while (target < state.tokens.size && state.tokens[target].type == "s_close") target++
        target--
        if (index == target) continue
        val token = state.tokens[target]
        state.tokens[target] = state.tokens[index]
        state.tokens[index] = token
    }
}

internal fun fragmentsJoin(state: MarkdownInlineState) {
    val tokens = state.tokens
    var level = 0
    var last = 0
    var current = 0
    while (current < tokens.size) {
        val token = tokens[current]
        if (token.nesting < 0) level--
        token.level = level
        if (token.nesting > 0) level++

        if (token.type == "text" && current + 1 < tokens.size && tokens[current + 1].type == "text") {
            tokens[current + 1].content = token.content + tokens[current + 1].content
        } else {
            if (current != last) tokens[last] = token
            last++
        }
        current++
    }
    while (tokens.size > last) tokens.removeAt(tokens.lastIndex)
}

internal fun linkifyTextTokens(tokens: MutableList<MarkdownToken>) {
    tokens.forEach { block ->
        if (block.type != "inline" || !MarkdownLinkify.pretest(block.content)) return@forEach
        val children = block.children ?: return@forEach
        var htmlLinkLevel = 0
        var index = children.lastIndex
        while (index >= 0) {
            val token = children[index]
            if (token.type == "link_close") {
                index--
                while (index >= 0 && children[index].level != token.level && children[index].type != "link_open") {
                    index--
                }
                index--
                continue
            }
            if (token.type == "html_inline") {
                if (HTML_LINK_OPEN.containsMatchIn(token.content) && htmlLinkLevel > 0) htmlLinkLevel--
                if (HTML_LINK_CLOSE.containsMatchIn(token.content)) htmlLinkLevel++
            }
            if (htmlLinkLevel > 0 || token.type != "text" || !MarkdownLinkify.test(token.content)) {
                index--
                continue
            }

            var links = MarkdownLinkify.match(token.content)
            if (links.firstOrNull()?.index == 0 &&
                index > 0 &&
                children[index - 1].type == "text_special"
            ) {
                links = links.drop(1)
            }
            if (links.isEmpty()) {
                index--
                continue
            }

            val replacement = mutableListOf<MarkdownToken>()
            var last = 0
            links.forEach { link ->
                val fullUrl = normalizeMarkdownLink(link.url)
                if (!validLink(fullUrl)) return@forEach
                val text = when {
                    link.schema.isEmpty() ->
                        normalizeMarkdownLinkText("http://${link.raw}").removePrefix("http://")

                    link.schema == "mailto:" && !link.raw.startsWith("mailto:", ignoreCase = true) ->
                        normalizeMarkdownLinkText("mailto:${link.raw}").removePrefix("mailto:")

                    else -> normalizeMarkdownLinkText(link.raw)
                }
                if (link.index > last) {
                    replacement.add(textToken(token.content.substring(last, link.index), token.level))
                }
                replacement.add(
                    MarkdownToken("link_open", "a", 1).apply {
                        attrs["href"] = fullUrl
                        markup = "linkify"
                        info = "auto"
                        level = token.level
                    },
                )
                replacement.add(textToken(text, token.level + 1))
                replacement.add(
                    MarkdownToken("link_close", "a", -1).apply {
                        markup = "linkify"
                        info = "auto"
                        level = token.level
                    },
                )
                last = link.lastIndex
            }
            if (last < token.content.length) {
                replacement.add(textToken(token.content.substring(last), token.level))
            }
            children.removeAt(index)
            children.addAll(index, replacement)
            index--
        }
    }
}

private fun textToken(content: String, level: Int) = MarkdownToken("text", "", 0).apply {
    this.content = content
    this.level = level
}
