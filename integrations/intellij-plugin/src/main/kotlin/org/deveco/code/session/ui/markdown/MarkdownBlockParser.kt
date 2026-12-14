package org.deveco.code.session.ui.markdown

internal class MarkdownBlockRule(
    val name: String,
    val alt: Set<String>,
    val run: (MarkdownBlockState, Int, Int, Boolean) -> Boolean,
)

internal class MarkdownBlockParser {
    internal var options: MarkdownOptions = MarkdownOptions()

    private val rules: List<MarkdownBlockRule> = listOf(
        MarkdownBlockRule("table", setOf("paragraph", "reference"), ::parseTable),
        MarkdownBlockRule("code", emptySet(), ::parseCode),
        MarkdownBlockRule("fence", setOf("paragraph", "reference", "blockquote", "list"), ::parseFence),
        MarkdownBlockRule("blockquote", setOf("paragraph", "reference", "blockquote", "list"), ::parseBlockQuote),
        MarkdownBlockRule(
            "math_block",
            setOf("paragraph", "reference", "blockquote", "list"),
            ::parseMathBlock,
        ),
        MarkdownBlockRule("hr", setOf("paragraph", "reference", "blockquote", "list"), ::parseThematicBreak),
        MarkdownBlockRule("list", setOf("paragraph", "reference", "blockquote"), ::parseList),
        MarkdownBlockRule("reference", emptySet(), ::parseReference),
        MarkdownBlockRule("html_block", setOf("paragraph", "reference", "blockquote"), ::parseHtmlBlock),
        MarkdownBlockRule("heading", setOf("paragraph", "reference", "blockquote"), ::parseHeading),
        MarkdownBlockRule("lheading", emptySet(), ::parseSetextHeading),
        MarkdownBlockRule(
            "deflist",
            setOf("paragraph", "reference", "blockquote"),
            ::parseDefinitionList,
        ),
        MarkdownBlockRule("paragraph", emptySet(), ::parseParagraph),
    )

    fun parse(source: String, options: MarkdownOptions = MarkdownOptions()): MarkdownParseResult {
        if (source.isEmpty()) return MarkdownParseResult(mutableListOf())
        this.options = options
        val state = MarkdownBlockState(normalizeMarkdownSource(source), this)
        tokenize(state, 0, state.lineMax)
        return MarkdownParseResult(state.tokens, state.references)
    }

    fun rulesFor(context: String): List<MarkdownBlockRule> =
        if (context.isEmpty()) rules else rules.filter { context in it.alt }

    fun tokenize(state: MarkdownBlockState, startLine: Int, endLine: Int) {
        var line = startLine
        var hasEmptyLines = false

        while (line < endLine) {
            state.line = state.skipEmptyLines(line)
            line = state.line
            if (line >= endLine) break
            if (state.sCount[line] < state.blkIndent) break
            if (state.level >= options.maxNesting) {
                state.line = endLine
                break
            }

            val previousLine = state.line
            val matched = rules.firstOrNull { rule -> rule.run(state, line, endLine, false) }
                ?: error("No markdown block rule matched line $line")
            check(state.line > previousLine) { "Markdown block rule ${matched.name} did not advance" }

            state.tight = !hasEmptyLines
            if (state.isEmpty(state.line - 1)) hasEmptyLines = true

            line = state.line
            if (line < endLine && state.isEmpty(line)) {
                hasEmptyLines = true
                line++
                state.line = line
            }
        }
    }
}

/**
 * Generated Markdown occasionally escapes nested fences with a zero-width
 * character. Strip those before the fence rule sees the line.
 */
internal fun normalizeMarkdownSource(source: String): String {
    val normalized = source.replace("\r\n", "\n").replace('\r', '\n').replace('\u0000', '\uFFFD')
    val output = StringBuilder(normalized.length)
    normalized.lineSequence().forEachIndexed { index, line ->
        if (index > 0) output.append('\n')
        var cursor = 0
        while (cursor < line.length && (line[cursor] == ' ' || line[cursor] == '\t')) {
            output.append(line[cursor])
            cursor++
        }
        while (cursor < line.length && (line[cursor] == '\u200B' || line[cursor] == '\uFEFF')) {
            cursor++
        }
        output.append(line, cursor, line.length)
    }
    return output.toString()
}

private fun parseCode(state: MarkdownBlockState, startLine: Int, endLine: Int, silent: Boolean): Boolean {
    if (state.sCount[startLine] - state.blkIndent < 4) return false

    var nextLine = startLine + 1
    var last = nextLine
    while (nextLine < endLine) {
        if (state.isEmpty(nextLine)) {
            nextLine++
            continue
        }
        if (state.sCount[nextLine] - state.blkIndent >= 4) {
            nextLine++
            last = nextLine
            continue
        }
        break
    }

    state.line = last
    val token = state.push("code_block", "code", 0)
    token.content = state.getLines(startLine, last, 4 + state.blkIndent, false) + "\n"
    token.mapStart = startLine
    token.mapEnd = state.line
    return true
}

private fun parseFence(state: MarkdownBlockState, startLine: Int, endLine: Int, silent: Boolean): Boolean {
    if (state.sCount[startLine] - state.blkIndent >= 4) return false
    var pos = state.bMarks[startLine] + state.tShift[startLine]
    var max = state.eMarks[startLine]
    if (pos + 3 > max) return false

    val marker = state.src[pos]
    if (marker != '~' && marker != '`') return false

    val memory = pos
    pos = state.skipChars(pos, marker)
    val length = pos - memory
    if (length < 3) return false

    val markup = state.src.substring(memory, pos)
    val params = state.src.substring(pos, max)
    if (marker == '`' && params.contains('`')) return false
    if (silent) return true

    var nextLine = startLine
    var haveEndMarker = false
    while (true) {
        nextLine++
        if (nextLine >= endLine) break

        pos = state.bMarks[nextLine] + state.tShift[nextLine]
        max = state.eMarks[nextLine]
        if (pos < max && state.sCount[nextLine] < state.blkIndent) break
        if (pos >= max) continue
        if (state.src[pos] != marker) continue
        if (state.sCount[nextLine] - state.blkIndent >= 4) continue

        val closingStart = pos
        pos = state.skipChars(pos, marker)
        if (pos - closingStart < length) continue
        pos = state.skipSpaces(pos)
        if (pos < max) continue
        haveEndMarker = true
        break
    }

    state.line = nextLine + if (haveEndMarker) 1 else 0
    val token = state.push("fence", "code", 0)
    token.info = params
    token.content = state.getLines(startLine + 1, nextLine, state.sCount[startLine], true)
    token.markup = markup
    token.mapStart = startLine
    token.mapEnd = state.line
    return true
}

private fun parseMathBlock(state: MarkdownBlockState, startLine: Int, endLine: Int, silent: Boolean): Boolean {
    var pos = state.bMarks[startLine] + state.tShift[startLine]
    var max = state.eMarks[startLine]
    if (pos + 2 > max || !state.src.startsWith("$$", pos)) return false

    pos += 2
    var firstLine = state.src.substring(pos, max)
    if (silent) return true

    var found = false
    var lastLine = ""
    if (firstLine.trim().endsWith("$$")) {
        firstLine = firstLine.trim().dropLast(2)
        found = true
    }

    var nextLine = startLine
    while (!found) {
        nextLine++
        if (nextLine >= endLine) break

        pos = state.bMarks[nextLine] + state.tShift[nextLine]
        max = state.eMarks[nextLine]
        if (pos < max && state.tShift[nextLine] < state.blkIndent) break

        if (state.src.substring(pos, max).trim().endsWith("$$")) {
            val lastPos = state.src.substring(0, max).lastIndexOf("$$")
            lastLine = state.src.substring(pos, lastPos)
            found = true
        }
    }

    val content = buildString {
        if (firstLine.trim().isNotEmpty()) {
            append(firstLine)
            append('\n')
        }
        append(
            state.getLines(
                startLine + 1,
                minOf(nextLine, endLine),
                state.tShift[startLine],
                true,
            ),
        )
        if (lastLine.trim().isNotEmpty()) append(lastLine)
    }

    state.line = minOf(nextLine + 1, endLine)
    val token = state.push("math_block", "math", 0)
    token.block = true
    token.content = content
    token.markup = "$$"
    token.mapStart = startLine
    token.mapEnd = state.line
    return true
}

private fun parseHeading(state: MarkdownBlockState, startLine: Int, endLine: Int, silent: Boolean): Boolean {
    if (state.sCount[startLine] - state.blkIndent >= 4) return false
    var pos = state.bMarks[startLine] + state.tShift[startLine]
    var max = state.eMarks[startLine]
    if (pos >= max) return false
    var ch = state.src[pos]
    if (ch != '#') return false

    var level = 1
    pos++
    ch = if (pos < max) state.src[pos] else '\u0000'
    while (ch == '#' && pos < max && level <= 6) {
        level++
        pos++
        ch = if (pos < max) state.src[pos] else '\u0000'
    }
    if (level > 6 || (pos < max && !isMarkdownSpace(ch))) return false
    if (silent) return true

    max = state.skipSpacesBack(max, pos)
    val tail = state.skipCharsBack(max, '#', pos)
    if (tail > pos && isMarkdownSpace(state.src[tail - 1])) max = tail

    state.line = startLine + 1
    val open = state.push("heading_open", "h$level", 1)
    open.markup = "#".repeat(level)
    open.mapStart = startLine
    open.mapEnd = state.line

    val inline = state.push("inline", "", 0)
    inline.content = state.src.substring(pos, max).trim()
    inline.mapStart = startLine
    inline.mapEnd = state.line
    inline.children = mutableListOf()

    val close = state.push("heading_close", "h$level", -1)
    close.markup = "#".repeat(level)
    return true
}

private fun parseSetextHeading(state: MarkdownBlockState, startLine: Int, endLine: Int, silent: Boolean): Boolean {
    if (state.sCount[startLine] - state.blkIndent >= 4) return false

    val oldParentType = state.parentType
    state.parentType = "paragraph"
    var level = 0
    var marker = ""
    var nextLine = startLine + 1

    while (nextLine < endLine && !state.isEmpty(nextLine)) {
        if (state.sCount[nextLine] - state.blkIndent > 3) {
            nextLine++
            continue
        }

        if (state.sCount[nextLine] >= state.blkIndent) {
            var pos = state.bMarks[nextLine] + state.tShift[nextLine]
            val max = state.eMarks[nextLine]
            if (pos < max) {
                marker = state.src[pos].toString()
                if (marker == "-" || marker == "=") {
                    pos = state.skipChars(pos, marker[0])
                    pos = state.skipSpaces(pos)
                    if (pos >= max) {
                        level = if (marker == "=") 1 else 2
                        break
                    }
                }
            }
        }

        if (state.sCount[nextLine] < 0) {
            nextLine++
            continue
        }
        if (state.rulesFor("paragraph").any { it.run(state, nextLine, endLine, true) }) break
        nextLine++
    }

    if (level == 0) {
        state.parentType = oldParentType
        return false
    }

    val content = state.getLines(startLine, nextLine, state.blkIndent, false).trim()
    state.line = nextLine + 1

    val open = state.push("heading_open", "h$level", 1)
    open.markup = marker
    open.mapStart = startLine
    open.mapEnd = state.line

    val inline = state.push("inline", "", 0)
    inline.content = content
    inline.mapStart = startLine
    inline.mapEnd = state.line - 1
    inline.children = mutableListOf()

    state.push("heading_close", "h$level", -1).markup = marker
    state.parentType = oldParentType
    return true
}

private fun parseThematicBreak(state: MarkdownBlockState, startLine: Int, endLine: Int, silent: Boolean): Boolean {
    if (state.sCount[startLine] - state.blkIndent >= 4) return false
    val max = state.eMarks[startLine]
    var pos = state.bMarks[startLine] + state.tShift[startLine]
    if (pos >= max) return false
    val marker = state.src[pos++]
    if (marker != '*' && marker != '-' && marker != '_') return false

    var count = 1
    while (pos < max) {
        val ch = state.src[pos++]
        if (ch != marker && !isMarkdownSpace(ch)) return false
        if (ch == marker) count++
    }
    if (count < 3) return false
    if (silent) return true

    state.line = startLine + 1
    val token = state.push("hr", "hr", 0)
    token.mapStart = startLine
    token.mapEnd = state.line
    token.markup = marker.toString().repeat(count)
    return true
}

private fun parseParagraph(state: MarkdownBlockState, startLine: Int, endLine: Int, silent: Boolean): Boolean {
    val oldParentType = state.parentType
    var nextLine = startLine + 1
    state.parentType = "paragraph"

    while (nextLine < endLine && !state.isEmpty(nextLine)) {
        if (state.sCount[nextLine] - state.blkIndent > 3) {
            nextLine++
            continue
        }
        if (state.sCount[nextLine] < 0) {
            nextLine++
            continue
        }
        if (state.rulesFor("paragraph").any { it.run(state, nextLine, endLine, true) }) break
        nextLine++
    }

    val content = state.getLines(startLine, nextLine, state.blkIndent, false).trim()
    state.line = nextLine

    val open = state.push("paragraph_open", "p", 1)
    open.mapStart = startLine
    open.mapEnd = state.line

    val inline = state.push("inline", "", 0)
    inline.content = content
    inline.mapStart = startLine
    inline.mapEnd = state.line
    inline.children = mutableListOf()

    state.push("paragraph_close", "p", -1)
    state.parentType = oldParentType
    return true
}
