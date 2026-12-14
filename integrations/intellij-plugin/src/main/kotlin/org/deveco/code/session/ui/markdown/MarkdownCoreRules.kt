package org.deveco.code.session.ui.markdown

internal fun runMarkdownCoreRules(
    tokens: MutableList<MarkdownToken>,
    options: MarkdownOptions,
    abbreviations: Map<String, String> = emptyMap(),
) {
    if (options.linkify) linkifyTextTokens(tokens)
    MarkdownAbbreviation.replace(tokens, abbreviations)
    replaceEmojiShortcodes(tokens)
    applyTypographer(tokens, options)
    joinTextTokens(tokens)
}

internal fun joinTextTokens(tokens: MutableList<MarkdownToken>) {
    var current = 0
    while (current < tokens.size) {
        val token = tokens[current]
        if (token.type != "inline") {
            current++
            continue
        }
        val children = token.children ?: continue
        children.forEach { if (it.type == "text_special") it.type = "text" }
        var last = 0
        var index = 0
        while (index < children.size) {
            val child = children[index]
            if (child.type == "text" && index + 1 < children.size && children[index + 1].type == "text") {
                children[index + 1].content = child.content + children[index + 1].content
            } else {
                if (index != last) children[last] = child
                last++
            }
            index++
        }
        while (children.size > last) children.removeAt(children.lastIndex)
        current++
    }
}

private val SCOPED_ABBR_TEST = Regex("""\((c|tm|r)\)""", RegexOption.IGNORE_CASE)
private val SCOPED_ABBR = Regex("""\((c|tm|r)\)""", RegexOption.IGNORE_CASE)
private val RARE_TEST = Regex("""\+-|\.\.|\?\?\?\?|!!!!|,,|--""")

private fun applyTypographer(tokens: List<MarkdownToken>, options: MarkdownOptions) {
    if (!options.typographer) return
    tokens.forEach { token ->
        if (token.type != "inline") return@forEach
        val children = token.children ?: return@forEach
        if (SCOPED_ABBR_TEST.containsMatchIn(token.content)) replaceScopedAbbreviations(children)
        if (RARE_TEST.containsMatchIn(token.content)) replaceRare(children)
        if (children.any { it.type == "text" && (it.content.contains('\'') || it.content.contains('"')) }) {
            applySmartQuotes(children, options)
        }
    }
}

private fun replaceScopedAbbreviations(tokens: List<MarkdownToken>) {
    var insideAutolink = 0
    for (index in tokens.indices.reversed()) {
        val token = tokens[index]
        if (token.type == "text" && insideAutolink == 0) {
            token.content = SCOPED_ABBR.replace(token.content) { match ->
                when (match.groupValues[1].lowercase()) {
                    "c" -> "\u00A9"
                    "r" -> "\u00AE"
                    else -> "\u2122"
                }
            }
        }
        if (token.type == "link_open" && token.info == "auto") insideAutolink--
        if (token.type == "link_close" && token.info == "auto") insideAutolink++
    }
}

private fun replaceRare(tokens: List<MarkdownToken>) {
    var insideAutolink = 0
    for (index in tokens.indices.reversed()) {
        val token = tokens[index]
        if (token.type == "text" && insideAutolink == 0 && RARE_TEST.containsMatchIn(token.content)) {
            token.content = token.content
                .replace("+-", "\u00B1")
                .replace(Regex("""\.{2,}"""), "\u2026")
                .replace(Regex("""([?!])\u2026"""), "$1..")
                .replace(Regex("""([?!]){4,}"""), "$1$1$1")
                .replace(Regex(""",{2,}"""), ",")
                .replace(Regex("""(^|[^-])---(?=[^-]|$)""", setOf(RegexOption.MULTILINE)), "$1\u2014")
                .replace(Regex("""(^|\s)--(?=\s|$)""", setOf(RegexOption.MULTILINE)), "$1\u2013")
                .replace(Regex("""(^|[^-\s])--(?=[^-\s]|$)""", setOf(RegexOption.MULTILINE)), "$1\u2013")
        }
        if (token.type == "link_open" && token.info == "auto") insideAutolink--
        if (token.type == "link_close" && token.info == "auto") insideAutolink++
    }
}

private data class QuoteItem(val token: Int, val pos: Int, val single: Boolean, val level: Int)

private fun applySmartQuotes(tokens: List<MarkdownToken>, options: MarkdownOptions) {
    val stack = mutableListOf<QuoteItem>()

    for (index in tokens.indices) {
        val token = tokens[index]
        val currentLevel = token.level
        var stackIndex = stack.lastIndex
        while (stackIndex >= 0 && stack[stackIndex].level > currentLevel) stackIndex--
        while (stack.size > stackIndex + 1) stack.removeAt(stack.lastIndex)
        if (token.type != "text") continue

        var text = token.content
        var pos = 0
        var max = text.length

        quoteLoop@ while (pos < max) {
            val quotePos = text.indexOfFirstFrom(pos) { it == '\'' || it == '"' }
            if (quotePos < 0) break
            var canOpen = true
            var canClose = true
            pos = quotePos + 1
            val isSingle = text[quotePos] == '\''

            var lastChar = 0x20
            if (quotePos > 0) {
                lastChar = text[quotePos - 1].code
            } else {
                var previous = index - 1
                while (previous >= 0) {
                    val previousToken = tokens[previous]
                    if (previousToken.type == "softbreak" || previousToken.type == "hardbreak") break
                    if (previousToken.content.isNotEmpty()) {
                        lastChar = previousToken.content.last().code
                        break
                    }
                    previous--
                }
            }

            var nextChar = 0x20
            if (pos < max) {
                nextChar = text[pos].code
            } else {
                var next = index + 1
                while (next < tokens.size) {
                    val nextToken = tokens[next]
                    if (nextToken.type == "softbreak" || nextToken.type == "hardbreak") break
                    if (nextToken.content.isNotEmpty()) {
                        nextChar = nextToken.content.first().code
                        break
                    }
                    next++
                }
            }

            val lastPunctuation = isMdAsciiPunctuation(lastChar.toChar()) || isUnicodePunctuation(lastChar)
            val nextPunctuation = isMdAsciiPunctuation(nextChar.toChar()) || isUnicodePunctuation(nextChar)
            val lastWhitespace = isMarkdownWhitespace(lastChar)
            val nextWhitespace = isMarkdownWhitespace(nextChar)

            if (nextWhitespace) {
                canOpen = false
            } else if (nextPunctuation && !(lastWhitespace || lastPunctuation)) {
                canOpen = false
            }

            if (lastWhitespace) {
                canClose = false
            } else if (lastPunctuation && !(nextWhitespace || nextPunctuation)) {
                canClose = false
            }

            if (nextChar == '"'.code && isSingle.not()) {
                if (lastChar in '0'.code..'9'.code) {
                    canOpen = false
                    canClose = false
                }
            }

            if (canOpen && canClose) {
                canOpen = lastPunctuation
                canClose = nextPunctuation
            }

            if (!canOpen && !canClose) {
                if (isSingle) token.content = replaceAt(token.content, quotePos, '\u2019')
                continue
            }

            if (canClose) {
                var openIndex = stack.lastIndex
                while (openIndex >= 0) {
                    val item = stack[openIndex]
                    if (item.level < currentLevel) break
                    if (item.single == isSingle && item.level == currentLevel) {
                        val openQuoteIndex = if (isSingle) 2 else 0
                        val closeQuoteIndex = if (isSingle) 3 else 1
                        val openQuote = options.quotes.substring(openQuoteIndex, openQuoteIndex + 1)
                        val closeQuote = options.quotes.substring(closeQuoteIndex, closeQuoteIndex + 1)

                        token.content = replaceAt(token.content, quotePos, closeQuote)
                        tokens[item.token].let {
                            it.content = replaceAt(it.content, item.pos, openQuote)
                        }

                        pos += closeQuote.length - 1
                        if (item.token == index) pos += openQuote.length - 1
                        text = token.content
                        max = text.length
                        while (stack.size > openIndex) stack.removeAt(stack.lastIndex)
                        continue@quoteLoop
                    }
                    openIndex--
                }
            }

            if (canOpen) {
                stack.add(QuoteItem(index, quotePos, isSingle, currentLevel))
            } else if (canClose && isSingle) {
                token.content = replaceAt(token.content, quotePos, '\u2019')
            }
        }
    }
}

private inline fun String.indexOfFirstFrom(start: Int, predicate: (Char) -> Boolean): Int {
    for (index in start until length) {
        if (predicate(this[index])) return index
    }
    return -1
}

private fun replaceAt(value: String, index: Int, replacement: Char): String =
    value.substring(0, index) + replacement + value.substring(index + 1)

private fun replaceAt(value: String, index: Int, replacement: String): String =
    value.substring(0, index) + replacement + value.substring(index + 1)
