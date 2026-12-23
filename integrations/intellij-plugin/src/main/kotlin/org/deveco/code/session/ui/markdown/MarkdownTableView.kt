@file:OptIn(
    androidx.compose.foundation.ExperimentalFoundationApi::class,
    org.jetbrains.jewel.foundation.ExperimentalJewelApi::class,
)

package org.deveco.code.session.ui.markdown

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import org.deveco.code.DevEcoIcons
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.ui.selection.LocalSelectionDragActive
import org.deveco.code.session.ui.selection.selectionExclusion
import org.deveco.code.util.handCursor
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.component.Tooltip
import org.jetbrains.jewel.ui.icon.PathIconKey

private val TableCheckmarkIconKey = PathIconKey("/icons/checkmark.svg", DevEcoTheme::class.java)
private const val TABLE_COPIED_INDICATOR_MS = 1500L

@Composable
internal fun MarkdownTableView(
    table: MarkdownBlockNode.Table,
    onUrlClick: (String) -> Unit,
    runOrdinals: MarkdownRunOrdinals,
    selectionKeys: MarkdownSelectionKeys? = null,
    modifier: Modifier = Modifier,
) {
    val theme = LocalMarkdownTheme.current
    val shape = RoundedCornerShape(6.dp)
    val copyText = remember(table) { tableToMarkdown(table) }
    val clipboardManager = LocalClipboardManager.current
    var copied by remember(table) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(TABLE_COPIED_INDICATOR_MS)
            copied = false
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().height(22.dp),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (copied) {
                Text(
                    text = MyMessageBundle.message("markdown.table.copied"),
                    color = theme.mutedColor,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(end = 8.dp),
                )
            }
            MarkdownTableCopyButton(
                copied = copied,
                onClick = {
                    clipboardManager.setText(AnnotatedString(copyText))
                    copied = true
                },
            )
        }
        Spacer(Modifier.height(2.dp))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(shape)
                .border(1.dp, theme.tableBorder, shape),
        ) {
            MarkdownTableRow(
                table = table,
                cells = table.header,
                rowIndex = 0,
                alignments = table.alignments,
                onUrlClick = onUrlClick,
                background = theme.tableHeaderBg,
                header = true,
                drawBottomDivider = table.rows.isNotEmpty(),
                runOrdinals = runOrdinals,
                selectionKeys = selectionKeys,
            )
            table.rows.forEachIndexed { index, row ->
                MarkdownTableRow(
                    table = table,
                    cells = row,
                    rowIndex = index + 1,
                    alignments = table.alignments,
                    onUrlClick = onUrlClick,
                    background = if (index % 2 == 0) theme.tableRowBg else theme.tableAltRowBg,
                    header = false,
                    drawBottomDivider = index < table.rows.lastIndex,
                    runOrdinals = runOrdinals,
                    selectionKeys = selectionKeys,
                )
            }
        }
    }
}

@Composable
@OptIn(org.jetbrains.jewel.foundation.ExperimentalJewelApi::class)
private fun MarkdownTableCopyButton(
    copied: Boolean,
    onClick: () -> Unit,
) {
    val label = MyMessageBundle.message(
        if (copied) "markdown.table.copied" else "markdown.table.copy",
    )
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val dragActive = LocalSelectionDragActive.current
    Tooltip(
        tooltip = {
            DisableSelection {
                Text(label, fontSize = 11.sp)
            }
        },
        enabled = !dragActive,
    ) {
        Box(
            modifier = Modifier
                .size(22.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(if (hovered && !dragActive) DevEcoTheme.copyActionHoverBackground else Color.Transparent)
                .hoverable(interactionSource)
                .handCursor()
                .selectionExclusion()
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    onClickLabel = label,
                    onClick = onClick,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                key = if (copied) TableCheckmarkIconKey else DevEcoIcons.iconKey("copy"),
                contentDescription = label,
                tint = if (copied) DevEcoTheme.green else DevEcoTheme.foreground,
                modifier = Modifier.size(14.dp),
            )
        }
    }
}

@Composable
private fun MarkdownTableRow(
    table: MarkdownBlockNode.Table,
    cells: List<List<MarkdownInlineNode>>,
    rowIndex: Int,
    alignments: List<String>,
    onUrlClick: (String) -> Unit,
    background: androidx.compose.ui.graphics.Color,
    header: Boolean,
    drawBottomDivider: Boolean,
    runOrdinals: MarkdownRunOrdinals,
    selectionKeys: MarkdownSelectionKeys?,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .background(background),
    ) {
        cells.forEachIndexed { index, cell ->
            MarkdownTableCell(
                cell = cell,
                alignment = alignments.getOrNull(index).orEmpty(),
                onUrlClick = onUrlClick,
                header = header,
                drawRightDivider = index < cells.lastIndex,
                drawBottomDivider = drawBottomDivider,
                runOrdinals = runOrdinals,
                blockKey = selectionKeys?.cellKeyOf(table, rowIndex, index),
            )
        }
    }
}

@Composable
private fun RowScope.MarkdownTableCell(
    cell: List<MarkdownInlineNode>,
    alignment: String,
    onUrlClick: (String) -> Unit,
    header: Boolean,
    drawRightDivider: Boolean,
    drawBottomDivider: Boolean,
    runOrdinals: MarkdownRunOrdinals,
    blockKey: String?,
) {
    val theme = LocalMarkdownTheme.current
    val textAlign = when (alignment) {
        "center" -> TextAlign.Center
        "right" -> TextAlign.End
        else -> TextAlign.Start
    }
    val dividerColor = theme.tableBorder
    val dividerWidth = 0.5.dp
    Box(
        modifier = Modifier
            .weight(1f)
            .fillMaxHeight()
            .drawBehind {
                val stroke = dividerWidth.toPx()
                if (drawRightDivider) {
                    val x = size.width - stroke / 2
                    drawLine(dividerColor, Offset(x, 0f), Offset(x, size.height), stroke)
                }
                if (drawBottomDivider) {
                    val y = size.height - stroke / 2
                    drawLine(dividerColor, Offset(0f, y), Offset(size.width, y), stroke)
                }
            }
            .padding(horizontal = 10.dp, vertical = 7.dp),
    ) {
        MarkdownInlineContent(
            inlines = cell,
            onUrlClick = onUrlClick,
            chips = true,
            findKey = runOrdinals.keyOf(cell),
            blockKey = blockKey,
            modifier = Modifier.fillMaxWidth(),
            style = theme.textStyle.copy(
                textAlign = textAlign,
                fontWeight = if (header) FontWeight.SemiBold else null,
            ),
        )
    }
}
