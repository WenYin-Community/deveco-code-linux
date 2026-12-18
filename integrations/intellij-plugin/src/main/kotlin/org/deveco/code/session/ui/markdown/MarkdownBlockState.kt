package org.deveco.code.session.ui.markdown

internal class MarkdownBlockState(val src: String, val parser: MarkdownBlockParser) {
    val bMarks: IntArray
    val eMarks: IntArray
    val tShift: IntArray
    val sCount: IntArray
    val bsCount: IntArray
    val tokens: MutableList<MarkdownToken> = mutableListOf()
    val references: MutableMap<String, MarkdownReference> = mutableMapOf()

    var blkIndent: Int = 0
    var line: Int = 0
    var lineMax: Int = 0
    var tight: Boolean = false
    var listIndent: Int = -1
    var ddIndent: Int = -1
    var parentType: String = "root"
    var level: Int = 0

    init {
        val marks = markLines(src)
        bMarks = marks.bMarks
        eMarks = marks.eMarks
        tShift = marks.tShift
        sCount = marks.sCount
        bsCount = marks.bsCount
        lineMax = bMarks.size - 1
    }

    fun push(type: String, tag: String, nesting: Int): MarkdownToken {
        val token = MarkdownToken(type, tag, nesting)
        token.block = true
        if (nesting < 0) level--
        token.level = level
        if (nesting > 0) level++
        tokens.add(token)
        return token
    }

    fun isEmpty(line: Int): Boolean = bMarks[line] + tShift[line] >= eMarks[line]

    fun skipEmptyLines(from: Int): Int {
        var current = from
        while (current < lineMax && isEmpty(current)) current++
        return current
    }

    fun skipSpaces(pos: Int): Int {
        var current = pos
        while (current < src.length && isMarkdownSpace(src[current])) current++
        return current
    }

    fun skipSpacesBack(pos: Int, min: Int): Int {
        if (pos <= min) return pos
        var current = pos
        while (current > min) {
            if (!isMarkdownSpace(src[--current])) return current + 1
        }
        return current
    }

    fun skipChars(pos: Int, code: Char): Int {
        var current = pos
        while (current < src.length && src[current] == code) current++
        return current
    }

    fun skipCharsBack(pos: Int, code: Char, min: Int): Int {
        if (pos <= min) return pos
        var current = pos
        while (current > min) {
            if (code != src[--current]) return current + 1
        }
        return current
    }

    fun getLines(begin: Int, end: Int, indent: Int, keepLastLineFeed: Boolean): String {
        if (begin >= end) return ""
        val output = StringBuilder()
        for (line in begin until end) {
            val lineStart = bMarks[line]
            var first = lineStart
            val last = if (line + 1 < end || keepLastLineFeed) eMarks[line] + 1 else eMarks[line]
            var lineIndent = 0

            while (first < src.length && first < last && lineIndent < indent) {
                val ch = src[first]
                when {
                    ch == '\t' -> lineIndent += 4 - (lineIndent + bsCount[line]) % 4
                    isMarkdownSpace(ch) -> lineIndent++
                    first - lineStart < tShift[line] -> lineIndent++
                    else -> break
                }
                first++
            }

            if (lineIndent > indent) {
                repeat(lineIndent - indent) { output.append(' ') }
            }
            output.append(src, first, last.coerceAtMost(src.length))
        }
        return output.toString()
    }

    fun rulesFor(context: String): List<MarkdownBlockRule> = parser.rulesFor(context)
}

internal fun isMarkdownSpace(ch: Char): Boolean = ch == ' ' || ch == '\t'

private data class LineMarks(
    val bMarks: IntArray,
    val eMarks: IntArray,
    val tShift: IntArray,
    val sCount: IntArray,
    val bsCount: IntArray,
)

private fun markLines(src: String): LineMarks {
    val bMarks = mutableListOf<Int>()
    val eMarks = mutableListOf<Int>()
    val tShift = mutableListOf<Int>()
    val sCount = mutableListOf<Int>()
    val bsCount = mutableListOf<Int>()

    var start = 0
    var indent = 0
    var offset = 0
    var indentFound = false
    var pos = 0

    while (pos < src.length) {
        val ch = src[pos]
        if (!indentFound) {
            if (isMarkdownSpace(ch)) {
                indent++
                offset = if (ch == '\t') offset + 4 - offset % 4 else offset + 1
                pos++
                continue
            }
            indentFound = true
        }

        if (ch == '\n' || pos == src.length - 1) {
            if (ch != '\n') pos++
            bMarks.add(start)
            eMarks.add(pos)
            tShift.add(indent)
            sCount.add(offset)
            bsCount.add(0)
            indentFound = false
            indent = 0
            offset = 0
            start = pos + 1
        }
        pos++
    }

    bMarks.add(src.length)
    eMarks.add(src.length)
    tShift.add(0)
    sCount.add(0)
    bsCount.add(0)

    return LineMarks(
        bMarks.toIntArray(),
        eMarks.toIntArray(),
        tShift.toIntArray(),
        sCount.toIntArray(),
        bsCount.toIntArray(),
    )
}
