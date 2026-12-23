package org.deveco.code.session.ui.messages.tool

import androidx.compose.foundation.background
import org.deveco.code.util.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.deveco.code.DevEcoTheme
import org.deveco.code.acp.AcpToolInputParser
import org.deveco.code.session.model.ToolFileLocation
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.model.conversation.callId
import org.deveco.code.session.model.conversation.displayLine
import org.deveco.code.session.model.conversation.failureSummary
import org.deveco.code.session.model.conversation.name
import org.deveco.code.session.model.conversation.rawInput
import org.deveco.code.session.panel.toolChangeEntriesForItem
import org.deveco.code.session.ui.findHighlightedText
import org.deveco.code.session.ui.findHitReveal
import org.deveco.code.session.ui.rememberFindHitLayout
import org.deveco.code.session.model.SESSION_FIND_TOOL_ROW_RUN
import org.deveco.code.session.model.sessionFindIndexedRun
import org.deveco.code.session.ui.messages.ToolOutputViewport
import org.deveco.code.session.ui.selection.LocalSelectionDragActive
import org.deveco.code.session.ui.selection.selectionIdentityBlock
import org.deveco.code.session.ui.selection.toolFileKey
import org.deveco.code.util.hoverable
import org.jetbrains.jewel.ui.component.Text

internal data class EditRowData(
    val item: ToolItem,
    val path: String,
    val additions: Int,
    val deletions: Int,
)

internal class EditToolModel(
    val item: ToolItem,
) {
    val callId: String get() = item.callId()
    val state: ToolCallState get() = item.toolCallState()
    val running: Boolean get() = state == ToolCallState.RUNNING
    val path: String?
        get() = when (item.name()?.lowercase()) {
            "edit", "write" -> AcpToolInputParser.readPath(item.rawInput())
            else -> rows.firstOrNull()?.path
        }
    val location: ToolFileLocation?
        get() = path?.let { filePath -> ToolFileLocation(path = filePath, line = item.displayLine()) }
    val failureSummary: String? get() = item.failureSummary()
    val rows: List<EditRowData>
        get() = toolChangeEntriesForItem(item).map { change ->
            EditRowData(item, change.path, change.additions, change.deletions)
        }
    val presentation: ToolCallPresentation get() = item.toolCallPresentation()
}

@Composable
private fun EditToolHeader(
    model: EditToolModel,
    modifier: Modifier,
) {
    ToolCallPresentationLabel(model.presentation, modifier)
}

@Composable
internal fun EditCardBody(
    model: EditToolModel,
    expanded: Boolean,
    onToggle: () -> Unit,
    onOpenFile: (ToolFileLocation) -> Unit,
) {
    val rows = model.rows
    ToolCallCard(
        icon = model.presentation.icon,
        expanded = expanded,
        onToggle = onToggle,
        header = { EditToolHeader(model, it) },
        hasContent = rows.isNotEmpty() || !model.running,
        content = { EditToolContent(model.item.id, rows, onOpenFile) },
    )
}

@Composable
private fun EditToolContent(
    itemId: String,
    rows: List<EditRowData>,
    onOpenFile: (ToolFileLocation) -> Unit,
) {
    if (rows.isEmpty()) {
        org.deveco.code.session.ui.messages.tool.output.ToolEmptyOutput()
        return
    }
    var hoveredIndex by remember { mutableIntStateOf(-1) }
    val dragActive = LocalSelectionDragActive.current
    ToolOutputViewport(viewportKey = itemId) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = DevEcoTheme.toolOutputPaddingH.dp,
                    vertical = 4.dp,
                ),
        ) {
            rows.forEachIndexed { index, row ->
                val hovered = hoveredIndex == index
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(4.dp))
                        .background(if (hovered && !dragActive) Color(0x33FFFFFF) else Color.Transparent)
                        .clickable {
                            onOpenFile(
                                ToolFileLocation(
                                    path = row.path,
                                    line = row.item.displayLine(),
                                ),
                            )
                        }
                        .hoverable { hoveredIndex = if (it) index else -1 }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val runKey = sessionFindIndexedRun(SESSION_FIND_TOOL_ROW_RUN, index)
                    val pathLayout = rememberFindHitLayout()
                    Text(
                        text = findHighlightedText(row.path, runKey),
                        color = DevEcoTheme.muted,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        onTextLayout = { pathLayout.value = it },
                        modifier = Modifier
                            .weight(1f)
                            .selectionIdentityBlock(toolFileKey(itemId, index), pathLayout, row.path, viewportKey = itemId)
                            .findHitReveal(runKey),
                    )
                    if (row.additions > 0) {
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "+${row.additions}",
                            color = DevEcoTheme.lineDiffAdded,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    if (row.deletions > 0) {
                        Spacer(Modifier.width(4.dp))
                        Text(
                            "-${row.deletions}",
                            color = DevEcoTheme.lineDiffRemoved,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
                if (index < rows.lastIndex) Spacer(Modifier.height(2.dp))
            }
        }
    }
}
