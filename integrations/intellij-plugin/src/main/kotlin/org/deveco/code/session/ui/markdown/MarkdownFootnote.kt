package org.deveco.code.session.ui.markdown

internal data class MarkdownFootnoteDefinition(val label: String, val content: String)

internal data class MarkdownFootnoteSource(
    val markdown: String,
    val definitions: LinkedHashMap<String, MarkdownFootnoteDefinition>,
)

internal data class MarkdownFootnoteReference(val label: String, val number: Int, val content: String?)

internal object MarkdownFootnote {
    private val DEFINITION = Regex("""^ {0,3}\[\^([^\]\n]+)]:[ \t]*(.*)$""")
    private val FENCE = Regex("""^ {0,3}(`{3,}|~{3,}).*$""")

    fun extract(source: String): MarkdownFootnoteSource {
        val lines = source.split('\n')
        val output = lines.toMutableList()
        val definitions = linkedMapOf<String, MarkdownFootnoteDefinition>()
        var fence: Char? = null
        var fenceLength = 0
        var index = 0

        while (index < lines.size) {
            val line = lines[index]
            val fenceMatch = if (fence == null) FENCE.matchEntire(line) else null
            if (fenceMatch != null) {
                val marker = fenceMatch.groupValues[1]
                fence = marker.first()
                fenceLength = marker.length
                index++
                continue
            }
            if (fence != null) {
                val marker = line.trimStart()
                if (marker.length >= fenceLength && marker.all { it == fence }) {
                    fence = null
                    fenceLength = 0
                }
                index++
                continue
            }

            val match = DEFINITION.matchEntire(line)
            if (match == null) {
                index++
                continue
            }

            val label = match.groupValues[1].trim()
            if (label.isEmpty() || label.contains(' ')) {
                index++
                continue
            }

            val content = StringBuilder(match.groupValues[2])
            var next = index + 1
            var pendingBlank = false
            while (next < lines.size) {
                val continuation = lines[next]
                if (continuation.isBlank()) {
                    pendingBlank = true
                    next++
                    continue
                }
                val stripped = when {
                    continuation.startsWith('\t') -> continuation.substring(1)
                    continuation.startsWith("    ") -> continuation.substring(4)
                    else -> break
                }
                if (pendingBlank && content.isNotEmpty()) content.append('\n')
                if (content.isNotEmpty()) content.append('\n')
                content.append(stripped)
                pendingBlank = false
                next++
            }

            definitions.putIfAbsent(
                normalizeReference(label),
                MarkdownFootnoteDefinition(label, content.toString().trim('\n')),
            )
            for (lineIndex in index until next) output[lineIndex] = ""
            index = next
        }

        return MarkdownFootnoteSource(output.joinToString("\n"), definitions)
    }

    fun numberReferences(
        tokens: List<MarkdownToken>,
        definitions: Map<String, MarkdownFootnoteDefinition>,
    ): LinkedHashMap<String, MarkdownFootnoteReference> {
        val references = linkedMapOf<String, MarkdownFootnoteReference>()
        val counts = mutableMapOf<String, Int>()
        tokens.forEach { token ->
            if (token.type != "inline") return@forEach
            token.children.orEmpty().forEach { child ->
                if (child.type != "footnote_ref") return@forEach
                val label = child.attrs["label"].orEmpty()
                val key = normalizeReference(label)
                val reference = references.getOrPut(key) {
                    MarkdownFootnoteReference(
                        label,
                        references.size + 1,
                        definitions[key]?.content ?: child.meta["footnoteContent"] as? String,
                    )
                }
                val subId = counts.getOrDefault(key, 0)
                counts[key] = subId + 1
                child.meta["footnoteNumber"] = reference.number
                child.meta["footnoteSubId"] = subId
            }
        }
        return references
    }
}
