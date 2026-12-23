package org.deveco.code.session.ui.messages

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.ScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import org.deveco.code.util.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.intellij.openapi.project.Project
import kotlinx.coroutines.delay
import com.intellij.ui.JBColor
import org.deveco.code.DevEcoTheme
import org.deveco.code.DevEcoIcons
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.ui.TooltipPopup
import org.deveco.code.session.ui.selection.LocalConversationSelection
import org.deveco.code.session.ui.selection.LocalSelectionDragActive
import org.deveco.code.session.ui.selection.SelectionContainerKind
import org.deveco.code.session.ui.selection.ViewportContentInset
import org.deveco.code.session.ui.selection.selectionExclusion
import org.deveco.code.session.ui.selection.selectionViewport
import org.jetbrains.jewel.bridge.toComposeColor
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.icon.PathIconKey
import org.jetbrains.jewel.ui.icons.AllIconsKeys

private val ExpandIconKey = PathIconKey("/icons/expand-light.svg", DevEcoTheme::class.java)
private val CollapseIconKey = PathIconKey("/icons/collapse-light.svg", DevEcoTheme::class.java)
private val CheckmarkIconKey = PathIconKey("/icons/checkmark.svg", DevEcoTheme::class.java)
private val WrapIconKey = PathIconKey("/icons/wrap.svg", DevEcoTheme::class.java)

private const val DEFAULT_VISIBLE_LINES = 5
private const val EXPANDED_VISIBLE_LINES = 20
private const val CODE_BLOCK_PADDING_DP = 24f // 12dp top + 12dp bottom
private val CODE_BLOCK_BORDER = 3.dp
private val CODE_BLOCK_FALLBACK_LINE_HEIGHT = 19.5.dp
internal const val CODE_BLOCK_TEXT_HORIZONTAL_PADDING_DP = 16f
internal const val CODE_BLOCK_TEXT_VERTICAL_PADDING_DP = 12f

internal data class CodeBlockHeights(val collapsed: Dp, val expanded: Dp)

internal fun codeBlockHeights(contentHeight: Dp, lineCount: Int): CodeBlockHeights {
    val padding = CODE_BLOCK_PADDING_DP.dp
    val borderInset = CODE_BLOCK_BORDER * 2
    val lineHeight = if (lineCount > 0 && contentHeight > padding) {
        (contentHeight - padding) / lineCount
    } else {
        CODE_BLOCK_FALLBACK_LINE_HEIGHT
    }
    // Each max line count needs only one side of the top/bottom text padding inside
    // the scroll viewport; including both sides reveals part of the next line.
    val maxLinePadding = CODE_BLOCK_TEXT_VERTICAL_PADDING_DP.dp
    val collapsedMax = lineHeight * DEFAULT_VISIBLE_LINES + maxLinePadding + borderInset
    val expandedMax = lineHeight * EXPANDED_VISIBLE_LINES + maxLinePadding + borderInset
    // The outer Box also holds the 3dp border and inset on both sides; include it so
    // the inner scroll viewport exactly matches contentHeight for short blocks.
    val collapsed = if (contentHeight > 0.dp) minOf(contentHeight + borderInset, collapsedMax) else collapsedMax
    val expanded = if (contentHeight > 0.dp) minOf(contentHeight + borderInset, expandedMax) else expandedMax
    return CodeBlockHeights(collapsed = collapsed, expanded = expanded)
}

internal class CodeBlockRenderScope(
    val wrapped: Boolean,
    val horizontalScrollState: ScrollState,
    val layoutState: MutableState<TextLayoutResult?>,
)

/**
 * CodeBlock UI wrapper - provides border and action buttons around rendered code content
 */
@Composable
internal fun CodeBlockWrapper(
    code: String,
    language: String?,
    fileNameHint: String?,
    isExpanded: Boolean,
    onExpandToggle: () -> Unit,
    needsExpand: Boolean,
    project: Project?,
    blockKey: String? = null,
    modifier: Modifier = Modifier,
    content: @Composable (CodeBlockRenderScope) -> Unit,
) {
    val clipboardManager = LocalClipboardManager.current
    var isCopied by remember { mutableStateOf(false) }
    var isWrapped by remember { mutableStateOf(false) }
    var contentHeightPx by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    val selectionController = LocalConversationSelection.current
    val scrollState = rememberScrollState()
    val horizontalScrollState = rememberScrollState()
    val layoutState = remember { mutableStateOf<TextLayoutResult?>(null) }
    val contentInset = with(density) {
        val horizontal = CODE_BLOCK_TEXT_HORIZONTAL_PADDING_DP.dp.toPx()
        val vertical = CODE_BLOCK_TEXT_VERTICAL_PADDING_DP.dp.toPx()
        ViewportContentInset(left = horizontal, top = vertical, right = horizontal, bottom = vertical)
    }
    val notifySelectionLayoutChanging = {
        selectionController?.takeIf { it.dragInProgress || it.dragPending }?.notifyLayoutChanging()
    }
    // Wrap toggle reflows the code layout; end an active drag safely (P0 wrap-toggle behavior).
    val previousWrappedHolder = remember(blockKey) { arrayOfNulls<Boolean>(1) }
    LaunchedEffect(selectionController, blockKey, isWrapped) {
        val previous = previousWrappedHolder[0]
        previousWrappedHolder[0] = isWrapped
        if (previous != null && previous != isWrapped) notifySelectionLayoutChanging()
    }

    // Measure actual line height from rendered content, then calculate collapsed/expanded heights.
    // This avoids hardcoded line-height constants that don't match the actual rendering.
    val contentHeightDp = with(density) { contentHeightPx.toDp() }
    val heights = codeBlockHeights(contentHeightDp, code.lines().size)
    // When content not yet measured (0dp), fall back to max heights.
    val targetHeight = if (isExpanded) heights.expanded else heights.collapsed
    val boxHeight by animateDpAsState(
        targetValue = targetHeight,
        animationSpec = tween(durationMillis = 200),
        label = "codeBlockHeight",
    )

    Column(
        modifier = modifier.fillMaxWidth(),
    ) {
        val languageLabel = remember(language) { fenceLanguageLabel(language) }
        val fileNameLabel = remember(fileNameHint) { fenceFileLabel(fileNameHint) }
        val headerLabel = remember(fileNameLabel, languageLabel) {
            when {
                fileNameLabel != null && languageLabel != null -> "$fileNameLabel · $languageLabel"
                fileNameLabel != null -> fileNameLabel
                else -> languageLabel
            }
        }
        LaunchedEffect(targetHeight) {
            scrollState.scrollTo(0)
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (headerLabel != null) {
                Box(Modifier.weight(1f)) {
                    Text(
                        text = headerLabel,
                        color = DevEcoTheme.mutedGray,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .widthIn(max = 200.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(DevEcoTheme.popupBorder.copy(alpha = 0.08f))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            } else {
                Spacer(Modifier.weight(1f))
            }

            if (project != null) {
                IconButton(
                    onClick = { openCodeInScratch(project, code, language, fileNameHint) },
                    tooltipText = MyMessageBundle.message("codeblock.openInEditor"),
                ) {
                    Icon(
                        key = AllIconsKeys.Actions.OpenNewTab,
                        contentDescription = MyMessageBundle.message("codeblock.openInEditor"),
                        modifier = Modifier.size(16.dp),
                    )
                }
                Spacer(Modifier.width(4.dp))
            }

            val wrapLabel = MyMessageBundle.message(
                if (isWrapped) "codeblock.disableWrap" else "codeblock.enableWrap",
            )
            IconButton(
                onClick = {
                    notifySelectionLayoutChanging()
                    isWrapped = !isWrapped
                },
                tooltipText = wrapLabel,
                active = isWrapped,
            ) {
                Icon(
                    key = WrapIconKey,
                    contentDescription = wrapLabel,
                    tint = if (isWrapped) DevEcoTheme.accent else DevEcoTheme.mutedGray,
                    modifier = Modifier.size(16.dp),
                )
            }
            Spacer(Modifier.width(4.dp))

            IconButton(
                onClick = {
                    clipboardManager.setText(AnnotatedString(code))
                    isCopied = true
                },
                tooltipText = MyMessageBundle.message("codeblock.copy"),
            ) {
                if (isCopied) {
                    Icon(
                        key = CheckmarkIconKey,
                        contentDescription = MyMessageBundle.message("codeblock.copied"),
                        tint = DevEcoTheme.green,
                        modifier = Modifier.size(16.dp),
                    )
                } else {
                    Icon(
                        key = DevEcoIcons.iconKey("copy"),
                        contentDescription = MyMessageBundle.message("codeblock.copy"),
                        modifier = Modifier.size(DevEcoTheme.actionIconSize.dp),
                    )
                }
            }

            if (needsExpand) {
                Spacer(Modifier.width(4.dp))

                val expandText = if (isExpanded)
                    MyMessageBundle.message("codeblock.collapse")
                else
                    MyMessageBundle.message("codeblock.expand")
                IconButton(
                    onClick = {
                        notifySelectionLayoutChanging()
                        onExpandToggle()
                    },
                    tooltipText = expandText,
                ) {
                    Icon(
                        key = if (isExpanded) CollapseIconKey else ExpandIconKey,
                        contentDescription = expandText,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }

        // Use heightIn(max) so the Box shrinks to fit short content (measuring natural height),
        // but caps at boxHeight for tall content. This ensures accurate line-height measurement.
        val codeBlockModifier = Modifier.fillMaxWidth().heightIn(max = boxHeight)

        Box(
            modifier = codeBlockModifier,
        ) {
            // Code block content area with border and scrolling
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .border(CODE_BLOCK_BORDER, DevEcoTheme.codeBlockBorder, RoundedCornerShape(8.dp))
                    // Inset the scroll viewport inside the 3dp stroke: the border
                    // draws beneath the content, so without this inset scrolled code
                    // overlaps the semi-transparent stroke at the edges.
                    .padding(CODE_BLOCK_BORDER),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .selectionViewport(blockKey, scrollState, horizontalScrollState, SelectionContainerKind.CODE_BLOCK, { contentInset }, { isWrapped })
                        .verticalScroll(scrollState),
                ) {
                    // Measure natural content height inside verticalScroll so it's not
                    // affected by the outer Box's heightIn(max) constraint.
                    Box(
                        modifier = Modifier.onGloballyPositioned { coordinates ->
                            contentHeightPx = coordinates.size.height
                        },
                    ) {
                        content(
                            CodeBlockRenderScope(
                                wrapped = isWrapped,
                                horizontalScrollState = horizontalScrollState,
                                layoutState = layoutState,
                            ),
                        )
                    }
                }
            }

            // Scrollbar overlay aligned to the right edge
            // Use wrapContentHeight() so the scrollbar height matches the actual code content,
            // not the outer Box's maxHeight. This prevents the Box from being stretched to
            // maxHeight when code is short.
            VerticalScrollbar(
                adapter = rememberScrollbarAdapter(scrollState),
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .wrapContentHeight()
                    .padding(end = 4.dp)
                    .selectionExclusion(),
                style = ScrollbarStyle(
                    minimalHeight = 16.dp,
                    thickness = 6.dp,
                    shape = RoundedCornerShape(3.dp),
                    hoverDurationMillis = 300,
                    unhoverColor = JBColor(0x33000000, 0x33FFFFFF).toComposeColor(),
                    hoverColor = JBColor(0x66000000, 0x66FFFFFF).toComposeColor(),
                ),
            )
        }
    }

    // Reset copy state after delay
    LaunchedEffect(isCopied) {
        if (isCopied) {
            delay(COPIED_INDICATOR_MS)
            isCopied = false
        }
    }
}

@Composable
private fun IconButton(
    onClick: () -> Unit,
    tooltipText: String,
    active: Boolean = false,
    content: @Composable () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val focusManager = LocalFocusManager.current
    val hovered by interactionSource.collectIsHoveredAsState()
    val focused by interactionSource.collectIsFocusedAsState()
    val dragActive = LocalSelectionDragActive.current
    val shape = RoundedCornerShape(4.dp)
    val bgColor = when {
        active -> DevEcoTheme.accent.copy(alpha = 0.14f)
        !dragActive && (hovered || focused) -> DevEcoTheme.popupBorder.copy(alpha = 0.2f)
        else -> Color.Transparent
    }

    // Keep clicks and tooltip popups out of the message-wide SelectionContainer.
    DisableSelection {
        Box {
            Box(
                modifier = Modifier
                    .size(24.dp)
                    .clip(shape)
                    .background(bgColor)
                    .then(
                        when {
                            focused -> Modifier.border(1.dp, DevEcoTheme.accent.copy(alpha = 0.55f), shape)
                            active -> Modifier.border(1.dp, DevEcoTheme.accent.copy(alpha = 0.3f), shape)
                            else -> Modifier
                        },
                    )
                    .hoverable(interactionSource)
                    .pointerHoverIcon(PointerIcon.Hand)
                    .selectionExclusion()
                    .clickable(
                        interactionSource = interactionSource,
                        indication = null,
                        onClickLabel = tooltipText,
                        role = Role.Button,
                        onClick = {
                            onClick()
                            focusManager.clearFocus()
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                content()
            }

            if (!dragActive && (hovered || focused)) {
                TooltipPopup(tooltipText)
            }
        }
    }
}
