package org.deveco.code.session.ui.markdown

internal fun parseReference(state: MarkdownBlockState, startLine: Int, endLine: Int, silent: Boolean): Boolean {
    var pos = state.bMarks[startLine] + state.tShift[startLine]
    val firstLineMax = state.eMarks[startLine]
    var nextLine = startLine + 1

    if (state.sCount[startLine] - state.blkIndent >= 4) return false
    if (pos >= firstLineMax || state.src[pos] != '[') return false

    fun getNextLine(line: Int): String? {
        if (line >= state.lineMax || state.isEmpty(line)) return null
        val isContinuation = state.sCount[line] - state.blkIndent > 3 || state.sCount[line] < 0
        if (!isContinuation) {
            val oldParentType = state.parentType
            state.parentType = "reference"
            val terminated = state.rulesFor("reference").any { it.run(state, line, endLine, true) }
            state.parentType = oldParentType
            if (terminated) {
                return null
            }
        }
        val lineStart = state.bMarks[line] + state.tShift[line]
        return state.src.substring(lineStart, minOf(state.eMarks[line] + 1, state.src.length))
    }

    val content = StringBuilder(
        state.src.substring(pos, minOf(firstLineMax + 1, state.src.length)),
    )
    var max = content.length
    var labelEnd = -1

    pos = 1
    while (pos < max) {
        when (content[pos]) {
            '[' -> return false

            ']' -> {
                labelEnd = pos
                break
            }

            '\n' -> {
                val lineContent = getNextLine(nextLine)
                if (lineContent != null) {
                    content.append(lineContent)
                    max = content.length
                    nextLine++
                }
            }

            '\\' -> {
                pos++
                if (pos < max && content[pos] == '\n') {
                    val lineContent = getNextLine(nextLine)
                    if (lineContent != null) {
                        content.append(lineContent)
                        max = content.length
                        nextLine++
                    }
                }
            }
        }
        pos++
    }

    if (labelEnd < 0 || labelEnd + 1 >= max || content[labelEnd + 1] != ':') return false

    pos = labelEnd + 2
    while (pos < max) {
        when {
            content[pos] == '\n' -> {
                val lineContent = getNextLine(nextLine) ?: break
                content.append(lineContent)
                max = content.length
                nextLine++
                pos++
            }

            isMarkdownSpace(content[pos]) -> pos++

            else -> break
        }
    }

    val destination = parseLinkDestination(content.toString(), pos, max)
    if (!destination.ok) return false
    val href = normalizeMarkdownLink(destination.text)
    if (!validLink(href)) return false

    pos = destination.pos
    val destinationEndPos = pos
    val destinationEndLine = nextLine
    val titleStart = pos

    while (pos < max) {
        when {
            content[pos] == '\n' -> {
                val lineContent = getNextLine(nextLine) ?: break
                content.append(lineContent)
                max = content.length
                nextLine++
                pos++
            }

            isMarkdownSpace(content[pos]) -> pos++

            else -> break
        }
    }

    var title = parseLinkTitle(content.toString(), pos, max)
    while (title.canContinue) {
        val lineContent = getNextLine(nextLine) ?: break
        content.append(lineContent)
        pos = max
        max = content.length
        nextLine++
        title = parseLinkTitle(content.toString(), pos, max, title)
    }

    val titleText: String
    if (pos < max && titleStart != pos && title.ok) {
        titleText = title.text
        pos = title.pos
    } else {
        titleText = ""
        pos = destinationEndPos
        nextLine = destinationEndLine
    }

    while (pos < max && isMarkdownSpace(content[pos])) pos++

    if (pos < max && content[pos] != '\n') {
        if (titleText.isEmpty()) return false
        pos = destinationEndPos
        nextLine = destinationEndLine
        while (pos < max && isMarkdownSpace(content[pos])) pos++
    }

    if (pos < max && content[pos] != '\n') return false

    val label = normalizeReference(content.substring(1, labelEnd))
    if (label.isEmpty()) return false
    if (silent) return true

    state.references.putIfAbsent(label, MarkdownReference(href, titleText))
    state.line = nextLine
    return true
}
