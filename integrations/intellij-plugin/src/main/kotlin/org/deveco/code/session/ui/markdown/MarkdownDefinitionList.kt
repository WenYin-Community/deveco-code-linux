package org.deveco.code.session.ui.markdown

internal fun parseDefinitionList(state: MarkdownBlockState, startLine: Int, endLine: Int, silent: Boolean): Boolean {
    if (silent) {
        if (state.ddIndent < 0) return false
        return skipDefinitionMarker(state, startLine) >= 0
    }

    var nextLine = startLine + 1
    if (nextLine >= endLine) return false
    if (state.isEmpty(nextLine)) {
        nextLine++
        if (nextLine >= endLine) return false
    }
    if (state.sCount[nextLine] < state.blkIndent) return false
    var contentStart = skipDefinitionMarker(state, nextLine)
    if (contentStart < 0) return false

    val listTokenIndex = state.tokens.size
    var tight = true
    state.push("dl_open", "dl", 1).mapStart = startLine

    var termLine = startLine
    var definitionLine = nextLine

    definitionList@ while (true) {
        var previousEmptyEnd = false

        state.push("dt_open", "dt", 1).apply {
            mapStart = termLine
            mapEnd = termLine
        }
        val inline = state.push("inline", "", 0)
        inline.content = state.getLines(termLine, termLine + 1, state.blkIndent, false).trim()
        inline.children = mutableListOf()
        state.push("dt_close", "dt", -1)

        while (true) {
            val definition = state.push("dd_open", "dd", 1)
            definition.mapStart = nextLine

            var pos = contentStart
            val max = state.eMarks[definitionLine]
            var offset = state.sCount[definitionLine] + contentStart -
                (state.bMarks[definitionLine] + state.tShift[definitionLine])
            while (pos < max) {
                val ch = state.src[pos]
                if (!isMarkdownSpace(ch)) break
                offset += if (ch == '\t') 4 - offset % 4 else 1
                pos++
            }
            contentStart = pos

            val oldTight = state.tight
            val oldDefinitionIndent = state.ddIndent
            val oldIndent = state.blkIndent
            val oldShift = state.tShift[definitionLine]
            val oldCount = state.sCount[definitionLine]
            val oldParentType = state.parentType
            state.blkIndent = state.sCount[definitionLine] + 2
            state.ddIndent = state.blkIndent
            state.tShift[definitionLine] = contentStart - state.bMarks[definitionLine]
            state.sCount[definitionLine] = offset
            state.tight = true
            state.parentType = "deflist"

            state.parser.tokenize(state, definitionLine, endLine)

            if (!state.tight || previousEmptyEnd) tight = false
            previousEmptyEnd = state.line - definitionLine > 1 && state.isEmpty(state.line - 1)

            state.tShift[definitionLine] = oldShift
            state.sCount[definitionLine] = oldCount
            state.tight = oldTight
            state.parentType = oldParentType
            state.blkIndent = oldIndent
            state.ddIndent = oldDefinitionIndent

            state.push("dd_close", "dd", -1)

            nextLine = state.line
            definition.mapEnd = nextLine
            if (nextLine >= endLine) break@definitionList
            if (state.sCount[nextLine] < state.blkIndent) break@definitionList
            contentStart = skipDefinitionMarker(state, nextLine)
            if (contentStart < 0) break
            definitionLine = nextLine
        }

        if (nextLine >= endLine) break
        termLine = nextLine
        if (state.isEmpty(termLine)) break
        if (state.sCount[termLine] < state.blkIndent) break

        definitionLine = termLine + 1
        if (definitionLine >= endLine) break
        if (state.isEmpty(definitionLine)) definitionLine++
        if (definitionLine >= endLine) break
        if (state.sCount[definitionLine] < state.blkIndent) break
        contentStart = skipDefinitionMarker(state, definitionLine)
        if (contentStart < 0) break
    }

    state.push("dl_close", "dl", -1).mapEnd = nextLine
    state.line = nextLine
    if (tight) markTightParagraphs(state, listTokenIndex)
    return true
}

private fun skipDefinitionMarker(state: MarkdownBlockState, line: Int): Int {
    val start = state.bMarks[line] + state.tShift[line]
    val max = state.eMarks[line]
    if (start >= max) return -1
    val marker = state.src[start]
    if (marker != '~' && marker != ':') return -1
    val markerEnd = start + 1
    val content = state.skipSpaces(markerEnd)
    if (content == markerEnd || content >= max) return -1
    return markerEnd
}

private fun markTightParagraphs(state: MarkdownBlockState, index: Int) {
    val level = state.level + 2
    var current = index + 2
    while (current < state.tokens.size - 2) {
        val token = state.tokens[current]
        if (token.level == level && token.type == "paragraph_open") {
            state.tokens[current + 2].hidden = true
            token.hidden = true
            current += 2
        }
        current++
    }
}
