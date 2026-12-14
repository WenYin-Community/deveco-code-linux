package org.deveco.code.session.ui.markdown

internal data class MarkdownAbbreviationSource(val markdown: String, val definitions: Map<String, String>)

internal object MarkdownAbbreviation {
    private val DEFINITION = Regex("""^ {0,3}\*\[([^\]\n]+)]:[ \t]*(\S.*)$""")
    private val FENCE = Regex("""^ {0,3}(`{3,}|~{3,}).*$""")

    fun extract(source: String): MarkdownAbbreviationSource {
        val lines = source.split('\n')
        val output = lines.toMutableList()
        val definitions = linkedMapOf<String, String>()
        var fence: Char? = null
        var fenceLength = 0

        lines.forEachIndexed { index, line ->
            val fenceMatch = if (fence == null) FENCE.matchEntire(line) else null
            if (fenceMatch != null) {
                val marker = fenceMatch.groupValues[1]
                fence = marker.first()
                fenceLength = marker.length
                return@forEachIndexed
            }
            val currentFence = fence
            if (currentFence != null) {
                val marker = line.trimStart()
                if (marker.length >= fenceLength && marker.all { it == currentFence }) {
                    fence = null
                    fenceLength = 0
                }
                return@forEachIndexed
            }

            val match = DEFINITION.matchEntire(line) ?: return@forEachIndexed
            val label = match.groupValues[1].replace(Regex("""\\(.)"""), "$1")
            val title = match.groupValues[2].trim()
            if (label.isNotEmpty() && title.isNotEmpty()) {
                definitions.putIfAbsent(label, title)
                output[index] = ""
            }
        }

        return MarkdownAbbreviationSource(output.joinToString("\n"), definitions)
    }

    fun replace(tokens: List<MarkdownToken>, definitions: Map<String, String>) {
        if (definitions.isEmpty()) return
        val labels = definitions.keys.sortedByDescending { it.length }
        tokens.forEach { token ->
            if (token.type != "inline") return@forEach
            val children = token.children ?: return@forEach
            for (index in children.indices.reversed()) {
                val child = children[index]
                if (child.type != "text" || child.content.isEmpty()) continue
                val replacement = replaceText(child, labels, definitions) ?: continue
                children.removeAt(index)
                children.addAll(index, replacement)
            }
        }
    }

    private fun replaceText(
        token: MarkdownToken,
        labels: List<String>,
        definitions: Map<String, String>,
    ): List<MarkdownToken>? {
        val text = token.content
        val nodes = mutableListOf<MarkdownToken>()
        var last = 0
        var index = 0
        while (index < text.length) {
            val label = labels.firstOrNull { candidate ->
                text.startsWith(candidate, index) &&
                    isBoundary(text.getOrNull(index - 1)) &&
                    isBoundary(text.getOrNull(index + candidate.length))
            }
            if (label == null) {
                index++
                continue
            }
            if (index > last) nodes.add(textToken(token, text.substring(last, index)))
            nodes.add(
                MarkdownToken("abbr_open", "abbr", 1).apply {
                    level = token.level
                    attrs["title"] = definitions[label].orEmpty()
                },
            )
            nodes.add(textToken(token, label))
            nodes.add(
                MarkdownToken("abbr_close", "abbr", -1).apply {
                    level = token.level
                },
            )
            index += label.length
            last = index
        }
        if (nodes.isEmpty()) return null
        if (last < text.length) nodes.add(textToken(token, text.substring(last)))
        return nodes
    }

    private fun textToken(source: MarkdownToken, content: String): MarkdownToken = MarkdownToken("text", "", 0).apply {
        level = source.level
        this.content = content
    }

    private fun isBoundary(ch: Char?): Boolean = ch == null ||
        isMarkdownWhitespace(ch.code) ||
        isUnicodePunctuation(ch.code) ||
        ch in " \r\n$+<=>^`|~"
}
