package org.deveco.code.session.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import org.deveco.code.DevEcoTheme
import org.deveco.code.session.SessionController
import org.deveco.code.session.model.ToolFileLocation
import org.deveco.code.session.model.subagentDisplayState
import org.deveco.code.session.model.subagentOrdinal
import org.deveco.code.session.model.subagentStartedAt
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.ConversationThread
import org.deveco.code.session.model.conversation.MessageGroup
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.ui.messages.SubagentsGroup

private val TREE_INDENT_DP = 20

@Composable
internal fun ConversationGroupBody(
    group: MessageGroup,
    ownerThread: ConversationThread,
    card: Color,
    muted: Color,
    accent: Color,
    conversationBackground: Color,
    expandedThoughts: MutableMap<String, Boolean>,
    expandedTools: MutableMap<String, Boolean>,
    onOpenFile: (ToolFileLocation) -> Unit,
    preserveScroll: ((() -> Unit) -> Unit),
    onOpenUrl: (String) -> Unit,
    controller: SessionController? = null,
    onOverlayLift: ((Boolean) -> Unit)? = null,
    onOpenSubagentDetails: (ConversationItem) -> Unit = {},
) {
    val separateChildren = if (group.parent is ConversationItem.Assistant.Thought) {
        emptyList()
    } else {
        group.children
    }
    val parentRendersNothing by remember(group) {
        derivedStateOf {
            val parent = group.parent
            parent is ConversationItem.Assistant.Text && parent.text.isBlank()
        }
    }
    val promotedChildren by remember(group) {
        derivedStateOf {
            if (parentRendersNothing) group.children else emptyList()
        }
    }
    val isParentExpanded = when (group.parent) {
        is ConversationItem.Assistant.Thought -> expandedThoughts[group.parent.id] ?: false
        is ToolItem -> expandedTools[group.parent.id] ?: false
        else -> true
    }
    val showsChildren = isParentExpanded && separateChildren.isNotEmpty()
    val subagentMembers = if (group.parent.toolCall() is ConversationItem.Assistant.ToolItem.Subagent) {
        listOf(group.parent) + group.children.filter {
            it.toolCall() is ConversationItem.Assistant.ToolItem.Subagent
        }
    } else {
        emptyList()
    }
    val groupKey = "subagents:${group.parent.id}"

    // Every nested card inherits the group whose item ID owns its find hits.
    ProvideSessionFindItem(group.parent.id) {
        when {
        subagentMembers.isNotEmpty() -> SubagentsGroup(
            members = subagentMembers,
            expandedTools = expandedTools,
            onToggle = { newExpanded ->
                preserveScroll { expandedTools[groupKey] = newExpanded }
            },
            onOpenDetails = {
                onOpenSubagentDetails(it)
            },
            stateOf = ownerThread::subagentDisplayState,
            ordinalOf = ownerThread::subagentOrdinal,
            startedAt = ownerThread::subagentStartedAt,
        )

        parentRendersNothing -> promotedChildren.forEachIndexed { childIndex, child ->
            if (childIndex > 0) {
                Spacer(Modifier.height((DevEcoTheme.nodeGap + 2 * DevEcoTheme.nodePadding).dp))
            }
            SessionMessageItem(
                child,
                card,
                muted,
                accent,
                conversationBackground,
                expandedThoughts,
                expandedTools,
                onOpenFile,
                preserveScroll,
                onOpenUrl = onOpenUrl,
                controller = controller,
                onOpenSubagentDetails = onOpenSubagentDetails,
            )
        }

        separateChildren.isNotEmpty() -> {
            val hasTreeLine = group.parent is ToolItem ||
                group.parent is ConversationItem.Assistant.Thought
            Column(Modifier.fillMaxWidth()) {
                SessionMessageItem(
                    group.parent,
                    card,
                    muted,
                    accent,
                    conversationBackground,
                    expandedThoughts,
                    expandedTools,
                    onOpenFile,
                    preserveScroll,
                    onOpenUrl = onOpenUrl,
                    controller = controller,
                    textOverride = group.displayText,
                    onOverlayLift = onOverlayLift,
                    onOpenSubagentDetails = onOpenSubagentDetails,
                )
                if (showsChildren) {
                    Spacer(Modifier.height((DevEcoTheme.nodeGap + DevEcoTheme.nodePadding).dp))
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .then(
                                if (hasTreeLine) Modifier.drawTreeLine() else Modifier,
                            ),
                    ) {
                        separateChildren.forEachIndexed { childIndex, child ->
                            if (childIndex > 0) Spacer(Modifier.height(DevEcoTheme.nodeGap.dp))
                            GroupedChildItem(
                                item = child,
                                parentIsTool = group.parent is ToolItem,
                                card = card,
                                muted = muted,
                                accent = accent,
                                conversationBackground = conversationBackground,
                                expandedThoughts = expandedThoughts,
                                expandedTools = expandedTools,
                                onOpenFile = onOpenFile,
                                preserveScroll = preserveScroll,
                                onOpenUrl = onOpenUrl,
                                controller = controller,
                            )
                        }
                    }
                }
            }
        }

            else -> SessionMessageItem(
                group.parent,
                card,
                muted,
                accent,
                conversationBackground,
                expandedThoughts,
                expandedTools,
                onOpenFile,
                preserveScroll,
                onOpenUrl = onOpenUrl,
                controller = controller,
                textOverride = group.displayText,
                onOverlayLift = onOverlayLift,
                onOpenSubagentDetails = onOpenSubagentDetails,
            )
        }
    }
}

@Composable
private fun GroupedChildItem(
    item: ConversationItem,
    parentIsTool: Boolean,
    card: Color,
    muted: Color,
    accent: Color,
    conversationBackground: Color,
    expandedThoughts: MutableMap<String, Boolean>,
    expandedTools: MutableMap<String, Boolean>,
    onOpenFile: (ToolFileLocation) -> Unit,
    preserveScroll: ((() -> Unit) -> Unit),
    onOpenUrl: (String) -> Unit,
    controller: SessionController? = null,
) {
    val isThought = item is ConversationItem.Assistant.Thought
    val shouldIndent = !isThought && parentIsTool

    if (isThought) {
        Box(
            Modifier
                .fillMaxWidth()
                .padding(vertical = DevEcoTheme.nodePadding.dp),
        ) {
            SessionMessageItem(
                item,
                card,
                muted,
                accent,
                conversationBackground,
                expandedThoughts,
                expandedTools,
                onOpenFile,
                preserveScroll,
                onOpenUrl,
                controller = controller,
                showHeader = false,
                isChild = true,
            )
        }
        return
    }

    if (shouldIndent) {
        Row(Modifier.fillMaxWidth()) {
            Spacer(Modifier.width(TREE_INDENT_DP.dp))
            Box(
                Modifier
                    .weight(1f)
                    .padding(vertical = DevEcoTheme.nodePadding.dp),
            ) {
                SessionMessageItem(
                    item,
                    card,
                    muted,
                    accent,
                    conversationBackground,
                    expandedThoughts,
                    expandedTools,
                    onOpenFile,
                    preserveScroll,
                    onOpenUrl,
                    controller = controller,
                    showHeader = true,
                    isChild = true,
                )
            }
        }
        return
    }

    Box(
        Modifier
            .fillMaxWidth()
            .padding(vertical = DevEcoTheme.nodePadding.dp),
    ) {
        SessionMessageItem(
            item,
            card,
            muted,
            accent,
            conversationBackground,
            expandedThoughts,
            expandedTools,
            onOpenFile,
            preserveScroll,
            onOpenUrl,
            controller = controller,
            showHeader = true,
            isChild = true,
        )
    }
}
