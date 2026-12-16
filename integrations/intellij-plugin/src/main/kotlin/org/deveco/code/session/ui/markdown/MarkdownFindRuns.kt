package org.deveco.code.session.ui.markdown

import androidx.compose.runtime.staticCompositionLocalOf
import org.deveco.code.session.model.SessionFindRun
import org.deveco.code.session.model.sessionFindRunKeyForMarkdown
import java.util.IdentityHashMap

/**
 * Session-owned `<details>` expansion, shared by the scanner and the painter.
 * Without a value (file preview, extension panels) each block keeps its own
 * local fold.
 */
internal val LocalMarkdownDetailsExpansion = staticCompositionLocalOf<MutableMap<String, Boolean>?> { null }

/**
 * Gives every inline run the same find key the scanner assigns to its painted
 * run. The ordinal counts earlier runs with identical painted text, so two
 * identical paragraphs get distinct keys while an unrelated paragraph or an
 * unpaintable block cannot shift every later paragraph.
 */
internal class MarkdownRunOrdinals(
    blocks: List<MarkdownBlockNode>,
    private val detailsScope: String? = null,
    private val detailsExpanded: (String, Boolean) -> Boolean = { _, default -> default },
) {
    private val keys = IdentityHashMap<List<MarkdownInlineNode>, String>()
    private val detailKeys = IdentityHashMap<MarkdownBlockNode.Details, String>()
    private val seen = HashMap<String, Int>()
    private val collected = mutableListOf<SessionFindRun>()

    /** The runs the scanner must search, in painter order, with the same keys. */
    val runs: List<SessionFindRun> get() = collected

    init {
        collect(blocks)
    }

    fun keyOf(inlines: List<MarkdownInlineNode>): String =
        keys[inlines] ?: sessionFindRunKeyForMarkdown(plainText(inlines, display = true), 0)

    fun detailsKeyOf(block: MarkdownBlockNode.Details): String {
        detailKeys[block]?.let { return it }
        val scope = detailsScope?.let { "$it|" }.orEmpty()
        return "details:$scope" + sessionFindRunKeyForMarkdown(plainText(block.summary, display = true))
    }

    private fun collect(blocks: List<MarkdownBlockNode>, path: String = "") {
        blocks.forEachIndexed { index, block ->
            val blockPath = if (path.isEmpty()) index.toString() else "$path.$index"
            when (block) {
                is MarkdownBlockNode.Paragraph -> add(block.inlines)

                is MarkdownBlockNode.Heading -> add(block.inlines)

                is MarkdownBlockNode.BlockQuote -> collect(block.children, blockPath)

                is MarkdownBlockNode.BulletList -> block.items.forEachIndexed { itemIndex, item ->
                    collect(item.children, "$blockPath.i$itemIndex")
                }

                is MarkdownBlockNode.OrderedList -> block.items.forEachIndexed { itemIndex, item ->
                    collect(item.children, "$blockPath.i$itemIndex")
                }

                is MarkdownBlockNode.Table -> {
                    block.header.forEach(::add)
                    block.rows.forEach { row -> row.forEach(::add) }
                }

                is MarkdownBlockNode.DefinitionList -> block.items.forEach { item ->
                    add(item.term)
                    item.definitions.forEachIndexed { definitionIndex, definition ->
                        collect(definition, "$blockPath.d$definitionIndex")
                    }
                }

                is MarkdownBlockNode.Details -> {
                    val key = (detailsScope?.let { "$it|" } ?: "") + blockPath
                    detailKeys[block] = key
                    add(block.summary)
                    if (detailsExpanded(key, block.initiallyOpen)) collect(block.children, blockPath)
                }

                is MarkdownBlockNode.FootnoteSection ->
                    block.items.forEachIndexed { itemIndex, item ->
                        collect(item.children, "$blockPath.f$itemIndex")
                    }

                is MarkdownBlockNode.CodeBlock,
                is MarkdownBlockNode.MathBlock,
                is MarkdownBlockNode.HtmlBlock,
                MarkdownBlockNode.ThematicBreak,
                -> Unit
            }
        }
    }

    private fun add(inlines: List<MarkdownInlineNode>) {
        val text = plainText(inlines, display = true)
        val ordinal = seen[sessionFindRunKeyForMarkdown(text)] ?: 0
        seen[sessionFindRunKeyForMarkdown(text)] = ordinal + 1
        val key = sessionFindRunKeyForMarkdown(text, ordinal)
        keys[inlines] = key
        if (text.isNotBlank()) collected.add(SessionFindRun(key, text))
    }
}
