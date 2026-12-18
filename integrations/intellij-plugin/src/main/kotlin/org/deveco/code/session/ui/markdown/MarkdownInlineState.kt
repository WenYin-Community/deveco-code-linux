package org.deveco.code.session.ui.markdown

internal class MarkdownDelimiter(
    val marker: Char,
    var length: Int,
    val token: Int,
    var end: Int = -1,
    var open: Boolean,
    var close: Boolean,
)

internal data class DelimiterScan(val canOpen: Boolean, val canClose: Boolean, val length: Int)

internal class MarkdownInlineState(
    val src: String,
    val tokens: MutableList<MarkdownToken>,
    val references: Map<String, MarkdownReference>,
    val options: MarkdownOptions,
    val footnotes: Set<String> = emptySet(),
) {
    var pos: Int = 0
    var posMax: Int = src.length
    var level: Int = 0
    var pending: String = ""
    var pendingLevel: Int = 0
    var linkLevel: Int = 0
    var delimiters: MutableList<MarkdownDelimiter> = mutableListOf()
    val previousDelimiters: MutableList<MutableList<MarkdownDelimiter>> = mutableListOf()
    val tokenDelimiters: MutableList<MutableList<MarkdownDelimiter>?> = mutableListOf()
    val cache: MutableMap<Int, Int> = mutableMapOf()
    var skipToken: ((MarkdownInlineState) -> Unit)? = null
    var inlineFootnoteGroup: Int = 0
    var inlineFootnoteId: Int = 0

    fun pushPending() {
        if (pending.isEmpty()) return
        val token = MarkdownToken("text", "", 0)
        token.content = pending
        token.level = pendingLevel
        tokens.add(token)
        tokenDelimiters.add(null)
        pending = ""
    }

    fun push(type: String, tag: String, nesting: Int): MarkdownToken {
        pushPending()
        val token = MarkdownToken(type, tag, nesting)
        var delimiterList: MutableList<MarkdownDelimiter>? = null
        if (nesting < 0) {
            level--
            delimiters = previousDelimiters.removeLast()
        }
        token.level = level
        if (nesting > 0) {
            level++
            previousDelimiters.add(delimiters)
            delimiters = mutableListOf()
            delimiterList = delimiters
        }
        pendingLevel = level
        tokens.add(token)
        tokenDelimiters.add(delimiterList)
        return token
    }

    fun scanDelims(start: Int, canSplitWord: Boolean): DelimiterScan {
        val marker = src[start]
        val lastChar = when {
            start == 0 -> ' '
            else -> src[start - 1]
        }

        var scan = start
        while (scan < posMax && src[scan] == marker) scan++
        val count = scan - start
        val nextChar = if (scan < posMax) src[scan] else ' '

        val lastCode = lastChar.code
        val nextCode = nextChar.code
        val lastPunctuation = isMdAsciiPunctuation(lastChar) || isUnicodePunctuation(lastCode)
        val nextPunctuation = isMdAsciiPunctuation(nextChar) || isUnicodePunctuation(nextCode)
        val lastWhitespace = isMarkdownWhitespace(lastCode)
        val nextWhitespace = isMarkdownWhitespace(nextCode)

        val leftFlanking = !nextWhitespace && (!nextPunctuation || lastWhitespace || lastPunctuation)
        val rightFlanking = !lastWhitespace && (!lastPunctuation || nextWhitespace || nextPunctuation)
        val canOpen = leftFlanking && (canSplitWord || !rightFlanking || lastPunctuation)
        val canClose = rightFlanking && (canSplitWord || !leftFlanking || nextPunctuation)
        return DelimiterScan(canOpen, canClose, count)
    }
}
