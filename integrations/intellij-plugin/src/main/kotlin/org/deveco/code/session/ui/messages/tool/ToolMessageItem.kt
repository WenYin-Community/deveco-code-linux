package org.deveco.code.session.ui.messages.tool

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import org.deveco.code.session.model.ToolFileLocation
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.model.conversation.name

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
    onOpenUrl: (String) -> Unit = {},
) {
    if (isChild) {
        ToolChildItem(item, onOpenFile)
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
        "grep" -> GrepToolCard(remember(item.id) { GrepToolModel(item) }, expanded, toggle, onOpenUrl)
        "glob" -> GlobToolCard(remember(item.id) { GlobToolModel(item) }, expanded, toggle, onOpenFile)
        "task" ->
            SubagentToolCard(remember(item.id) { SubagentToolModel(item) }, expanded, toggle, onOpenUrl, onOpenSubagentDetails)
        "webfetch" -> WebFetchToolCard(remember(item.id) { WebFetchToolModel(item) }, expanded, toggle, onOpenUrl)
        "switch_cwd" -> SwitchCwdToolCard(remember(item.id) { SwitchCwdToolModel(item) }, expanded, toggle)
        else ->
            GenericToolCard(
                remember(item.id) { GenericToolModel(item, toolName) },
                expanded,
                toggle,
                onOpenUrl,
            )
    }
}
