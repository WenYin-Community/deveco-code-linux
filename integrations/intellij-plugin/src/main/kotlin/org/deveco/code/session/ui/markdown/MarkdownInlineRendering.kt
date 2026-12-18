@file:OptIn(
    androidx.compose.foundation.ExperimentalFoundationApi::class,
    org.jetbrains.jewel.foundation.ExperimentalJewelApi::class,
)

package org.deveco.code.session.ui.markdown

import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.sp
import org.deveco.code.session.model.sessionFindRunKeyForMarkdown
import org.deveco.code.session.ui.CHIP_ANNOTATION_TAG
import org.deveco.code.session.ui.CHIP_ICON_TAG
import org.deveco.code.session.ui.CHIP_KIND_CODE
import org.deveco.code.session.ui.CHIP_KIND_FILE
import org.deveco.code.session.ui.CHIP_KIND_LINK
import org.deveco.code.session.ui.CHIP_TARGET_TAG
import org.deveco.code.session.ui.LocalSessionFindItemId
import org.deveco.code.session.ui.LocalSessionFindState
import org.deveco.code.session.ui.drawFindHighlights
import org.deveco.code.session.ui.findHitReveal
import org.deveco.code.session.ui.findHitTap
import org.deveco.code.session.ui.drawInlineChips
import org.deveco.code.session.ui.localFileDisplayName
import org.deveco.code.session.ui.localFileTarget
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.component.Tooltip

internal data class MarkdownInlineText(
    val text: AnnotatedString,
    val inlineContent: Map<String, InlineTextContent>,
)

private const val CHIP_GAP_TEXT = " "
private const val CHIP_HUG_GAP_TEXT = "\u2009"
private const val CHIP_ICON_SLOT_TEXT = " "
private const val ABBREVIATION_TITLE_TAG = "deveco.markdown.abbreviation.title"

private val CHIP_GAP_STYLE = SpanStyle(letterSpacing = 4.sp)
private val CHIP_HUG_GAP_STYLE = SpanStyle(letterSpacing = 1.sp)
private val CHIP_ICON_SLOT_STYLE = SpanStyle(letterSpacing = 10.sp)

private const val LEFT_HUG_NEIGHBOURS = "([{\"'（《「『【、。，,；;：:！!？?…"
private const val RIGHT_HUG_NEIGHBOURS = ")]}\"'）》」』】、。，,；;：:！!？?…%"

private data class InlinePart(val text: AnnotatedString, val kind: String?)

private enum class ChipGap { NORMAL, HUG }

@Composable
internal fun MarkdownInlineContent(
    inlines: List<MarkdownInlineNode>,
    onUrlClick: ((String) -> Unit)?,
    chips: Boolean,
    findKey: String? = null,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalMarkdownTheme.current.textStyle,
    softWrap: Boolean = true,
) {
    val inline = buildMarkdownInline(inlines, onUrlClick, chips)
    val hasChips = chips && inline.text.getStringAnnotations(
        CHIP_ANNOTATION_TAG,
        0,
        inline.text.length,
    ).isNotEmpty()
    val hasAbbreviations = inline.text.getStringAnnotations(
        ABBREVIATION_TITLE_TAG,
        0,
        inline.text.length,
    ).isNotEmpty()
    val fontSize = style.fontSize
    val layoutState = remember { mutableStateOf<TextLayoutResult?>(null) }
    val fallbackKey = remember(inline.text) { sessionFindRunKeyForMarkdown(inline.text.text, 0) }
    val runKey = findKey ?: fallbackKey
    val findModifier = Modifier
        .drawFindHighlights(layoutState, LocalSessionFindState.current, LocalSessionFindItemId.current, runKey)
        .findHitTap(runKey, layoutState)
        .findHitReveal(runKey, layoutState)
    val chipStyle = if (hasChips) {
        val lineHeight = if (fontSize.value.isFinite() && fontSize.value > 0f) fontSize * 1.5f else 21.sp
        style.copy(lineHeight = lineHeight)
    } else {
        style
    }

    if (!hasChips && !hasAbbreviations) {
        Text(
            text = inline.text,
            modifier = modifier.then(findModifier),
            style = style,
            softWrap = softWrap,
            inlineContent = inline.inlineContent,
            onTextLayout = { layoutState.value = it },
        )
        return
    }

    var hoveredTooltip by remember { mutableStateOf<String?>(null) }
    val hoverModifier = Modifier.pointerInput(inlines, chips) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                // A tooltip appearing while the button is held would recompose
                // this selectable text and leave only the drag's anchor selected.
                if (event.changes.any { it.pressed }) {
                    hoveredTooltip = null
                    continue
                }
                if (event.type == PointerEventType.Exit) {
                    hoveredTooltip = null
                    continue
                }
                if (event.type != PointerEventType.Move) continue
                val layout = layoutState.value ?: continue
                val position = event.changes.firstOrNull()?.position ?: continue
                val lastIndex = (layout.layoutInput.text.length - 1).coerceAtLeast(0)
                val offset = layout.getOffsetForPosition(position).coerceIn(0, lastIndex)
                val text = layout.layoutInput.text
                hoveredTooltip = if (chips) {
                    text.getStringAnnotations(CHIP_TARGET_TAG, offset, offset + 1).firstOrNull()?.item
                } else {
                    null
                } ?: text.getStringAnnotations(ABBREVIATION_TITLE_TAG, offset, offset + 1).firstOrNull()?.item
            }
        }
    }

    Tooltip(
        tooltip = {
            // The popup renders in a separate layout root but inherits the
            // message SelectionRegistrar. Keep its text out of that registrar
            // so selection sorting never sees nodes from two hierarchies.
            DisableSelection {
                hoveredTooltip?.let { Text(it, fontSize = 11.sp) }
            }
        },
        enabled = hoveredTooltip != null,
    ) {
        Text(
            text = inline.text,
            modifier = modifier
                .then(if (hasChips) Modifier.drawInlineChips(layoutState) else Modifier)
                .then(findModifier)
                .then(hoverModifier),
            style = chipStyle,
            softWrap = softWrap,
            inlineContent = inline.inlineContent,
            onTextLayout = { layoutState.value = it },
        )
    }
}

@Composable
private fun buildMarkdownInline(
    inlines: List<MarkdownInlineNode>,
    onUrlClick: ((String) -> Unit)?,
    chips: Boolean,
): MarkdownInlineText {
    val inlineContent = mutableMapOf<String, InlineTextContent>()
    val text = renderSequence(inlines, chips, onUrlClick, inlineContent)
    return MarkdownInlineText(text, inlineContent)
}

@Composable
private fun renderSequence(
    nodes: List<MarkdownInlineNode>,
    chips: Boolean,
    onUrlClick: ((String) -> Unit)?,
    inlineContent: MutableMap<String, InlineTextContent>,
): AnnotatedString {
    if (nodes.isEmpty()) return AnnotatedString("")

    val parts = mutableListOf<InlinePart>()
    nodes.forEach { node ->
        parts.add(
            InlinePart(
                renderNode(node, chips, onUrlClick, inlineContent),
                if (chips) chipKind(node) else null,
            ),
        )
    }

    val trimmed = parts.map { it.text }.toMutableList()
    val gaps = arrayOfNulls<ChipGap>(parts.size)
    for (index in 0 until parts.lastIndex) {
        val leftChip = parts[index].kind != null
        val rightChip = parts[index + 1].kind != null
        if (!leftChip && !rightChip) continue

        if (rightChip) {
            when (val neighbour = trimmed[index].text.lastOrNull()) {
                null, '\n' -> Unit
                in LEFT_HUG_NEIGHBOURS -> gaps[index] = ChipGap.HUG
                ' ', '\t' -> {
                    trimmed[index] = trimmed[index].trimTrailingSpaces()
                    gaps[index] = ChipGap.NORMAL
                }
                else -> gaps[index] = ChipGap.NORMAL
            }
        }

        if (leftChip) {
            when (val neighbour = trimmed[index + 1].text.firstOrNull()) {
                null, '\n' -> Unit
                in RIGHT_HUG_NEIGHBOURS -> gaps[index] = ChipGap.HUG
                ' ', '\t' -> {
                    trimmed[index + 1] = trimmed[index + 1].trimLeadingSpaces()
                    gaps[index] = ChipGap.NORMAL
                }
                else -> gaps[index] = ChipGap.NORMAL
            }
        }
    }

    return buildAnnotatedString {
        trimmed.forEachIndexed { index, part ->
            append(part)
            if (index < trimmed.lastIndex) {
                when (gaps[index]) {
                    ChipGap.NORMAL -> {
                        pushStyle(CHIP_GAP_STYLE)
                        append(CHIP_GAP_TEXT)
                        pop()
                    }

                    ChipGap.HUG -> {
                        pushStyle(CHIP_HUG_GAP_STYLE)
                        append(CHIP_HUG_GAP_TEXT)
                        pop()
                    }

                    null -> Unit
                }
            }
        }
    }
}

@Composable
private fun renderNode(
    node: MarkdownInlineNode,
    chips: Boolean,
    onUrlClick: ((String) -> Unit)?,
    inlineContent: MutableMap<String, InlineTextContent>,
): AnnotatedString = when (node) {
    is MarkdownInlineNode.Text -> AnnotatedString(node.text)
    is MarkdownInlineNode.Code -> renderCode(node, chips, onUrlClick)
    is MarkdownInlineNode.Math -> renderMathInline(node, inlineContent)
    is MarkdownInlineNode.Emphasis -> styleInline(
        node.children,
        fontStyle = FontStyle.Italic,
        chips = chips,
        onUrlClick = onUrlClick,
        inlineContent = inlineContent,
    )
    is MarkdownInlineNode.Strong -> styleInline(
        node.children,
        fontWeight = FontWeight.SemiBold,
        chips = chips,
        onUrlClick = onUrlClick,
        inlineContent = inlineContent,
    )

    is MarkdownInlineNode.Strikethrough -> styleInline(
        node.children,
        textDecoration = TextDecoration.LineThrough,
        chips = chips,
        onUrlClick = onUrlClick,
        inlineContent = inlineContent,
    )

    is MarkdownInlineNode.Highlight -> styleInline(
        node.children,
        background = LocalMarkdownTheme.current.inlineCodeBg,
        chips = chips,
        onUrlClick = onUrlClick,
        inlineContent = inlineContent,
    )

    is MarkdownInlineNode.Subscript -> baselineInline(
        node.children,
        BaselineShift.Subscript,
        chips,
        onUrlClick,
        inlineContent,
    )

    is MarkdownInlineNode.Superscript -> baselineInline(
        node.children,
        BaselineShift.Superscript,
        chips,
        onUrlClick,
        inlineContent,
    )

    is MarkdownInlineNode.Inserted -> styleInline(
        node.children,
        textDecoration = TextDecoration.Underline,
        chips = chips,
        onUrlClick = onUrlClick,
        inlineContent = inlineContent,
    )

    is MarkdownInlineNode.Abbreviation -> renderAbbreviation(node, chips, onUrlClick, inlineContent)

    is MarkdownInlineNode.FootnoteRef -> buildAnnotatedString {
        pushStyle(
            SpanStyle(
                color = LocalMarkdownTheme.current.linkColor,
                fontSize = 10.sp,
                baselineShift = BaselineShift.Superscript,
            ),
        )
        append(node.number.toString())
        if (node.subId > 0) append(":${node.subId}")
        pop()
    }

    is MarkdownInlineNode.Link -> renderLink(node, chips, onUrlClick, inlineContent)
    is MarkdownInlineNode.Image -> buildImageFallback(node, onUrlClick, LocalMarkdownTheme.current)
    MarkdownInlineNode.SoftBreak -> AnnotatedString(" ")
    MarkdownInlineNode.HardBreak -> AnnotatedString("\n")
    is MarkdownInlineNode.Html -> AnnotatedString("")
}

@Composable
private fun renderAbbreviation(
    node: MarkdownInlineNode.Abbreviation,
    chips: Boolean,
    onUrlClick: ((String) -> Unit)?,
    inlineContent: MutableMap<String, InlineTextContent>,
): AnnotatedString {
    val children = renderSequence(node.children, chips, onUrlClick, inlineContent)
    return buildAnnotatedString {
        pushStringAnnotation(ABBREVIATION_TITLE_TAG, node.title)
        pushStyle(SpanStyle(textDecoration = TextDecoration.Underline))
        append(children)
        pop()
        pop()
    }
}

@Composable
private fun styleInline(
    children: List<MarkdownInlineNode>,
    fontStyle: FontStyle? = null,
    fontWeight: FontWeight? = null,
    textDecoration: TextDecoration? = null,
    background: androidx.compose.ui.graphics.Color? = null,
    chips: Boolean,
    onUrlClick: ((String) -> Unit)?,
    inlineContent: MutableMap<String, InlineTextContent>,
): AnnotatedString {
    val inner = renderSequence(children, chips, onUrlClick, inlineContent)
    return buildAnnotatedString {
        pushStyle(
            SpanStyle(
                fontStyle = fontStyle,
                fontWeight = fontWeight,
                textDecoration = textDecoration,
                background = background ?: androidx.compose.ui.graphics.Color.Unspecified,
            ),
        )
        append(inner)
        pop()
    }
}

@Composable
private fun baselineInline(
    children: List<MarkdownInlineNode>,
    baselineShift: BaselineShift,
    chips: Boolean,
    onUrlClick: ((String) -> Unit)?,
    inlineContent: MutableMap<String, InlineTextContent>,
): AnnotatedString {
    val inner = renderSequence(children, chips, onUrlClick, inlineContent)
    return buildAnnotatedString {
        pushStyle(SpanStyle(fontSize = 10.sp, baselineShift = baselineShift))
        append(inner)
        pop()
    }
}

@Composable
private fun renderCode(
    node: MarkdownInlineNode.Code,
    chips: Boolean,
    onUrlClick: ((String) -> Unit)?,
): AnnotatedString = buildInlineCode(node.content, chips, onUrlClick, LocalMarkdownTheme.current)

internal fun buildInlineCode(
    content: String,
    chips: Boolean,
    onUrlClick: ((String) -> Unit)?,
    theme: MarkdownTheme,
): AnnotatedString {
    val target = localFileTarget(content)
    return buildAnnotatedString {
        if (chips) {
            pushStringAnnotation(CHIP_ANNOTATION_TAG, if (target != null) CHIP_KIND_FILE else CHIP_KIND_CODE)
            if (target != null) {
                pushStringAnnotation(CHIP_TARGET_TAG, target)
                pushStringAnnotation(CHIP_ICON_TAG, target)
                pushStyle(CHIP_ICON_SLOT_STYLE)
                append(CHIP_ICON_SLOT_TEXT)
                pop()
                pop()
            }
        }

        val link = if (target != null && onUrlClick != null) {
            pushLink(
                LinkAnnotation.Clickable(
                    tag = target,
                    styles = TextLinkStyles(style = SpanStyle(color = theme.linkColor)),
                    linkInteractionListener = { onUrlClick(target) },
                ),
            )
        } else {
            -1
        }

        pushStyle(
            SpanStyle(
                fontFamily = theme.codeTextStyle.fontFamily ?: FontFamily.Monospace,
                color = theme.codeTextStyle.color,
                fontSize = theme.codeTextStyle.fontSize,
            ),
        )
        append(content)
        pop()
        if (link >= 0) pop(link)

        if (chips) pop()
    }
}

@Composable
private fun renderLink(
    node: MarkdownInlineNode.Link,
    chips: Boolean,
    onUrlClick: ((String) -> Unit)?,
    inlineContent: MutableMap<String, InlineTextContent>,
): AnnotatedString {
    val theme = LocalMarkdownTheme.current
    val target = localFileTarget(node.destination)
    val children = if (target != null) {
        AnnotatedString(localFileDisplayName(target))
    } else {
        renderSequence(node.children, false, onUrlClick, inlineContent)
    }

    return buildAnnotatedString {
        if (chips) {
            pushStringAnnotation(
                CHIP_ANNOTATION_TAG,
                if (target != null) CHIP_KIND_FILE else CHIP_KIND_LINK,
            )
            if (target != null) {
                pushStringAnnotation(CHIP_TARGET_TAG, target)
                pushStringAnnotation(CHIP_ICON_TAG, target)
                pushStyle(CHIP_ICON_SLOT_STYLE)
                append(CHIP_ICON_SLOT_TEXT)
                pop()
                pop()
            }
        }

        val clickTarget = target ?: node.destination
        val link = if (onUrlClick != null) {
            pushLink(
                LinkAnnotation.Clickable(
                    tag = clickTarget,
                    styles = TextLinkStyles(style = SpanStyle(color = theme.linkColor)),
                    linkInteractionListener = { onUrlClick(clickTarget) },
                ),
            )
        } else {
            -1
        }
        pushStyle(SpanStyle(color = theme.linkColor))
        append(children)
        pop()
        if (link >= 0) pop(link)
        if (chips) pop()
    }
}

internal fun buildImageFallback(
    node: MarkdownInlineNode.Image,
    onUrlClick: ((String) -> Unit)?,
    theme: MarkdownTheme,
): AnnotatedString {
    val label = plainText(node.alt).ifBlank { node.source }
    return buildAnnotatedString {
        val link = if (onUrlClick != null) {
            pushLink(
                LinkAnnotation.Clickable(
                    tag = node.source,
                    styles = TextLinkStyles(style = SpanStyle(color = theme.linkColor)),
                    linkInteractionListener = { onUrlClick(node.source) },
                ),
            )
        } else {
            -1
        }
        pushStyle(SpanStyle(color = if (link >= 0) theme.linkColor else theme.mutedColor))
        append(label)
        pop()
        if (link >= 0) pop(link)
    }
}

private fun chipKind(node: MarkdownInlineNode): String? = when (node) {
    is MarkdownInlineNode.Code -> if (localFileTarget(node.content) != null) CHIP_KIND_FILE else CHIP_KIND_CODE
    is MarkdownInlineNode.Link -> if (localFileTarget(node.destination) != null) CHIP_KIND_FILE else CHIP_KIND_LINK
    else -> null
}

private fun AnnotatedString.trimTrailingSpaces(): AnnotatedString {
    val keep = text.length - text.takeLastWhile { it == ' ' || it == '\t' }.length
    return if (keep == text.length) this else subSequence(0, keep)
}

private fun AnnotatedString.trimLeadingSpaces(): AnnotatedString {
    val drop = text.takeWhile { it == ' ' || it == '\t' }.length
    return if (drop == 0) this else subSequence(drop, text.length)
}
