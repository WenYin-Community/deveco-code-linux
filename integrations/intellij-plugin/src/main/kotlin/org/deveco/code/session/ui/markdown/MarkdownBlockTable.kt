package org.deveco.code.session.ui.markdown

private const val MAX_AUTOCOMPLETED_CELLS = 0x10000

private fun getLine(state: MarkdownBlockState, line: Int): String {
    val pos = state.bMarks[line] + state.tShift[line]
    return state.src.substring(pos, state.eMarks[line])
}

private fun escapedSplit(value: String): List<String> {
    val result = mutableListOf<String>()
    var pos = 0
    var lastPos = 0
    var current = StringBuilder()
    var escaped = false

    while (pos < value.length) {
        val ch = value[pos]
        if (ch == '|') {
            if (!escaped) {
                current.append(value, lastPos, pos)
                result.add(current.toString())
                current = StringBuilder()
                lastPos = pos + 1
            } else {
                current.append(value, lastPos, pos - 1)
                lastPos = pos
            }
        }
        escaped = ch == '\\'
        pos++
    }
    current.append(value, lastPos, value.length)
    result.add(current.toString())
    return result
}

internal fun parseTable(state: MarkdownBlockState, startLine: Int, endLine: Int, silent: Boolean): Boolean {
    if (startLine + 2 > endLine) return false
    val delimiterLine = startLine + 1
    if (state.sCount[delimiterLine] < state.blkIndent) return false
    if (state.sCount[delimiterLine] - state.blkIndent >= 4) return false

    var pos = state.bMarks[delimiterLine] + state.tShift[delimiterLine]
    if (pos >= state.eMarks[delimiterLine]) return false

    val first = state.src[pos++]
    if (first != '|' && first != '-' && first != ':') return false
    if (pos >= state.eMarks[delimiterLine]) return false
    val second = state.src[pos++]
    if (second != '|' && second != '-' && second != ':' && !isMarkdownSpace(second)) return false
    if (first == '-' && isMarkdownSpace(second)) return false

    while (pos < state.eMarks[delimiterLine]) {
        val ch = state.src[pos]
        if (ch != '|' && ch != '-' && ch != ':' && !isMarkdownSpace(ch)) return false
        pos++
    }

    var delimiterText = getLine(state, delimiterLine)
    val delimiterCells = delimiterText.split('|')
    val alignments = mutableListOf<String>()
    delimiterCells.forEachIndexed { index, raw ->
        val cell = raw.trim()
        if (cell.isEmpty()) {
            if (index == 0 || index == delimiterCells.lastIndex) return@forEachIndexed
            return false
        }
        if (!Regex("^:?-+:?$").matches(cell)) return false
        alignments.add(
            when {
                cell.endsWith(':') && cell.startsWith(':') -> "center"
                cell.endsWith(':') -> "right"
                cell.startsWith(':') -> "left"
                else -> ""
            },
        )
    }

    var headerText = getLine(state, startLine).trim()
    if (!headerText.contains('|')) return false
    if (state.sCount[startLine] - state.blkIndent >= 4) return false
    val headerCells = escapedSplit(headerText).toMutableList()
    if (headerCells.firstOrNull() == "") headerCells.removeAt(0)
    if (headerCells.lastOrNull() == "") headerCells.removeAt(headerCells.lastIndex)
    if (headerCells.isEmpty() || headerCells.size != alignments.size) return false
    if (silent) return true

    val oldParentType = state.parentType
    state.parentType = "table"
    val terminatorRules = state.rulesFor("blockquote")
    val columnCount = headerCells.size

    val table = state.push("table_open", "table", 1)
    table.mapStart = startLine
    val head = state.push("thead_open", "thead", 1)
    head.mapStart = startLine
    head.mapEnd = startLine + 1
    val headerRow = state.push("tr_open", "tr", 1)
    headerRow.mapStart = startLine
    headerRow.mapEnd = startLine + 1

    headerCells.forEachIndexed { index, cell ->
        val cellToken = state.push("th_open", "th", 1)
        if (alignments[index].isNotEmpty()) cellToken.attrs["style"] = "text-align:${alignments[index]}"
        val inline = state.push("inline", "", 0)
        inline.content = cell.trim()
        inline.children = mutableListOf()
        state.push("th_close", "th", -1)
    }
    state.push("tr_close", "tr", -1)
    state.push("thead_close", "thead", -1)

    var nextLine = startLine + 2
    var body: MarkdownToken? = null
    var autocompletedCells = 0
    while (nextLine < endLine) {
        if (state.sCount[nextLine] < state.blkIndent) break
        if (terminatorRules.any { it.run(state, nextLine, endLine, true) }) break
        val lineText = getLine(state, nextLine).trim()
        if (lineText.isEmpty()) break
        if (state.sCount[nextLine] - state.blkIndent >= 4) break

        val cells = escapedSplit(lineText).toMutableList()
        if (cells.firstOrNull() == "") cells.removeAt(0)
        if (cells.lastOrNull() == "") cells.removeAt(cells.lastIndex)
        autocompletedCells += columnCount - cells.size
        if (autocompletedCells > MAX_AUTOCOMPLETED_CELLS) break

        val firstBodyRow = body == null
        if (firstBodyRow) {
            body = state.push("tbody_open", "tbody", 1)
            body.mapStart = startLine + 2
        }

        val row = state.push("tr_open", "tr", 1)
        row.mapStart = nextLine
        row.mapEnd = nextLine + 1
        repeat(columnCount) { index ->
            val cellToken = state.push("td_open", "td", 1)
            if (alignments[index].isNotEmpty()) cellToken.attrs["style"] = "text-align:${alignments[index]}"
            val inline = state.push("inline", "", 0)
            inline.content = cells.getOrNull(index)?.trim().orEmpty()
            inline.children = mutableListOf()
            state.push("td_close", "td", -1)
        }
        state.push("tr_close", "tr", -1)
        nextLine++
    }

    body?.let {
        state.push("tbody_close", "tbody", -1)
        it.mapEnd = nextLine
    }
    state.push("table_close", "table", -1)
    table.mapEnd = nextLine
    state.parentType = oldParentType
    state.line = nextLine
    return true
}

private val HTML_BLOCK_NAMES = listOf(
    "address", "article", "aside", "base", "basefont", "blockquote", "body", "caption", "center", "col",
    "colgroup", "dd", "details", "dialog", "dir", "div", "dl", "dt", "fieldset", "figcaption", "figure",
    "footer", "form", "frame", "frameset", "h1", "h2", "h3", "h4", "h5", "h6", "head", "header", "hr",
    "html", "iframe", "legend", "li", "link", "main", "menu", "menuitem", "nav", "noframes", "ol",
    "optgroup", "option", "p", "param", "search", "section", "summary", "table", "tbody", "td", "tfoot",
    "th", "thead", "title", "tr", "track", "ul",
)
private const val HTML_ATTR_NAME = "[a-zA-Z_:][a-zA-Z0-9:._-]*"
private const val HTML_UNQUOTED = """[^"'=<>`\x00-\x20]+"""
private const val HTML_ATTRIBUTE = """(?:\s+$HTML_ATTR_NAME(?:\s*=\s*(?:$HTML_UNQUOTED|'[^']*'|"[^"]*"))?)"""
private const val HTML_OPEN_TAG = """<[A-Za-z][A-Za-z0-9\-]*$HTML_ATTRIBUTE*\s*/?>"""
private const val HTML_CLOSE_TAG = """</[A-Za-z][A-Za-z0-9\-]*\s*>"""
private const val HTML_OPEN_CLOSE_TAG = """(?:$HTML_OPEN_TAG|$HTML_CLOSE_TAG)"""

private data class HtmlBlockSequence(val start: Regex, val end: Regex, val terminatesParagraph: Boolean)

private val HTML_BLOCK_SEQUENCES = listOf(
    HtmlBlockSequence(
        Regex("""^<(script|pre|style|textarea)(?=(\s|>|$))""", RegexOption.IGNORE_CASE),
        Regex("""<\/(script|pre|style|textarea)>""", RegexOption.IGNORE_CASE),
        true,
    ),
    HtmlBlockSequence(Regex("""^<!--"""), Regex("""-->"""), true),
    HtmlBlockSequence(Regex("""^<\?"""), Regex("""\?>"""), true),
    HtmlBlockSequence(Regex("""^<![A-Z]"""), Regex(""">"""), true),
    HtmlBlockSequence(Regex("""^<!\[CDATA\["""), Regex("""\]\]>"""), true),
    HtmlBlockSequence(
        Regex("""^</?(${HTML_BLOCK_NAMES.joinToString("|")})(?=(\s|/?>|$))""", RegexOption.IGNORE_CASE),
        Regex("""^$"""),
        true,
    ),
    HtmlBlockSequence(Regex("""^$HTML_OPEN_CLOSE_TAG\s*$"""), Regex("""^$"""), false),
)

internal fun parseHtmlBlock(state: MarkdownBlockState, startLine: Int, endLine: Int, silent: Boolean): Boolean {
    if (state.sCount[startLine] - state.blkIndent >= 4) return false
    if (!state.parser.options.html) return false
    val lineStart = state.bMarks[startLine] + state.tShift[startLine]
    if (lineStart >= state.eMarks[startLine]) return false
    var lineText = state.src.substring(lineStart, state.eMarks[startLine])
    if (!lineText.startsWith('<')) return false
    if (DETAILS_START.containsMatchIn(lineText)) {
        if (silent) return true
        var nextLine = startLine + 1
        if (!DETAILS_END.containsMatchIn(lineText)) {
            while (nextLine < endLine) {
                val pos = state.bMarks[nextLine] + state.tShift[nextLine]
                val line = state.src.substring(pos, state.eMarks[nextLine])
                nextLine++
                if (DETAILS_END.containsMatchIn(line)) break
            }
        }
        state.line = nextLine
        state.push("html_block", "", 0).apply {
            mapStart = startLine
            mapEnd = nextLine
            content = state.getLines(startLine, nextLine, state.blkIndent, true)
        }
        return true
    }
    val sequence = HTML_BLOCK_SEQUENCES.firstOrNull { it.start.containsMatchIn(lineText) } ?: return false
    if (silent) return sequence.terminatesParagraph

    var nextLine = startLine + 1
    if (!sequence.end.containsMatchIn(lineText)) {
        while (nextLine < endLine) {
            if (state.sCount[nextLine] < state.blkIndent) break
            val pos = state.bMarks[nextLine] + state.tShift[nextLine]
            val max = state.eMarks[nextLine]
            lineText = state.src.substring(pos, max)
            if (sequence.end.containsMatchIn(lineText)) {
                if (lineText.isNotEmpty()) nextLine++
                break
            }
            nextLine++
        }
    }

    state.line = nextLine
    val token = state.push("html_block", "", 0)
    token.mapStart = startLine
    token.mapEnd = nextLine
    token.content = state.getLines(startLine, nextLine, state.blkIndent, true)
    return true
}

private val DETAILS_START = Regex("""^\s*<details(?=\s|>|$)""", RegexOption.IGNORE_CASE)
private val DETAILS_END = Regex("""</details\s*>""", RegexOption.IGNORE_CASE)
