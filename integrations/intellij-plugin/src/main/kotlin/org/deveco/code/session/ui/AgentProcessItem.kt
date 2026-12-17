package org.deveco.code.session.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.intellij.openapi.diagnostic.Logger
import java.util.concurrent.atomic.AtomicLong
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.model.conversation.AssistantContentState
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.ConversationRow
import org.deveco.code.session.model.conversation.IndexedMessageGroup
import org.deveco.code.session.model.conversation.MessageGroup
import org.deveco.code.session.model.SESSION_FIND_ACTIVITY_HEADER_RUN
import org.deveco.code.session.ui.findHighlightedText
import org.deveco.code.session.ui.findHitReveal
import org.deveco.code.session.ui.messages.tool.ToolCallExpander
import org.deveco.code.session.ui.messages.tool.ToolCallPresentation
import org.deveco.code.session.ui.messages.tool.ToolCallPresentationLabel
import org.deveco.code.session.ui.messages.tool.ToolCallState
import org.deveco.code.session.ui.messages.tool.toolCallState
import org.deveco.code.session.ui.messages.tool.toolCallPresentation
import org.deveco.code.session.ui.messages.tool.toolCallStatusStyle
import org.deveco.code.session.ui.messages.headerText
import org.jetbrains.jewel.ui.component.Text

private val log = Logger.getInstance("org.deveco.code.session.ui.AgentProcessItem")

internal val AgentProcessBottomPadding = 4.dp

internal sealed interface AgentProcessSection {
    data class Group(val group: IndexedMessageGroup) : AgentProcessSection
    data class Batch(val groups: List<IndexedMessageGroup>) : AgentProcessSection
}

internal data class AgentSlotPlacement(
    val inline: List<IndexedMessageGroup>,
    val afterFold: List<IndexedMessageGroup>,
)

internal data class ConversationRowReveal(
    val expandRow: Boolean,
    val batchKey: String? = null,
)

internal fun activitySlotPlacement(
    groups: List<IndexedMessageGroup>,
    expanded: Boolean,
): AgentSlotPlacement =
    if (expanded) {
        AgentSlotPlacement(inline = groups, afterFold = emptyList())
    } else {
        AgentSlotPlacement(inline = emptyList(), afterFold = groups)
    }

internal fun conversationRowReveal(
    row: ConversationRow,
    groupIndex: Int,
): ConversationRowReveal = when (row) {
    is ConversationRow.Item -> ConversationRowReveal(expandRow = false)
    is ConversationRow.Activity -> ConversationRowReveal(
        expandRow = row.groups.any { it.index == groupIndex },
    )

    is ConversationRow.Process -> {
        if (groupIndex in row.finalBodyIndices) {
            ConversationRowReveal(expandRow = false)
        } else {
            val batch = agentProcessSections(row.activityGroups)
                .filterIsInstance<AgentProcessSection.Batch>()
                .firstOrNull { section -> section.groups.any { it.index == groupIndex } }
            ConversationRowReveal(
                expandRow = row.activityGroups.any { it.index == groupIndex },
                batchKey = batch?.let { activityBatchKey(it.groups) },
            )
        }
    }
}

internal fun agentProcessSections(groups: List<IndexedMessageGroup>): List<AgentProcessSection> {
    val sections = mutableListOf<AgentProcessSection>()
    var batch = mutableListOf<IndexedMessageGroup>()

    fun flushBatch() {
        if (batch.isEmpty()) return
        sections += AgentProcessSection.Batch(batch.toList())
        batch = mutableListOf()
    }

    groups.forEach { indexed ->
        val item = indexed.group.parent
        if (item is ConversationItem.Assistant.Text) {
            flushBatch()
            sections += AgentProcessSection.Group(indexed)
            return@forEach
        }
        batch += indexed
    }
    flushBatch()
    return sections
}

internal fun processHasVisibleActivity(groups: List<IndexedMessageGroup>): Boolean = groups.any { indexed ->
    val parent = indexed.group.parent
    when (parent) {
        is ConversationItem.Assistant.Thought,
        is ConversationItem.Assistant.ToolItem,
        -> true

        is ConversationItem.Assistant.Text -> parent.text.isNotBlank()

        is ConversationItem.System -> parent.text.isNotBlank()

        is ConversationItem.User -> true
    } || indexed.group.children.any { child ->
        child is ConversationItem.Assistant.Thought ||
            child is ConversationItem.Assistant.ToolItem ||
            child.text.isNotBlank()
    }
}

internal fun activityBatchKey(groups: List<IndexedMessageGroup>): String =
    "activity-batch:${groups.first().group.parent.id}"

internal sealed interface ActivityHeaderPresentation {
    data class RunningTool(val presentation: ToolCallPresentation) : ActivityHeaderPresentation
    data class RunningThought(val text: String) : ActivityHeaderPresentation
    data class Summary(val toolCount: Int, val thoughtCount: Int) : ActivityHeaderPresentation
}

@Composable
internal fun AgentProcessItem(
    header: @Composable RowScope.() -> Unit,
    expanded: Boolean,
    muted: Color,
    onToggle: () -> Unit,
    debugItemCount: Int,
    content: @Composable () -> Unit,
) {
    AgentFoldItem(
        header = header,
        expanded = expanded,
        muted = muted,
        onToggle = onToggle,
        expandKey = "session.process.expand",
        collapseKey = "session.process.collapse",
        debugLabel = "process",
        debugItemCount = debugItemCount,
        content = content,
    )
}

@Composable
internal fun ActivityBatchItem(
    header: @Composable RowScope.() -> Unit,
    expanded: Boolean,
    muted: Color,
    onToggle: () -> Unit,
    debugItemCount: Int,
    content: @Composable () -> Unit,
) {
    AgentFoldItem(
        header = header,
        expanded = expanded,
        muted = muted,
        onToggle = onToggle,
        expandKey = "session.process.activity.expand",
        collapseKey = "session.process.activity.collapse",
        debugLabel = "activity",
        debugItemCount = debugItemCount,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .drawTreeLine()
                .padding(start = 20.dp),
        ) {
            content()
        }
    }
}

@Composable
internal fun ActivityBatchItem(
    groups: List<IndexedMessageGroup>,
    expanded: Boolean,
    muted: Color,
    onToggle: () -> Unit,
    debugItemCount: Int,
    findItemId: String? = null,
    content: @Composable () -> Unit,
) {
    // ToolItem state and raw input mutate in place, so this derived presentation
    // must be read on every composition rather than cached by groups identity.
    val headerPresentation = activityBatchHeaderPresentation(groups)
    ActivityBatchItem(
        header = {
            val headerContent: @Composable () -> Unit = {
                ActivityBatchHeader(
                    presentation = headerPresentation,
                    muted = muted,
                    findRunKey = SESSION_FIND_ACTIVITY_HEADER_RUN,
                )
            }
            if (findItemId != null) {
                ProvideSessionFindItem(findItemId, headerContent)
            } else {
                headerContent()
            }
        },
        expanded = expanded,
        muted = muted,
        onToggle = onToggle,
        debugItemCount = debugItemCount,
        content = content,
    )
}

@Composable
internal fun RowScope.AgentProcessTextHeader(
    text: String,
    color: Color,
) {
    AgentFoldTextHeader(
        text = text,
        color = color,
        style = TextStyle(fontSize = 11.sp, fontFamily = FontFamily.Monospace),
    )
}

@Composable
private fun AgentFoldItem(
    header: @Composable RowScope.() -> Unit,
    expanded: Boolean,
    muted: Color,
    onToggle: () -> Unit,
    expandKey: String,
    collapseKey: String,
    debugLabel: String,
    debugItemCount: Int,
    content: @Composable () -> Unit,
) {
    val description = MyMessageBundle.message(
        if (expanded) collapseKey else expandKey,
    )
    val toggleStartedAt = remember { AtomicLong(0) }
    val toggle = {
        toggleStartedAt.set(System.nanoTime())
        onToggle()
    }
    SideEffect {
        val startedAt = toggleStartedAt.getAndSet(0)
        if (startedAt > 0) {
            log.debug(
                "fold toggle kind=$debugLabel expanded=$expanded items=$debugItemCount " +
                    "ms=${(System.nanoTime() - startedAt) / 1_000_000}",
            )
        }
    }
    Column(Modifier.fillMaxWidth()) {
        DisableSelection {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(4.dp))
                    .focusable()
                    .pointerHoverIcon(PointerIcon.Default)
                    .semantics {
                        role = Role.Button
                        contentDescription = description
                    }
                    .onPreviewKeyEvent { event ->
                        if (event.type == KeyEventType.KeyDown &&
                            (event.key == Key.Enter || event.key == Key.Spacebar)
                        ) {
                            toggle()
                            true
                        } else {
                            false
                        }
                    }
                    .clickable(onClick = toggle),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(14.dp), contentAlignment = Alignment.Center) {
                    ToolCallExpander(
                        expanded = expanded,
                        contentDescription = description,
                        modifier = Modifier.size(12.dp),
                    )
                }
                Spacer(Modifier.width(7.dp))
                header()
            }
        }
        if (expanded) {
            Spacer(Modifier.height(AgentProcessBottomPadding))
            content()
        }
    }
}

@Composable
private fun RowScope.ActivityBatchHeader(
    presentation: ActivityHeaderPresentation,
    muted: Color,
    findRunKey: String?,
) {
    when (presentation) {
        is ActivityHeaderPresentation.RunningTool -> ToolCallPresentationLabel(
            presentation = presentation.presentation,
            modifier = Modifier.weight(1f),
            style = toolCallStatusStyle().copy(color = muted),
            detailFindRunKey = findRunKey,
        )

        is ActivityHeaderPresentation.RunningThought -> AgentFoldTextHeader(
            text = presentation.text,
            color = muted,
            style = toolCallStatusStyle().copy(color = muted),
            findRunKey = findRunKey,
        )

        is ActivityHeaderPresentation.Summary -> AgentFoldTextHeader(
            text = presentation.text(),
            color = muted,
            style = toolCallStatusStyle().copy(color = muted),
            findRunKey = findRunKey,
        )
    }
}

@Composable
private fun RowScope.AgentFoldTextHeader(
    text: String,
    color: Color,
    style: TextStyle,
    findRunKey: String? = null,
) {
    Text(
        text = if (findRunKey != null) findHighlightedText(text, findRunKey) else AnnotatedString(text),
        color = color,
        style = style,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .weight(1f)
            .then(if (findRunKey != null) Modifier.findHitReveal(findRunKey) else Modifier),
    )
}

internal fun activityBatchHeaderPresentation(
    groups: List<IndexedMessageGroup>,
): ActivityHeaderPresentation {
    val items = groups.flatMap { listOf(it.group.parent) + it.group.children }
    val active = items.asReversed().firstOrNull { item ->
        when (item) {
            is ConversationItem.Assistant.Thought ->
                item.state is AssistantContentState.Streaming

            is ConversationItem.Assistant.ToolItem ->
                item.toolCallState() == ToolCallState.RUNNING

            else -> false
        }
    }
    when (active) {
        is ConversationItem.Assistant.ToolItem ->
            return ActivityHeaderPresentation.RunningTool(active.toolCallPresentation())

        is ConversationItem.Assistant.Thought -> {
            return ActivityHeaderPresentation.RunningThought(active.headerText())
        }

        else -> Unit
    }

    return ActivityHeaderPresentation.Summary(
        toolCount = items.count { it is ConversationItem.Assistant.ToolItem },
        thoughtCount = items.count { it is ConversationItem.Assistant.Thought },
    )
}

internal fun ActivityHeaderPresentation.text(): String = when (this) {
    is ActivityHeaderPresentation.RunningTool -> presentation.displayText()
    is ActivityHeaderPresentation.RunningThought -> text
    is ActivityHeaderPresentation.Summary -> when {
        toolCount > 0 && thoughtCount > 0 -> MyMessageBundle.message(
            "session.process.activity.mixed",
            toolCount,
            thoughtCount,
        )

        toolCount > 0 -> MyMessageBundle.message("session.process.tools", toolCount)
        thoughtCount > 0 -> MyMessageBundle.message("session.process.thoughts", thoughtCount)
        else -> MyMessageBundle.message("session.process.activity")
    }
}

internal fun activityBatchHeaderText(groups: List<IndexedMessageGroup>): String {
    return activityBatchHeaderPresentation(groups).text()
}

/** The part of a batch header that carries [SESSION_FIND_ACTIVITY_HEADER_RUN]. */
internal fun ActivityHeaderPresentation.findRunText(): String? = when (this) {
    is ActivityHeaderPresentation.RunningTool -> presentation.detail?.takeIf { it.isNotBlank() }
    is ActivityHeaderPresentation.RunningThought -> text.takeIf { it.isNotBlank() }
    is ActivityHeaderPresentation.Summary -> text()
}

internal fun processHeaderText(items: List<ConversationItem>): String {
    val current = items.asReversed().firstOrNull {
        it is ConversationItem.Assistant.Thought || it is ConversationItem.Assistant.ToolItem
    } ?: return MyMessageBundle.message("message.thinking")
    return when (current) {
        is ConversationItem.Assistant.Thought -> current.headerText()

        is ConversationItem.Assistant.ToolItem -> current.toolCallPresentation().displayText()
        else -> MyMessageBundle.message("message.thinking")
    }
}

internal fun processActiveText(items: List<ConversationItem>): String? {
    val groups = items.mapIndexed { index, item ->
        IndexedMessageGroup(index, MessageGroup(item))
    }
    return activityBatchHeaderPresentation(groups)
        .takeUnless { it is ActivityHeaderPresentation.Summary }
        ?.text()
}
