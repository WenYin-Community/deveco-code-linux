package org.deveco.code.session.ui

import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import org.deveco.code.session.SessionController
import org.deveco.code.session.model.PermissionChoice
import org.deveco.code.session.model.ToolFileLocation
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.isCreditExhaustedItem
import org.deveco.code.session.ui.messages.AgentMessage
import org.deveco.code.session.ui.messages.CompactionDividerItem
import org.deveco.code.session.ui.messages.CreditExhaustedItem
import org.deveco.code.session.ui.messages.SystemItem
import org.deveco.code.session.ui.messages.ThoughtItem
import org.deveco.code.session.ui.messages.ToolItem
import org.deveco.code.session.ui.messages.UserMessage

@Composable
internal fun SessionMessageItem(
    item: ConversationItem,
    card: Color,
    muted: Color,
    accent: Color,
    conversationBackground: Color,
    expandedThoughts: MutableMap<String, Boolean>,
    expandedTools: MutableMap<String, Boolean>,
    permissionChoices: Map<String, List<PermissionChoice>>,
    permissionResults: Map<String, String> = emptyMap(),
    permissionDeniedIds: Set<String> = emptySet(),
    onOpenFile: (ToolFileLocation) -> Unit,
    preserveScroll: ((() -> Unit) -> Unit),
    controller: SessionController? = null,
    children: List<ConversationItem> = emptyList(),
    showHeader: Boolean = true,
    isChild: Boolean = false,
    textOverride: String? = null,
    onOverlayLift: ((Boolean) -> Unit)? = null,
    onOpenSubagentDetails: ((ConversationItem) -> Unit)? = null,
) {
    if (item is ConversationItem.System && item.compactionDivider) {
        CompactionDividerItem(muted)
        return
    }
    if (isCreditExhaustedItem(item)) {
        val system = item as ConversationItem.System
        CreditExhaustedItem(controller, system.text.takeIf { system.creditExhausted && it.isNotBlank() })
        return
    }
    when (item) {
        is ConversationItem.User ->
            UserMessage(item, accent, conversationBackground, controller, onOverlayLift)

        is ConversationItem.Assistant.Text ->
            AgentMessage(item)

        is ConversationItem.Assistant.Thought ->
            ThoughtItem(
                item,
                muted,
                expandedThoughts,
                preserveScroll,
                showHeader,
                showTreeLine = !isChild,
                textOverride = textOverride,
            )

        is ConversationItem.Assistant.ToolItem ->
            ToolItem(
                item = item,
                card = card,
                muted = muted,
                expandedTools = expandedTools,
                preserveScroll = preserveScroll,
                onOpenFile = onOpenFile,
                children = children.mapNotNull { it as? ConversationItem.Assistant.ToolItem },
                isChild = isChild,
                onOpenSubagentDetails = onOpenSubagentDetails,
            )

        is ConversationItem.System -> SystemItem(
            item,
            card,
            muted,
            permissionChoices[item.id],
            permissionResults[item.id],
            permissionDenied = item.id in permissionDeniedIds,
        )
    }
}
