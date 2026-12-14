package org.deveco.code.session.ui.markdown

import java.util.Base64
import java.util.zip.GZIPInputStream

internal fun replaceEmojiShortcodes(tokens: List<MarkdownToken>) {
    tokens.forEach { token ->
        if (token.type != "inline") return@forEach
        val children = token.children ?: return@forEach
        var autolinkLevel = 0
        for (index in children.indices.reversed()) {
            val child = children[index]
            if ((child.type == "link_open" || child.type == "link_close") && child.info == "auto") {
                autolinkLevel -= child.nesting
            }
            if (child.type != "text" || autolinkLevel != 0) continue
            val replacement = MarkdownEmoji.replace(child.content, child.level) ?: continue
            children.removeAt(index)
            children.addAll(index, replacement)
        }
    }
}

internal object MarkdownEmoji {
    val shortcodeCount: Int
        get() = SHORTCODES.size

    fun replace(text: String, level: Int): MutableList<MarkdownToken>? {
        val matches = EMOJI_PATTERN.findAll(text).toList()
        if (matches.isEmpty()) return null

        val nodes = mutableListOf<MarkdownToken>()
        var lastPosition = 0
        var replaced = false
        matches.forEach { match ->
            val alias = match.value
            val shortcutName = SHORTCUTS[alias]
            if (shortcutName != null && !hasShortcutBoundary(text, match.range)) return@forEach
            val name = shortcutName ?: alias.substring(1, alias.length - 1)
            val emoji = SHORTCODES[name] ?: return@forEach
            if (match.range.first > lastPosition) {
                nodes.add(textToken(text.substring(lastPosition, match.range.first), level))
            }
            nodes.add(
                MarkdownToken("emoji", "", 0).apply {
                    this.level = level
                    markup = name
                    content = emoji
                },
            )
            lastPosition = match.range.last + 1
            replaced = true
        }
        if (!replaced) return null
        if (lastPosition < text.length) nodes.add(textToken(text.substring(lastPosition), level))
        return nodes
    }

    private fun textToken(content: String, level: Int): MarkdownToken = MarkdownToken("text", "", 0).apply {
        this.level = level
        this.content = content
    }

    private fun hasShortcutBoundary(text: String, range: IntRange): Boolean {
        val before = text.getOrNull(range.first - 1)
        val after = text.getOrNull(range.last + 1)
        return (before == null || isEmojiBoundary(before)) && (after == null || isEmojiBoundary(after))
    }

    private fun isEmojiBoundary(ch: Char): Boolean =
        ch.isISOControl() || isMarkdownWhitespace(ch.code) || isUnicodePunctuation(ch.code)

    private val EMOJI_PATTERN: Regex by lazy {
        (SHORTCODES.keys.map { ":$it:" } + SHORTCUTS.keys)
            .sorted()
            .asReversed()
            .joinToString("|") { Regex.escape(it) }
            .toRegex()
    }

    private val SHORTCUTS: Map<String, String> = mapOf(
        "angry" to listOf(">:(", ">:-("),
        "blush" to listOf(":\")", ":-\")"),
        "broken_heart" to listOf("</3", "<\\3"),
        "confused" to listOf(":/", ":-/"),
        "cry" to listOf(":'(", ":'-(", ":,(", ":,-("),
        "frowning" to listOf(":(", ":-("),
        "heart" to listOf("<3"),
        "imp" to listOf("]:(", "]:-("),
        "innocent" to listOf("o:)", "O:)", "o:-)", "O:-)", "0:)", "0:-)"),
        "joy" to listOf(":')", ":'-)", ":,)", ":,-)", ":'D", ":'-D", ":,D", ":,-D"),
        "kissing" to listOf(":*", ":-*"),
        "laughing" to listOf("x-)", "X-)"),
        "neutral_face" to listOf(":|", ":-|"),
        "open_mouth" to listOf(":o", ":-o", ":O", ":-O"),
        "rage" to listOf(":@", ":-@"),
        "smile" to listOf(":D", ":-D"),
        "smiley" to listOf(":)", ":-)"),
        "smiling_imp" to listOf("]:)", "]:-)"),
        "sob" to listOf(":,'(", ":,'-(", ";(", ";-("),
        "stuck_out_tongue" to listOf(":P", ":-P"),
        "sunglasses" to listOf("8-)", "B-)"),
        "sweat" to listOf(",:(", ",:-("),
        "sweat_smile" to listOf(",:)", ",:-)"),
        "unamused" to listOf(":s", ":-S", ":z", ":-Z", ":$", ":-$"),
        "wink" to listOf(";)", ";-)"),
    ).flatMap { (name, aliases) -> aliases.map { it to name } }.toMap()

    private val SHORTCODES: Map<String, String> by lazy {
        GZIPInputStream(Base64.getMimeDecoder().decode(COMPRESSED_SHORTCODES).inputStream())
            .bufferedReader(Charsets.UTF_8)
            .useLines { lines ->
                lines.associate { line ->
                    val separator = line.indexOf('=')
                    line.substring(0, separator) to line.substring(separator + 1)
                }
            }
    }

    private val COMPRESSED_SHORTCODES = """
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
    """.trimIndent().replace("\n", "")
}
