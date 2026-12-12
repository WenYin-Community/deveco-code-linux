package org.deveco.code.session.ui

import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import org.deveco.code.session.SessionController
import org.deveco.code.session.model.ToolFileLocation
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.isCreditExhaustedItem
import org.deveco.code.session.ui.messages.AgentMessage
import org.deveco.code.session.ui.messages.CompactionDividerItem
import org.deveco.code.session.ui.messages.CreditExhaustedDivider
import org.deveco.code.session.ui.messages.SystemItem
import org.deveco.code.session.ui.messages.ThoughtItem
import org.deveco.code.session.ui.messages.UserMessage
import org.deveco.code.session.ui.messages.tool.ToolMessageItem

internal val LocalOpenChatSession = staticCompositionLocalOf<(String, String) -> Unit> { { _, _ -> } }

@Composable
internal fun SessionMessageItem(
    item: ConversationItem,
    card: Color,
    muted: Color,
    accent: Color,
    conversationBackground: Color,
    expandedThoughts: MutableMap<String, Boolean>,
    expandedTools: MutableMap<String, Boolean>,
    onOpenFile: (ToolFileLocation) -> Unit,
    preserveScroll: ((() -> Unit) -> Unit),
    onOpenUrl: (String) -> Unit = {},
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
        CreditExhaustedDivider(system.text.takeIf { system.creditExhausted && it.isNotBlank() }, muted)
        return
    }
    when (item) {
        is ConversationItem.User ->
            UserMessage(item, accent, conversationBackground, controller, onOverlayLift)

        is ConversationItem.Assistant.Text ->
            AgentMessage(item, onOpenUrl = onOpenUrl)

        is ConversationItem.Assistant.Thought ->
            ThoughtItem(
                item,
                muted,
                expandedThoughts,
                preserveScroll,
                showHeader,
                showTreeLine = !isChild,
                textOverride = textOverride,
                onOpenUrl = onOpenUrl,
            )

        is ConversationItem.Assistant.ToolItem ->
            ToolMessageItem(
                item = item,
                card = card,
                muted = muted,
                expandedTools = expandedTools,
                preserveScroll = preserveScroll,
                onOpenFile = onOpenFile,
                isChild = isChild,
                onOpenSubagentDetails = onOpenSubagentDetails?.let { open -> { open(item) } },
                onOpenUrl = onOpenUrl,
            )

        is ConversationItem.System -> SystemItem(
            item,
            card,
            muted,
            permission = controller?.permissionInteraction(item.id),
            onPermissionSelected = { optionId ->
                controller?.selectPermissionOption(item.id, optionId)
            },
        )
    }
}
