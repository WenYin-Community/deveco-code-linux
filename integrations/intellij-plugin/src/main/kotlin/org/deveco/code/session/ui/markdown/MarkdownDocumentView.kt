package org.deveco.code.session.ui.markdown

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.intellij.openapi.project.Project
import org.deveco.code.DevEcoTheme
import org.deveco.code.session.ui.LocalSessionFindItemId
import org.deveco.code.session.ui.LocalSessionFindState
import org.deveco.code.session.ui.drawFindHighlights
import org.deveco.code.session.ui.findHitReveal
import org.deveco.code.session.ui.findHitTap
import org.deveco.code.session.ui.messages.CodeBlockWrapper
import org.deveco.code.session.ui.messages.fenceFileHint
import org.deveco.code.session.ui.messages.fenceLanguageToken
import org.deveco.code.session.ui.rememberFindHitLayout
import org.deveco.code.session.ui.selection.LocalConversationSelection
import org.deveco.code.session.ui.selection.LocalSelectionDragActive
import org.deveco.code.session.ui.selection.selectionIdentityBlock
import org.deveco.code.session.ui.selection.selectionTextBlock
import org.jetbrains.jewel.ui.component.Text

@Composable
internal fun MarkdownDocumentView(
    blocks: List<MarkdownBlockNode>,
    onUrlClick: (String) -> Unit,
    modifier: Modifier = Modifier,
    project: Project? = null,
    selectableCode: Boolean = false,
) {
    val findState = LocalSessionFindState.current
    val searching = findState != null && findState.visible && findState.query.isNotBlank()
    val detailsScope = LocalSessionFindItemId.current
    val selectionController = LocalConversationSelection.current
    val selectionKeys = remember(selectionController, blocks, detailsScope) {
        selectionController?.let { MarkdownSelectionKeys(blocks, messageId = detailsScope.orEmpty(), detailsScope = detailsScope) }
    }
    val detailsExpansion = LocalMarkdownDetailsExpansion.current
    val expansionSnapshot = if (searching) detailsExpansion?.toMap() else null
    val runOrdinals = remember(blocks, detailsScope, searching, expansionSnapshot) {
        if (searching) {
            MarkdownRunOrdinals(blocks, detailsScope) { key, default ->
                expansionSnapshot?.get(key) ?: default
            }
        } else {
            MarkdownRunOrdinals(blocks, detailsScope, collectRuns = false)
        }
    }
    MarkdownBlocks(
        blocks = blocks,
        onUrlClick = onUrlClick,
        modifier = modifier,
        project = project,
        selectableCode = selectableCode,
        depth = 0,
        spacing = 8.dp,
        runOrdinals = runOrdinals,
        selectionKeys = selectionKeys,
    )
}

@Composable
private fun MarkdownBlocks(
    blocks: List<MarkdownBlockNode>,
    onUrlClick: (String) -> Unit,
    modifier: Modifier = Modifier,
    project: Project?,
    selectableCode: Boolean,
    depth: Int,
    spacing: Dp,
    runOrdinals: MarkdownRunOrdinals,
    selectionKeys: MarkdownSelectionKeys?,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(spacing)) {
        blocks.forEach { block ->
            MarkdownBlockView(block, onUrlClick, project, selectableCode, depth, runOrdinals, selectionKeys)
        }
    }
}

@Composable
private fun MarkdownBlockView(
    block: MarkdownBlockNode,
    onUrlClick: (String) -> Unit,
    project: Project?,
    selectableCode: Boolean,
    depth: Int,
    runOrdinals: MarkdownRunOrdinals,
    selectionKeys: MarkdownSelectionKeys?,
) {
    when (block) {
        is MarkdownBlockNode.Paragraph -> {
            val image = block.inlines.singleImage()
            if (image != null && project != null) {
                LocalMarkdownImageRenderer.current?.RenderImage(
                    image = image,
                    modifier = Modifier.fillMaxWidth(),
                    blockKey = selectionKeys?.blockKeyOf(block),
                )
            } else {
                MarkdownInlineContent(
                    inlines = block.inlines,
                    onUrlClick = onUrlClick,
                    chips = true,
                    findKey = runOrdinals.keyOf(block.inlines),
                    blockKey = selectionKeys?.blockKeyOf(block),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        is MarkdownBlockNode.Heading -> MarkdownHeading(block, onUrlClick, runOrdinals, selectionKeys)
        is MarkdownBlockNode.CodeBlock -> MarkdownCodeBlockView(block, project, selectableCode, runOrdinals, selectionKeys)
        is MarkdownBlockNode.MathBlock -> MarkdownMathBlock(block, blockKey = selectionKeys?.blockKeyOf(block))
        is MarkdownBlockNode.BlockQuote ->
            MarkdownBlockQuote(block, onUrlClick, project, selectableCode, depth, runOrdinals, selectionKeys)

        is MarkdownBlockNode.BulletList -> MarkdownListView(
            block, block.items,
            start = null,
            tight = block.tight,
            onUrlClick = onUrlClick,
            project = project,
            selectableCode = selectableCode,
            depth = depth,
            runOrdinals = runOrdinals,
            selectionKeys = selectionKeys,
        )

        is MarkdownBlockNode.OrderedList -> MarkdownListView(
            block, block.items,
            start = block.start,
            tight = block.tight,
            onUrlClick = onUrlClick,
            project = project,
            selectableCode = selectableCode,
            depth = depth,
            runOrdinals = runOrdinals,
            selectionKeys = selectionKeys,
        )

        is MarkdownBlockNode.Table -> MarkdownTableView(block, onUrlClick, runOrdinals, selectionKeys)
        is MarkdownBlockNode.DefinitionList -> MarkdownDefinitionListView(
            block,
            onUrlClick,
            project,
            selectableCode,
            depth,
            runOrdinals,
            selectionKeys,
        )

        is MarkdownBlockNode.Details -> MarkdownDetailsView(
            block,
            onUrlClick,
            project,
            selectableCode,
            depth,
            runOrdinals,
            selectionKeys,
        )

        is MarkdownBlockNode.FootnoteSection -> MarkdownFootnoteSectionView(
            block,
            onUrlClick,
            project,
            selectableCode,
            depth,
            runOrdinals,
            selectionKeys,
        )

        is MarkdownBlockNode.HtmlBlock -> MarkdownHtmlBlock(block, runOrdinals.htmlKeyOf(block), selectionKeys?.blockKeyOf(block))
        MarkdownBlockNode.ThematicBreak -> Box(
            Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp)
                .height(1.dp)
                .background(LocalMarkdownTheme.current.tableBorder),
        )
    }
}

@Composable
private fun MarkdownDefinitionListView(
    block: MarkdownBlockNode.DefinitionList,
    onUrlClick: (String) -> Unit,
    project: Project?,
    selectableCode: Boolean,
    depth: Int,
    runOrdinals: MarkdownRunOrdinals,
    selectionKeys: MarkdownSelectionKeys?,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        block.items.forEachIndexed { itemIndex, item ->
            MarkdownInlineContent(
                inlines = item.term,
                onUrlClick = onUrlClick,
                chips = false,
                findKey = runOrdinals.keyOf(item.term),
                blockKey = selectionKeys?.definitionTermKeyOf(block, itemIndex),
                modifier = Modifier.fillMaxWidth(),
                style = LocalMarkdownTheme.current.textStyle.copy(fontWeight = FontWeight.SemiBold),
            )
            item.definitions.forEach { definition ->
                MarkdownBlocks(
                    blocks = definition,
                    onUrlClick = onUrlClick,
                    modifier = Modifier.padding(start = 16.dp),
                    project = project,
                    selectableCode = selectableCode,
                    depth = depth + 1,
                    spacing = 4.dp,
                    runOrdinals = runOrdinals,
                    selectionKeys = selectionKeys,
                )
            }
        }
    }
}

@Composable
private fun MarkdownDetailsView(
    block: MarkdownBlockNode.Details,
    onUrlClick: (String) -> Unit,
    project: Project?,
    selectableCode: Boolean,
    depth: Int,
    runOrdinals: MarkdownRunOrdinals,
    selectionKeys: MarkdownSelectionKeys?,
) {
    val detailsKey = selectionKeys?.detailsKeyOf(block) ?: runOrdinals.detailsKeyOf(block)
    val dragActive = LocalSelectionDragActive.current
    val sharedExpansion = LocalMarkdownDetailsExpansion.current
    var localExpanded by remember(block) { mutableStateOf(block.initiallyOpen) }
    val expanded = sharedExpansion?.get(detailsKey) ?: localExpanded
    val toggleExpanded = {
        if (sharedExpansion != null) {
            sharedExpansion[detailsKey] = !expanded
        } else {
            localExpanded = !expanded
        }
    }
    val summaryKey = selectionKeys?.summaryKeyOf(block)
    val emptySummaryLabel = "Details"
    val summaryLayout = rememberFindHitLayout()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .background(LocalMarkdownTheme.current.tableHeaderBg)
            .border(1.dp, LocalMarkdownTheme.current.tableBorder, RoundedCornerShape(6.dp)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = !dragActive, onClick = toggleExpanded)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (expanded) "\u25BE" else "\u25B8",
                color = LocalMarkdownTheme.current.mutedColor,
                fontSize = 12.sp,
            )
            Spacer(Modifier.width(6.dp))
            if (block.summary.isEmpty()) {
                Text(
                    text = emptySummaryLabel,
                    color = LocalMarkdownTheme.current.textStyle.color,
                    fontSize = LocalMarkdownTheme.current.textStyle.fontSize,
                    onTextLayout = { summaryLayout.value = it },
                    modifier = Modifier.selectionIdentityBlock(summaryKey, summaryLayout, emptySummaryLabel),
                )
            } else {
                MarkdownInlineContent(
                    inlines = block.summary,
                    onUrlClick = onUrlClick,
                    chips = false,
                    findKey = runOrdinals.keyOf(block.summary),
                    blockKey = summaryKey,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        if (expanded) {
            MarkdownBlocks(
                blocks = block.children,
                onUrlClick = onUrlClick,
                modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
                project = project,
                selectableCode = selectableCode,
                depth = depth + 1,
                spacing = 6.dp,
                runOrdinals = runOrdinals,
                selectionKeys = selectionKeys,
            )
        }
    }
}

@Composable
private fun MarkdownFootnoteSectionView(
    block: MarkdownBlockNode.FootnoteSection,
    onUrlClick: (String) -> Unit,
    project: Project?,
    selectableCode: Boolean,
    depth: Int,
    runOrdinals: MarkdownRunOrdinals,
    selectionKeys: MarkdownSelectionKeys?,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(LocalMarkdownTheme.current.tableBorder),
        )
        block.items.forEachIndexed { itemIndex, item ->
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                Box(Modifier.width(24.dp)) {
                    val labelText = "${item.number}."
                    val labelKey = selectionKeys?.footnoteLabelKeyOf(block, itemIndex)
                    val layoutState = rememberFindHitLayout()
                    Text(
                        text = labelText,
                        color = LocalMarkdownTheme.current.linkColor,
                        fontSize = 11.sp,
                        onTextLayout = { layoutState.value = it },
                        modifier = Modifier.selectionIdentityBlock(labelKey, layoutState, labelText),
                    )
                }
                MarkdownBlocks(
                    blocks = item.children,
                    onUrlClick = onUrlClick,
                    modifier = Modifier.weight(1f),
                    project = project,
                    selectableCode = selectableCode,
                    depth = depth + 1,
                    spacing = 3.dp,
                    runOrdinals = runOrdinals,
                    selectionKeys = selectionKeys,
                )
            }
        }
    }
}

private fun List<MarkdownInlineNode>.singleImage(): MarkdownInlineNode.Image? {
    val meaningful = filterNot { node ->
        (node is MarkdownInlineNode.Text && node.text.isBlank()) ||
            node == MarkdownInlineNode.SoftBreak
    }
    return meaningful.singleOrNull() as? MarkdownInlineNode.Image
}

@Composable
private fun MarkdownHeading(
    block: MarkdownBlockNode.Heading,
    onUrlClick: (String) -> Unit,
    runOrdinals: MarkdownRunOrdinals,
    selectionKeys: MarkdownSelectionKeys?,
) {
    val base = LocalMarkdownTheme.current.textStyle
    val (size, weight) = when (block.level) {
        1 -> 18.sp to FontWeight.Bold
        2 -> 16.sp to FontWeight.Bold
        3 -> 15.sp to FontWeight.SemiBold
        4 -> 14.sp to FontWeight.SemiBold
        5 -> 13.sp to FontWeight.SemiBold
        else -> 12.sp to FontWeight.SemiBold
    }
    MarkdownInlineContent(
        inlines = block.inlines,
        onUrlClick = onUrlClick,
        chips = false,
        findKey = runOrdinals.keyOf(block.inlines),
        blockKey = selectionKeys?.blockKeyOf(block),
        modifier = Modifier.fillMaxWidth(),
        style = base.copy(fontSize = size, fontWeight = weight),
    )
}

@Composable
private fun MarkdownCodeBlockView(
    block: MarkdownBlockNode.CodeBlock,
    project: Project?,
    selectableCode: Boolean,
    runOrdinals: MarkdownRunOrdinals,
    selectionKeys: MarkdownSelectionKeys?,
) {
    val language = remember(block.info) { fenceLanguageToken(block.info) }
    val fileNameHint = remember(block.info) { fenceFileHint(block.info) }
    val findKey = runOrdinals.codeKeyOf(block)
    val blockKey = selectionKeys?.blockKeyOf(block)

    if (selectableCode) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp)
                .clip(RoundedCornerShape(8.dp))
                .border(3.dp, LocalMarkdownTheme.current.codeBlockBorder, RoundedCornerShape(8.dp))
                .background(LocalMarkdownTheme.current.codeBlockBg)
                .padding(3.dp),
        ) {
            MarkdownCodeText(
                code = block.content.trimEnd(),
                language = language,
                wrapped = true,
                modifier = Modifier.fillMaxWidth(),
                project = project,
                findKey = findKey,
                blockKey = blockKey,
            )
        }
        return
    }

    val lineCount = block.content.lines().size
    val needsExpand = lineCount > 5
    var isExpanded by remember(block.content) { mutableStateOf(false) }

    CodeBlockWrapper(
        code = block.content.trimEnd(),
        language = language,
        fileNameHint = fileNameHint,
        isExpanded = isExpanded,
        onExpandToggle = { isExpanded = !isExpanded },
        needsExpand = needsExpand,
        project = project,
        blockKey = blockKey,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
    ) { scope ->
        MarkdownCodeText(
            code = block.content.trimEnd(),
            language = language,
            wrapped = scope.wrapped,
            modifier = Modifier.fillMaxWidth(),
            project = project,
            findKey = findKey,
            blockKey = blockKey,
            layoutState = scope.layoutState,
            horizontalScrollState = scope.horizontalScrollState,
            viewportKey = blockKey,
        )
    }
}

@Composable
private fun MarkdownBlockQuote(
    block: MarkdownBlockNode.BlockQuote,
    onUrlClick: (String) -> Unit,
    project: Project?,
    selectableCode: Boolean,
    depth: Int,
    runOrdinals: MarkdownRunOrdinals,
    selectionKeys: MarkdownSelectionKeys?,
) {
    val alert = block.alert
    if (alert != null) {
        val style = alertStyle(alert)
        val alertKey = selectionKeys?.alertKeyOf(block)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(6.dp))
                .background(style.color.copy(alpha = 0.1f))
                .border(1.dp, style.color.copy(alpha = 0.35f), RoundedCornerShape(6.dp))
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (alertKey == null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(style.symbol, color = style.color, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                    Spacer(Modifier.width(6.dp))
                    Text(style.title, color = style.color, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                }
            } else {
                val gapWidth = with(LocalDensity.current) { 6.dp.toSp() }
                val alertText = remember(style.symbol, style.title, gapWidth) {
                    buildAnnotatedString {
                        append(style.symbol)
                        appendInlineContent(ALERT_GAP_ID, " ")
                        append(style.title)
                    }
                }
                val alertInlineContent = remember(gapWidth) {
                    mapOf(
                        ALERT_GAP_ID to InlineTextContent(
                            Placeholder(gapWidth, 13.sp, PlaceholderVerticalAlign.Center),
                        ) {},
                    )
                }
                val layoutState = rememberFindHitLayout()
                Text(
                    text = alertText,
                    color = style.color,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp,
                    inlineContent = alertInlineContent,
                    onTextLayout = { layoutState.value = it },
                    modifier = Modifier.selectionTextBlock(alertKey, layoutState),
                )
            }
            MarkdownBlocks(
                blocks = block.children,
                onUrlClick = onUrlClick,
                project = project,
                selectableCode = selectableCode,
                depth = depth + 1,
                spacing = 4.dp,
                runOrdinals = runOrdinals,
                selectionKeys = selectionKeys,
            )
        }
        return
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .background(LocalMarkdownTheme.current.linkColor.copy(alpha = 0.08f), RoundedCornerShape(4.dp))
            .padding(top = 6.dp, bottom = 6.dp, end = 8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            modifier = Modifier
                .width(3.dp)
                .fillMaxHeight()
                .background(LocalMarkdownTheme.current.linkColor.copy(alpha = 0.5f)),
        )
        Spacer(Modifier.width(9.dp))
        MarkdownBlocks(
            blocks = block.children,
            onUrlClick = onUrlClick,
            modifier = Modifier.weight(1f),
            project = project,
            selectableCode = selectableCode,
            depth = depth + 1,
            spacing = 4.dp,
            runOrdinals = runOrdinals,
            selectionKeys = selectionKeys,
        )
    }
}

@Composable
private fun MarkdownListView(
    listBlock: MarkdownBlockNode,
    items: List<MarkdownListItem>,
    start: Int?,
    tight: Boolean,
    onUrlClick: (String) -> Unit,
    project: Project?,
    selectableCode: Boolean,
    depth: Int,
    runOrdinals: MarkdownRunOrdinals,
    selectionKeys: MarkdownSelectionKeys?,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(if (tight) 3.dp else 6.dp),
    ) {
        items.forEachIndexed { index, item ->
            val marker = when {
                item.task == true -> "\u2611"
                item.task == false -> "\u2610"
                start != null -> "${start + index}."
                depth % 3 == 1 -> "\u25E6"
                depth % 3 == 2 -> "\u25AA"
                else -> "\u2022"
            }
            val markerText = "  ".repeat(depth.coerceAtLeast(0)) + marker
            val markerKey = selectionKeys?.markerKeyOf(listBlock, index)
            val layoutState = rememberFindHitLayout()
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                Box(Modifier.width(24.dp)) {
                    Text(
                        text = marker,
                        color = LocalMarkdownTheme.current.mutedColor,
                        fontSize = LocalMarkdownTheme.current.textStyle.fontSize,
                        onTextLayout = { layoutState.value = it },
                        modifier = Modifier.padding(top = 1.dp).selectionTextBlock(markerKey, layoutState),
                    )
                }
                MarkdownBlocks(
                    blocks = item.children,
                    onUrlClick = onUrlClick,
                    modifier = Modifier.weight(1f),
                    project = project,
                    selectableCode = selectableCode,
                    depth = depth + 1,
                    spacing = if (tight) 2.dp else 6.dp,
                    runOrdinals = runOrdinals,
                    selectionKeys = selectionKeys,
                )
            }
        }
    }
}

@Composable
private fun MarkdownHtmlBlock(
    block: MarkdownBlockNode.HtmlBlock,
    runKey: String,
    blockKey: String?,
) {
    val text = remember(block.content) { markdownHtmlBlockText(block.content) }
    if (text.isEmpty()) return
    val layoutState = rememberFindHitLayout()
    Text(
        text = text,
        color = LocalMarkdownTheme.current.mutedColor,
        style = LocalMarkdownTheme.current.textStyle,
        modifier = Modifier
            .fillMaxWidth()
            .selectionTextBlock(blockKey, layoutState)
            .drawFindHighlights(layoutState, LocalSessionFindState.current, LocalSessionFindItemId.current, runKey)
            .findHitTap(runKey, layoutState)
            .findHitReveal(runKey, layoutState),
        onTextLayout = { layoutState.value = it },
    )
}

private const val ALERT_GAP_ID = "deveco.markdown.alert.gap"

private data class AlertStyle(val color: Color, val symbol: String, val title: String)

private fun alertStyle(type: MarkdownAlertType): AlertStyle = when (type) {
    MarkdownAlertType.NOTE -> AlertStyle(DevEcoTheme.linkAccent, "i", "Note")
    MarkdownAlertType.TIP -> AlertStyle(DevEcoTheme.green, "\u2713", "Tip")
    MarkdownAlertType.IMPORTANT -> AlertStyle(Color(0xFF8B5CF6), "!", "Important")
    MarkdownAlertType.WARNING -> AlertStyle(DevEcoTheme.warning, "!", "Warning")
    MarkdownAlertType.CAUTION -> AlertStyle(DevEcoTheme.red, "\u2715", "Caution")
}
