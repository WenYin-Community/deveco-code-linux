package org.deveco.code.session.ui.messages

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.agentclientprotocol.model.ToolCallStatus
import com.agentclientprotocol.model.ToolKind
import org.deveco.code.DevEcoIcons
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.AcpToolInputParser
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.model.conversation.status
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.icons.AllIconsKeys

/**
 * Terminal/active state of one subagent (THINK) card, mirrored from the tool
 * call status: anything not explicitly pending/in-progress/failed counts as
 * completed, matching the rest of the tool rendering.
 */
internal enum class SubagentState { RUNNING, COMPLETED, FAILED }

internal fun subagentStateOf(item: ConversationItem): SubagentState = when (item.toolCall()?.status()) {
    ToolCallStatus.PENDING, ToolCallStatus.IN_PROGRESS -> SubagentState.RUNNING
    ToolCallStatus.FAILED -> SubagentState.FAILED
    else -> SubagentState.COMPLETED
}

// Design: the status line under a subagent title is muted gray in every state
// except failed, which keeps the red accent (mockup inspect rgba(111,115,122)).
private fun subagentStateColor(state: SubagentState): Color = when (state) {
    SubagentState.FAILED -> DevEcoTheme.subagentFail
    else -> DevEcoTheme.muted
}

// Forwarded subagent progress lines arrive as "HH:MM <mark> <tool> <target>";
// the status row shows what the subagent is doing, without the log prefix.
private val PROGRESS_LINE_PREFIX = Regex("^\\d{1,2}:\\d{2}\\s+[✓✗…]?\\s*")

private fun firstNonBlankLine(text: String): String =
    text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()

/** The single status line under a subagent row, per its state. */
internal fun subagentStatusLine(item: ConversationItem): String {
    val wrapper = AcpToolInputParser.parseTaskWrapper(item.text)
    return when (subagentStateOf(item)) {
        SubagentState.RUNNING -> {
            // The dispatch receipt carries model-facing instruction text, not progress.
            if (wrapper?.state == "running") return subagentCardTitle(item)
            val line = item.text.lineSequence().map { it.trim() }.lastOrNull { it.isNotEmpty() }
                ?: return subagentCardTitle(item)
            PROGRESS_LINE_PREFIX.replace(line, "").ifBlank { subagentCardTitle(item) }
        }
        SubagentState.COMPLETED -> firstNonBlankLine(wrapper?.body ?: item.text)
            .ifBlank { MyMessageBundle.message("subagents.status.completed") }
        SubagentState.FAILED -> firstNonBlankLine(wrapper?.body ?: item.text)
            .ifBlank { MyMessageBundle.message("subagents.status.failed") }
    }
}

/** Task description of a THINK card, else its text (mirrors the details tab title). */
internal fun subagentCardTitle(item: ConversationItem): String =
    (item as? ToolItem)?.displayTitle()?.takeIf { it.isNotBlank() }
        ?: item.text.takeIf { it.isNotBlank() }
        ?: MyMessageBundle.message("session.tool.call")

/**
 * Collapsible block rendering a run of consecutive subagent (THINK) cards:
 * a header with live running/completed/failed counts and one row per subagent.
 * [members] holds at least two items in stream order.
 */
@Composable
internal fun SubagentsGroup(
    members: List<ConversationItem>,
    expandedTools: MutableMap<String, Boolean>,
    preserveScroll: ((() -> Unit) -> Unit),
    onOpenDetails: (ConversationItem) -> Unit,
    stateOf: (ConversationItem) -> SubagentState = ::subagentStateOf,
    statusLine: (ConversationItem) -> String = ::subagentStatusLine,
) {
    val groupKey = "subagents:${members.first().id}"
    val anyRunning = members.any { stateOf(it) == SubagentState.RUNNING }
    // All-terminal flips the block to its collapsed form once; a manual
    // expand/collapse afterwards writes the map and wins until the next flip.
    // Rows stay reachable by expanding the header, and the details dock keeps
    // whatever subagent it shows either way.
    val previousRunning = remember(groupKey) { mutableStateOf(anyRunning) }
    LaunchedEffect(groupKey, anyRunning) {
        if (anyRunning != previousRunning.value) {
            previousRunning.value = anyRunning
            expandedTools[groupKey] = anyRunning
        }
    }
    val expanded = expandedTools[groupKey] ?: anyRunning

    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth()
                .clickable { preserveScroll { expandedTools[groupKey] = !expanded } },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                key = if (expanded) AllIconsKeys.General.ChevronDown else AllIconsKeys.General.ChevronRight,
                contentDescription = MyMessageBundle.message(
                    if (expanded) "subagents.toggle.collapse" else "subagents.toggle.expand",
                ),
                modifier = Modifier.size(12.dp),
            )
            Spacer(Modifier.width(7.dp))
            Text(
                MyMessageBundle.message("subagents.title"),
                color = DevEcoTheme.foreground,
                fontSize = DevEcoTheme.toolLabelSize.sp,
            )
            Spacer(Modifier.width(12.dp))
            SubagentsStats(members, stateOf)
        }
        if (expanded) {
            Spacer(Modifier.height((DevEcoTheme.nodeGap + DevEcoTheme.nodePadding).dp))
            Column(
                Modifier.fillMaxWidth()
                    .drawBehind {
                        val treeLineColor = Color(0xFF6F737A)
                        val lineX = 7.dp.toPx()
                        drawLine(
                            color = treeLineColor,
                            start = Offset(lineX, 0f),
                            end = Offset(lineX, size.height),
                            strokeWidth = 1f,
                        )
                    },
            ) {
                members.forEachIndexed { index, member ->
                    if (index > 0) Spacer(Modifier.height((DevEcoTheme.nodeGap + 2 * DevEcoTheme.nodePadding).dp))
                    SubagentRow(member, onOpenDetails, stateOf, statusLine)
                }
            }
        }
    }
}

/** "当前对话 · N 个运行中 · N 个已完成 · N 个失败"; zero-count segments are omitted. */
@Composable
private fun SubagentsStats(members: List<ConversationItem>, stateOf: (ConversationItem) -> SubagentState) {
    val running = members.count { stateOf(it) == SubagentState.RUNNING }
    val completed = members.count { stateOf(it) == SubagentState.COMPLETED }
    val failed = members.count { stateOf(it) == SubagentState.FAILED }
    val muted = DevEcoTheme.muted
    val segments = buildList {
        add(MyMessageBundle.message("subagents.scope") to muted)
        if (running > 0) add(MyMessageBundle.message("subagents.stat.running", running) to muted)
        if (completed > 0) add(MyMessageBundle.message("subagents.stat.completed", completed) to muted)
        if (failed > 0) add(MyMessageBundle.message("subagents.stat.failed", failed) to DevEcoTheme.subagentFail)
    }
    val annotated = buildAnnotatedString {
        segments.forEachIndexed { index, segment ->
            if (index > 0) {
                withStyle(SpanStyle(color = muted)) { append(" · ") }
            }
            withStyle(SpanStyle(color = segment.second)) { append(segment.first) }
        }
    }
    Text(
        annotated,
        color = muted,
        fontSize = DevEcoTheme.loadingTextSize.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/**
 * One subagent row: three-state icon, title and status line. Clicking opens the
 * subagent details panel (the full transcript supersedes the old inline body
 * expansion); the same row renders the panel's list state.
 */
@Composable
internal fun SubagentRow(
    item: ConversationItem,
    onClick: (ConversationItem) -> Unit,
    stateOf: (ConversationItem) -> SubagentState = ::subagentStateOf,
    statusLine: (ConversationItem) -> String = ::subagentStatusLine,
) {
    val state = stateOf(item)
    Row(
        Modifier.fillMaxWidth()
            .clickable { onClick(item) }
            .padding(start = 16.dp),
        verticalAlignment = Alignment.Top,
    ) {
        SubagentIcon(state)
        Spacer(Modifier.width(8.dp))
        Column {
            Text(
                subagentCardTitle(item),
                color = DevEcoTheme.foreground,
                fontSize = DevEcoTheme.toolLabelSize.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                statusLine(item),
                color = subagentStateColor(state),
                fontSize = DevEcoTheme.loadingTextSize.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun SubagentIcon(state: SubagentState) {
    val name = when (state) {
        SubagentState.RUNNING -> "subagent-running"
        SubagentState.COMPLETED -> "subagent-success"
        SubagentState.FAILED -> "subagent-fail"
    }
    Icon(
        key = DevEcoIcons.iconKey(name),
        contentDescription = MyMessageBundle.message(
            when (state) {
                SubagentState.RUNNING -> "subagents.state.running"
                SubagentState.COMPLETED -> "subagents.state.completed"
                SubagentState.FAILED -> "subagents.state.failed"
            },
        ),
        modifier = Modifier.size(16.dp),
    )
}
