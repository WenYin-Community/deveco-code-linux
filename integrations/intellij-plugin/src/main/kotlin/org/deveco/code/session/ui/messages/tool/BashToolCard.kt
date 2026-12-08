package org.deveco.code.session.ui.messages.tool

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.sp
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.model.conversation.callId
import org.deveco.code.session.model.conversation.outputText
import org.deveco.code.session.model.conversation.rawInput
import org.deveco.code.session.ui.messages.tool.output.ToolTextOutput
import org.jetbrains.jewel.bridge.theme.retrieveEditorTextStyle
import org.jetbrains.jewel.ui.component.Text

private fun stripAnsiCodes(text: String): String {
    if (text.isEmpty()) return text
    val standard = Regex("\u001B\\[[0-9;?]*[A-Za-z]")
    val escaped = Regex("@[0-9;]*m")
    return text.replace(standard, "").replace(escaped, "")
}

private fun sanitizeToolOutput(text: String): String {
    if (text.isEmpty()) return text
    return text.split('\n').joinToString("\n") { line ->
        line.split('\r').lastOrNull { it.isNotBlank() } ?: ""
    }
}

internal class BashToolModel(private val item: ToolItem) {
    val callId: String get() = item.callId()
    val state: ToolCallState get() = item.toolCallState()
    val running: Boolean get() = state == ToolCallState.RUNNING
    val command: String?
        get() = (item.rawInput() as? JsonObject)
            ?.let { it["command"] ?: it["cmd"] }
            ?.let { (it as? JsonPrimitive)?.content }
            ?.takeIf { it.isNotBlank() }
    val output: String get() = sanitizeToolOutput(stripAnsiCodes(item.outputText))
}

@Composable
internal fun BashToolCard(
    model: BashToolModel,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    ToolCallCard(
        expanded = expanded,
        onToggle = onToggle,
        header = { BashToolHeader(model, it) },
        hasContent = model.output.isNotBlank() || !model.running,
        content = { BashToolContent(model.output) },
    )
}

@Composable
private fun BashToolHeader(model: BashToolModel, modifier: Modifier) {
    ToolCallStatusLabel(
        itemId = model.callId,
        state = model.state,
        runningLabel = { MyMessageBundle.message("command.running", it) },
        completedLabel = MyMessageBundle.message("command.ran"),
        failedLabel = MyMessageBundle.message("command.failed"),
        detail = model.command,
        modifier = modifier,
    )
}

@Composable
private fun BashToolContent(text: String) {
    val editorStyle = retrieveEditorTextStyle()
    ToolTextOutput(
        backgroundColor = DevEcoTheme.toolExecBg,
        borderColor = DevEcoTheme.toolExecBorder,
    ) {
        Text(
            text.ifBlank { MyMessageBundle.message("message.noOutput") },
            color = if (text.isBlank()) DevEcoTheme.muted else DevEcoTheme.toolExecFg,
            fontFamily = editorStyle.fontFamily,
            fontSize = editorStyle.fontSize,
            lineHeight = editorStyle.lineHeight,
        )
    }
}
