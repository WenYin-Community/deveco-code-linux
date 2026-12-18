package org.deveco.code.session.ui.markdown

internal fun parseBlockQuote(state: MarkdownBlockState, startLine: Int, endLine: Int, silent: Boolean): Boolean {
    var pos = state.bMarks[startLine] + state.tShift[startLine]
    var max = state.eMarks[startLine]
    if (state.sCount[startLine] - state.blkIndent >= 4) return false
    if (pos >= max || state.src[pos] != '>') return false
    if (silent) return true

    val oldLineMax = state.lineMax
    val oldBMarks = mutableListOf<Int>()
    val oldBsCount = mutableListOf<Int>()
    val oldSCount = mutableListOf<Int>()
    val oldTShift = mutableListOf<Int>()
    val oldParentType = state.parentType
    state.parentType = "blockquote"

    var lastLineEmpty = false
    var nextLine = startLine
    while (nextLine < endLine) {
        val isOutdented = state.sCount[nextLine] < state.blkIndent
        pos = state.bMarks[nextLine] + state.tShift[nextLine]
        max = state.eMarks[nextLine]

        if (pos >= max) break

        if (state.src[pos] == '>' && !isOutdented) {
            var initial = state.sCount[nextLine] + 1
            var adjustTab = false
            var spaceAfterMarker = false
            pos++

            when {
                pos < max && state.src[pos] == ' ' -> {
                    pos++
                    initial++
                }

                pos < max && state.src[pos] == '\t' -> {
                    spaceAfterMarker = true
                    if ((state.bsCount[nextLine] + initial) % 4 == 3) {
                        pos++
                        initial++
                    } else {
                        adjustTab = true
                    }
                }
            }

            var offset = initial
            oldBMarks.add(state.bMarks[nextLine])
            state.bMarks[nextLine] = pos
            while (pos < max) {
                val ch = state.src[pos]
                if (!isMarkdownSpace(ch)) break
                offset = if (ch == '\t') {
                    offset + 4 - (offset + state.bsCount[nextLine] + if (adjustTab) 1 else 0) % 4
                } else {
                    offset + 1
                }
                pos++
            }

            lastLineEmpty = pos >= max
            oldBsCount.add(state.bsCount[nextLine])
            state.bsCount[nextLine] = state.sCount[nextLine] + 1 + if (spaceAfterMarker) 1 else 0
            oldSCount.add(state.sCount[nextLine])
            state.sCount[nextLine] = offset - initial
            oldTShift.add(state.tShift[nextLine])
            state.tShift[nextLine] = pos - state.bMarks[nextLine]
            nextLine++
            continue
        }

        if (lastLineEmpty) break

        val terminated = state.rulesFor("blockquote").any { it.run(state, nextLine, endLine, true) }
        if (terminated) {
            state.lineMax = nextLine
            if (state.blkIndent != 0) {
                oldBMarks.add(state.bMarks[nextLine])
                oldBsCount.add(state.bsCount[nextLine])
                oldTShift.add(state.tShift[nextLine])
                oldSCount.add(state.sCount[nextLine])
                state.sCount[nextLine] -= state.blkIndent
            }
            break
        }

        oldBMarks.add(state.bMarks[nextLine])
        oldBsCount.add(state.bsCount[nextLine])
        oldTShift.add(state.tShift[nextLine])
        oldSCount.add(state.sCount[nextLine])
        state.sCount[nextLine] = -1
        nextLine++
    }

    val oldIndent = state.blkIndent
    state.blkIndent = 0
    val open = state.push("blockquote_open", "blockquote", 1)
    open.markup = ">"
    open.mapStart = startLine
    state.parser.tokenize(state, startLine, nextLine)
    val close = state.push("blockquote_close", "blockquote", -1)
    close.markup = ">"

    state.lineMax = oldLineMax
    state.parentType = oldParentType
    open.mapEnd = state.line

    oldTShift.forEachIndexed { index, value ->
        val line = index + startLine
        state.bMarks[line] = oldBMarks[index]
        state.tShift[line] = value
        state.sCount[line] = oldSCount[index]
        state.bsCount[line] = oldBsCount[index]
    }
    state.blkIndent = oldIndent
    return true
}

private fun skipBulletListMarker(state: MarkdownBlockState, startLine: Int): Int {
    val max = state.eMarks[startLine]
    var pos = state.bMarks[startLine] + state.tShift[startLine]
    if (pos >= max) return -1
    val marker = state.src[pos++]
    if (marker != '*' && marker != '-' && marker != '+') return -1
    if (pos < max && !isMarkdownSpace(state.src[pos])) return -1
    return pos
}

private fun skipOrderedListMarker(state: MarkdownBlockState, startLine: Int): Int {
    val start = state.bMarks[startLine] + state.tShift[startLine]
    val max = state.eMarks[startLine]
    var pos = start
    if (pos + 1 >= max) return -1

    var ch = state.src[pos++]
    if (ch !in '0'..'9') return -1
    while (true) {
        if (pos >= max) return -1
        ch = state.src[pos++]
        if (ch in '0'..'9') {
            if (pos - start >= 10) return -1
            continue
        }
        if (ch == ')' || ch == '.') break
        return -1
    }
    if (pos < max && !isMarkdownSpace(state.src[pos])) return -1
    return pos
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

internal fun parseList(state: MarkdownBlockState, startLine: Int, endLine: Int, silent: Boolean): Boolean {
    var nextLine = startLine
    var tight = true
    if (state.sCount[nextLine] - state.blkIndent >= 4) return false

    if (state.listIndent >= 0 &&
        state.sCount[nextLine] - state.listIndent >= 4 &&
        state.sCount[nextLine] < state.blkIndent
    ) {
        return false
    }

    var isTerminatingParagraph = false
    if (silent && state.parentType == "paragraph" && state.sCount[nextLine] >= state.blkIndent) {
        isTerminatingParagraph = true
    }

    var isOrdered = false
    var markerValue = 1
    var posAfterMarker = skipOrderedListMarker(state, nextLine)
    if (posAfterMarker >= 0) {
        isOrdered = true
        val markerStart = state.bMarks[nextLine] + state.tShift[nextLine]
        markerValue = state.src.substring(markerStart, posAfterMarker - 1).toIntOrNull() ?: 1
        if (isTerminatingParagraph && markerValue != 1) return false
    } else {
        posAfterMarker = skipBulletListMarker(state, nextLine)
        if (posAfterMarker < 0) return false
    }
    if (isTerminatingParagraph && state.skipSpaces(posAfterMarker) >= state.eMarks[nextLine]) {
        return false
    }

    if (silent) return true

    val markerChar = state.src[posAfterMarker - 1]
    val listTokenIndex = state.tokens.size
    val open = if (isOrdered) {
        state.push("ordered_list_open", "ol", 1).also {
            if (markerValue != 1) it.attrs["start"] = markerValue.toString()
        }
    } else {
        state.push("bullet_list_open", "ul", 1)
    }
    open.mapStart = nextLine
    open.markup = markerChar.toString()

    val oldParentType = state.parentType
    state.parentType = "list"
    var previousEmptyEnd = false
    val terminatorRules = state.rulesFor("list")

    while (nextLine < endLine) {
        var pos = posAfterMarker
        val max = state.eMarks[nextLine]
        val initial = state.sCount[nextLine] + posAfterMarker - (state.bMarks[nextLine] + state.tShift[nextLine])
        var offset = initial

        while (pos < max) {
            val ch = state.src[pos]
            when {
                ch == '\t' -> offset += 4 - (offset + state.bsCount[nextLine]) % 4
                ch == ' ' -> offset++
                else -> break
            }
            pos++
        }

        val contentStart = pos
        var indentAfterMarker = if (contentStart >= max) 1 else offset - initial
        if (indentAfterMarker > 4) indentAfterMarker = 1
        val indent = initial + indentAfterMarker

        val item = state.push("list_item_open", "li", 1)
        item.markup = markerChar.toString()
        item.mapStart = nextLine
        if (isOrdered) {
            item.info = state.src.substring(
                state.bMarks[nextLine] + state.tShift[nextLine],
                posAfterMarker - 1,
            )
        }

        val oldTight = state.tight
        val oldTShift = state.tShift[nextLine]
        val oldSCount = state.sCount[nextLine]
        val oldListIndent = state.listIndent
        state.listIndent = state.blkIndent
        state.blkIndent = indent
        state.tight = true
        state.tShift[nextLine] = contentStart - state.bMarks[nextLine]
        state.sCount[nextLine] = offset

        if (contentStart >= max && state.isEmpty(nextLine + 1)) {
            state.line = minOf(state.line + 2, endLine)
        } else {
            state.parser.tokenize(state, nextLine, endLine)
        }

        if (!state.tight || previousEmptyEnd) tight = false
        previousEmptyEnd = state.line - nextLine > 1 && state.isEmpty(state.line - 1)

        state.blkIndent = state.listIndent
        state.listIndent = oldListIndent
        state.tShift[nextLine] = oldTShift
        state.sCount[nextLine] = oldSCount
        state.tight = oldTight

        state.push("list_item_close", "li", -1).markup = markerChar.toString()
        nextLine = state.line
        item.mapEnd = nextLine
        if (nextLine >= endLine) break
        if (state.sCount[nextLine] < state.blkIndent) break
        if (state.sCount[nextLine] - state.blkIndent >= 4) break
        if (terminatorRules.any { it.run(state, nextLine, endLine, true) }) break

        if (isOrdered) {
            posAfterMarker = skipOrderedListMarker(state, nextLine)
            if (posAfterMarker < 0) break
        } else {
            posAfterMarker = skipBulletListMarker(state, nextLine)
            if (posAfterMarker < 0) break
        }
        if (markerChar != state.src[posAfterMarker - 1]) break
    }

    val close = if (isOrdered) {
        state.push("ordered_list_close", "ol", -1)
    } else {
        state.push("bullet_list_close", "ul", -1)
    }
    close.markup = markerChar.toString()
    open.mapEnd = nextLine
    state.line = nextLine
    state.parentType = oldParentType
    if (tight) markTightParagraphs(state, listTokenIndex)
    return true
}
