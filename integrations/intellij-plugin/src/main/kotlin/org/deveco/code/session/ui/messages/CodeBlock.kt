package org.deveco.code.session.ui.messages

import androidx.compose.foundation.ScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import com.intellij.ui.JBColor
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.jetbrains.jewel.bridge.toComposeColor
import org.jetbrains.jewel.bridge.theme.retrieveEditorTextStyle
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.component.Tooltip
import org.jetbrains.jewel.ui.icon.PathIconKey
import androidx.compose.foundation.ExperimentalFoundationApi

private val ExpandIconKey = PathIconKey("/icons/expand-light.svg", DevEcoTheme::class.java)
private val CollapseIconKey = PathIconKey("/icons/collapse-light.svg", DevEcoTheme::class.java)
private val CopyIconKey = PathIconKey("/icons/copy-light.svg", DevEcoTheme::class.java)
private val CheckmarkIconKey = PathIconKey("/icons/checkmark.svg", DevEcoTheme::class.java)

internal const val DEFAULT_VISIBLE_LINES = 5

internal fun codeBlockViewportHeight(
    contentHeight: androidx.compose.ui.unit.Dp,
    lineHeight: androidx.compose.ui.unit.Dp,
    verticalPadding: androidx.compose.ui.unit.Dp,
    borderWidth: androidx.compose.ui.unit.Dp,
    expanded: Boolean,
): androidx.compose.ui.unit.Dp = if (expanded) {
    contentHeight + verticalPadding * 2 + borderWidth * 2
} else {
    minOf(contentHeight + verticalPadding * 2, lineHeight * DEFAULT_VISIBLE_LINES + verticalPadding * 2) +
        borderWidth * 2
}

/**
 * CodeBlock UI wrapper - provides border and action buttons around Jewel-rendered code content
 */
@Composable
internal fun CodeBlockWrapper(
    code: String,
    label: String?,
    isExpanded: Boolean,
    onExpandToggle: () -> Unit,
    needsExpand: Boolean,
    softWrap: Boolean,
    onSoftWrapToggle: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val clipboardManager = LocalClipboardManager.current
    var isCopied by remember { mutableStateOf(false) }
    val editorStyle = retrieveEditorTextStyle()
    val lineHeight = if (editorStyle.lineHeight.isSp) editorStyle.lineHeight.value.dp else 20.dp
    val paddingDp = 12.dp
    val borderWidth = 3.dp
    val codeBlockModifier = if (isExpanded) {
        Modifier.fillMaxWidth()
    } else {
        Modifier.fillMaxWidth().heightIn(
            max = codeBlockViewportHeight(
                contentHeight = androidx.compose.ui.unit.Dp.Infinity,
                lineHeight = lineHeight,
                verticalPadding = paddingDp,
                borderWidth = borderWidth,
                expanded = false,
            ),
        )
    }

    Column(
        modifier = modifier.fillMaxWidth(),
    ) {
        label?.let {
            Text(
                text = it,
                color = DevEcoTheme.mutedGray,
                fontSize = 12.sp,
                modifier = Modifier.padding(bottom = 4.dp),
            )
        }
        val scrollState = rememberScrollState()

        // A soft-wrap change invalidates the measured natural height used for
        // the collapsed/expanded caps.
        LaunchedEffect(softWrap, isExpanded) {
            scrollState.scrollTo(0)
        }

        Box(
            modifier = codeBlockModifier,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .border(3.dp, DevEcoTheme.codeBlockBorder, RoundedCornerShape(8.dp))
                    // Inset the collapsed scroll viewport inside the 3dp stroke:
                    // the border draws beneath the content, so without this inset
                    // scrolled code overlaps the semi-transparent stroke at the edges.
                    .padding(3.dp)
                    .padding(end = if (!isExpanded && scrollState.maxValue > 0) 10.dp else 0.dp)
                    .then(if (isExpanded) Modifier else Modifier.verticalScroll(scrollState)),
            ) {
                Box {
                    content()
                }
            }

            if (!isExpanded && scrollState.maxValue > 0) {
                VerticalScrollbar(
                    adapter = rememberScrollbarAdapter(scrollState),
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .fillMaxHeight()
                        .padding(end = 4.dp),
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

        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isCopied) {
                Text(
                    text = MyMessageBundle.message("codeblock.copied"),
                    color = DevEcoTheme.mutedGray,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(end = 8.dp),
                )
            }

            SoftWrapButton(
                softWrap = softWrap,
                onClick = onSoftWrapToggle,
            )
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
                        key = CopyIconKey,
                        contentDescription = MyMessageBundle.message("codeblock.copy"),
                        modifier = Modifier.size(16.dp),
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
                    onClick = onExpandToggle,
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
private fun SoftWrapButton(softWrap: Boolean, onClick: () -> Unit) {
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val bgColor = if (hovered) DevEcoTheme.popupBorder.copy(alpha = 0.2f) else Color.Transparent
    val label = MyMessageBundle.message(if (softWrap) "codeblock.nowrap" else "codeblock.wrap")
    Box(
        modifier = Modifier
            .height(24.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(bgColor)
            .hoverable(interactionSource)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = DevEcoTheme.mutedGray,
            fontSize = 11.sp,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun IconButton(
    onClick: () -> Unit,
    tooltipText: String,
    content: @Composable () -> Unit,
) {
    Tooltip(tooltip = { Text(tooltipText, fontSize = 12.sp) }) {
        val interactionSource = remember { MutableInteractionSource() }
        val hovered by interactionSource.collectIsHoveredAsState()
        val bgColor = if (hovered) DevEcoTheme.popupBorder.copy(alpha = 0.2f) else Color.Transparent

        Box(
            modifier = Modifier
                .size(24.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(bgColor)
                .hoverable(interactionSource)
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    onClick = onClick,
                ),
            contentAlignment = Alignment.Center,
        ) {
            content()
        }
    }
}
