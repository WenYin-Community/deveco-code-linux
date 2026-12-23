@file:OptIn(
    androidx.compose.foundation.ExperimentalFoundationApi::class,
    org.jetbrains.jewel.foundation.ExperimentalJewelApi::class,
)

package org.deveco.code.session.ui.markdown

import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.LinkInteractionListener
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
import org.deveco.code.session.ui.selection.LocalConversationSelection
import org.deveco.code.session.ui.selection.LocalSelectionDragActive
import org.deveco.code.session.ui.selection.selectionTextBlock
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.component.Tooltip

internal data class MarkdownInlineText(
    val text: AnnotatedString,
    val inlineContent: Map<String, InlineTextContent>,
    val mathOutcomes: Map<String, Boolean>,
)

private const val ABBREVIATION_TITLE_TAG = "deveco.markdown.abbreviation.title"

private val CHIP_GAP = AnnotatedString(" ", SpanStyle(letterSpacing = 4.sp))
private val CHIP_HUG_GAP = AnnotatedString("\u2009", SpanStyle(letterSpacing = 1.sp))
private val CHIP_ICON_SLOT_STYLE = SpanStyle(letterSpacing = 10.sp)

private data class InlinePart(val text: AnnotatedString, val kind: String?)

@Composable
internal fun MarkdownInlineContent(
    inlines: List<MarkdownInlineNode>,
    onUrlClick: ((String) -> Unit)?,
    chips: Boolean,
    findKey: String? = null,
    blockKey: String? = null,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalMarkdownTheme.current.textStyle,
    softWrap: Boolean = true,
) {
    val inline = buildMarkdownInline(inlines, onUrlClick, chips)
    val controller = LocalConversationSelection.current
    val dragActive = LocalSelectionDragActive.current
    LaunchedEffect(controller, inline.mathOutcomes) {
        if (controller != null) {
            inline.mathOutcomes.forEach { (content, failed) ->
                controller.updateInlineMathFailed(content, failed)
            }
        }
    }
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
            modifier = modifier.selectionTextBlock(blockKey, layoutState).then(findModifier),
            style = style,
            softWrap = softWrap,
            inlineContent = inline.inlineContent,
            onTextLayout = { layoutState.value = it },
        )
        return
    }

    var hoveredTooltip by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(dragActive) {
        if (dragActive) hoveredTooltip = null
    }
    val hoverModifier = Modifier.pointerInput(inlines, chips, dragActive) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                // A tooltip appearing while the button is held would recompose
                // this selectable text and leave only the drag's anchor selected.
                if (dragActive || event.changes.any { it.pressed }) {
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
            if (!dragActive) {
                DisableSelection {
                    hoveredTooltip?.let { Text(it, fontSize = 11.sp) }
                }
            }
        },
        enabled = hoveredTooltip != null && !dragActive,
    ) {
        Text(
            text = inline.text,
            modifier = modifier
                .then(if (hasChips) Modifier.drawInlineChips(layoutState) else Modifier)
                .selectionTextBlock(blockKey, layoutState)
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
internal fun buildMarkdownInline(
    inlines: List<MarkdownInlineNode>,
    onUrlClick: ((String) -> Unit)?,
    chips: Boolean,
): MarkdownInlineText {
    val inlineContent = mutableMapOf<String, InlineTextContent>()
    val mathOutcomes = mutableMapOf<String, Boolean>()
    val text = renderSequence(inlines, chips, onUrlClick, inlineContent, mathOutcomes)
    return MarkdownInlineText(text, inlineContent, mathOutcomes.toMap())
}

@Composable
private fun renderSequence(
    nodes: List<MarkdownInlineNode>,
    chips: Boolean,
    onUrlClick: ((String) -> Unit)?,
    inlineContent: MutableMap<String, InlineTextContent>,
    mathOutcomes: MutableMap<String, Boolean>,
): AnnotatedString {
    if (nodes.isEmpty()) return AnnotatedString("")

    // LinkAnnotation equality includes the listener. Keep it stable when only the callback changes.
    val currentOnUrlClick by rememberUpdatedState(onUrlClick)
    val fileListener = if (onUrlClick == null) null else remember {
        LinkInteractionListener { link ->
            if (link is LinkAnnotation.Clickable) currentOnUrlClick?.invoke(link.tag)
        }
    }
    val parts = mutableListOf<InlinePart>()
    nodes.forEach { node ->
        parts.add(
            InlinePart(
                renderNode(node, chips, onUrlClick, fileListener, inlineContent, mathOutcomes),
                if (chips) chipKind(node) else null,
            ),
        )
    }

    val layout = layoutChipSequence(parts.map { it.text.text }, parts.map { it.kind })
    return buildAnnotatedString {
        parts.forEachIndexed { index, part ->
            val text = part.text
            append(text.subSequence(layout.startTrim[index], text.length - layout.endTrim[index]))
            if (index < parts.lastIndex) {
                when (layout.gaps[index]) {
                    ChipGap.NORMAL -> append(CHIP_GAP)
                    ChipGap.HUG -> append(CHIP_HUG_GAP)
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
    fileListener: LinkInteractionListener?,
    inlineContent: MutableMap<String, InlineTextContent>,
    mathOutcomes: MutableMap<String, Boolean>,
): AnnotatedString = when (node) {
    is MarkdownInlineNode.Text -> AnnotatedString(node.text)
    is MarkdownInlineNode.Code -> buildInlineCode(node.content, chips, fileListener, LocalMarkdownTheme.current)
    is MarkdownInlineNode.Math -> renderMathInline(node, inlineContent, mathOutcomes)
    is MarkdownInlineNode.Emphasis -> styleInline(
        node.children,
        fontStyle = FontStyle.Italic,
        chips = chips,
        onUrlClick = onUrlClick,
        inlineContent = inlineContent,
        mathOutcomes = mathOutcomes,
    )
    is MarkdownInlineNode.Strong -> styleInline(
        node.children,
        fontWeight = FontWeight.SemiBold,
        chips = chips,
        onUrlClick = onUrlClick,
        inlineContent = inlineContent,
        mathOutcomes = mathOutcomes,
    )

    is MarkdownInlineNode.Strikethrough -> styleInline(
        node.children,
        textDecoration = TextDecoration.LineThrough,
        chips = chips,
        onUrlClick = onUrlClick,
        inlineContent = inlineContent,
        mathOutcomes = mathOutcomes,
    )

    is MarkdownInlineNode.Highlight -> styleInline(
        node.children,
        background = LocalMarkdownTheme.current.inlineCodeBg,
        chips = chips,
        onUrlClick = onUrlClick,
        inlineContent = inlineContent,
        mathOutcomes = mathOutcomes,
    )

    is MarkdownInlineNode.Subscript -> baselineInline(
        node.children,
        BaselineShift.Subscript,
        chips,
        onUrlClick,
        inlineContent,
        mathOutcomes,
    )

    is MarkdownInlineNode.Superscript -> baselineInline(
        node.children,
        BaselineShift.Superscript,
        chips,
        onUrlClick,
        inlineContent,
        mathOutcomes,
    )

    is MarkdownInlineNode.Inserted -> styleInline(
        node.children,
        textDecoration = TextDecoration.Underline,
        chips = chips,
        onUrlClick = onUrlClick,
        inlineContent = inlineContent,
        mathOutcomes = mathOutcomes,
    )

    is MarkdownInlineNode.Abbreviation -> renderAbbreviation(node, chips, onUrlClick, inlineContent, mathOutcomes)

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

    is MarkdownInlineNode.Link -> renderLink(node, chips, onUrlClick, inlineContent, mathOutcomes)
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
    mathOutcomes: MutableMap<String, Boolean>,
): AnnotatedString {
    val children = renderSequence(node.children, chips, onUrlClick, inlineContent, mathOutcomes)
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
    mathOutcomes: MutableMap<String, Boolean>,
): AnnotatedString {
    val inner = renderSequence(children, chips, onUrlClick, inlineContent, mathOutcomes)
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
    mathOutcomes: MutableMap<String, Boolean>,
): AnnotatedString {
    val inner = renderSequence(children, chips, onUrlClick, inlineContent, mathOutcomes)
    return buildAnnotatedString {
        pushStyle(SpanStyle(fontSize = 10.sp, baselineShift = baselineShift))
        append(inner)
        pop()
    }
}

internal fun buildInlineCode(
    content: String,
    chips: Boolean,
    fileListener: LinkInteractionListener?,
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

        val link = if (target != null && fileListener != null) {
            pushLink(
                LinkAnnotation.Clickable(
                    tag = target,
                    styles = TextLinkStyles(style = SpanStyle(color = theme.linkColor)),
                    linkInteractionListener = fileListener,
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
    mathOutcomes: MutableMap<String, Boolean>,
): AnnotatedString {
    val theme = LocalMarkdownTheme.current
    val target = localFileTarget(node.destination)
    val children = if (target != null) {
        AnnotatedString(localFileDisplayName(target))
    } else {
        renderSequence(node.children, false, onUrlClick, inlineContent, mathOutcomes)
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

internal fun markdownImageFallbackLabel(node: MarkdownInlineNode.Image): String =
    plainText(node.alt).ifBlank { node.source }

internal fun buildImageFallback(
    node: MarkdownInlineNode.Image,
    onUrlClick: ((String) -> Unit)?,
    theme: MarkdownTheme,
): AnnotatedString {
    val label = markdownImageFallbackLabel(node)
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
