package org.deveco.code.session.ui.messages.tool

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import com.agentclientprotocol.model.ToolCallStatus
import org.deveco.code.acp.AcpToolInputParser
import org.deveco.code.session.model.ToolFileLocation
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.model.conversation.name
import org.deveco.code.session.model.conversation.rawInput
import org.deveco.code.session.model.conversation.rawOutput
import org.deveco.code.session.model.conversation.status

@Composable
internal fun ToolMessageItem(
    item: ToolItem,
    card: Color,
    muted: Color,
    expandedTools: MutableMap<String, Boolean>,
    preserveScroll: ((() -> Unit) -> Unit),
    onOpenFile: (ToolFileLocation) -> Unit,
    isChild: Boolean = false,
    onOpenSubagentDetails: (() -> Unit)? = null,
) {
    if (isChild) {
        ToolChildItem(item, onOpenFile)
        return
    }

    val running = item.status() == ToolCallStatus.PENDING ||
        item.status() == ToolCallStatus.IN_PROGRESS
    val failed = item.status() == ToolCallStatus.FAILED
    val chatSessionRef = AcpToolInputParser.chatSessionRef(item.rawInput(), item.rawOutput())
    if (chatSessionRef != null) {
        ChatSessionReadRow(item, chatSessionRef, muted, running, failed)
        return
    }
    if (isListChatSessionsTool(item)) {
        ChatSessionListRow(muted, running, failed)
        return
    }

    val expanded = expandedTools[item.id] ?: false
    val toolName = item.name()
    val toggle = {
        preserveScroll {
            expandedTools[item.id] = !expanded
        }
    }

    when (toolName?.lowercase()) {
        "read" -> ReadToolCard(remember(item.id) { ReadToolModel(item) }, onOpenFile)
        "edit" -> EditToolCard(remember(item.id) { EditToolModel(item) }, onOpenFile)
        "apply_patch", "patch" ->
            ApplyPatchToolCard(remember(item.id) { EditToolModel(item) }, expanded, toggle, onOpenFile)
        "write" -> WriteToolCard(remember(item.id) { WriteToolModel(item) }, onOpenFile)
        "bash", "shell", "pwsh", "powershell", "cmd" ->
            BashToolCard(remember(item.id) { BashToolModel(item) }, expanded, toggle)
        "grep" -> GrepToolCard(remember(item.id) { GrepToolModel(item) }, expanded, toggle)
        "glob" -> GlobToolCard(remember(item.id) { GlobToolModel(item) }, expanded, toggle, onOpenFile)
        "task" ->
            SubagentToolCard(remember(item.id) { SubagentToolModel(item) }, expanded, toggle, onOpenSubagentDetails)
        "webfetch" -> WebFetchToolCard(remember(item.id) { WebFetchToolModel(item) }, expanded, toggle)
        "switch_cwd" -> SwitchCwdToolCard(remember(item.id) { SwitchCwdToolModel(item) }, expanded, toggle)
        "question", "ask" -> QuestionToolCard(remember(item.id) { QuestionToolModel(item) }, expanded, toggle)
        else ->
            GenericToolCard(
                remember(item.id) { GenericToolModel(item, toolName) },
                expanded,
                toggle,
            )
    }
}
