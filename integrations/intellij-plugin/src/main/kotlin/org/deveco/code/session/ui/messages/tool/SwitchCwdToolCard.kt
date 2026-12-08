package org.deveco.code.session.ui.messages.tool

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.sp
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.model.conversation.callId
import org.deveco.code.session.model.conversation.outputText
import org.deveco.code.session.model.conversation.rawInput
import org.deveco.code.session.ui.messages.tool.output.ToolTextOutput
import org.jetbrains.jewel.ui.component.Text

internal class SwitchCwdToolModel(private val item: ToolItem) {
    val callId: String get() = item.callId()
    val state: ToolCallState get() = item.toolCallState()
    val running: Boolean get() = state == ToolCallState.RUNNING
    val target: String?
        get() = (item.rawInput() as? JsonObject)
            ?.get("project_path")
            ?.let { (it as? JsonPrimitive)?.contentOrNull }
            ?.takeIf { it.isNotBlank() }
    val text: String get() = item.outputText
}

@Composable
internal fun SwitchCwdToolCard(
    model: SwitchCwdToolModel,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    ToolCallCard(
        expanded = expanded,
        onToggle = onToggle,
        header = { SwitchCwdToolHeader(model, it) },
        hasContent = model.text.isNotBlank() || !model.running,
        content = { SwitchCwdContent(model.text) },
    )
}

@Composable
private fun SwitchCwdToolHeader(model: SwitchCwdToolModel, modifier: Modifier) {
    ToolCallStatusLabel(
        itemId = model.callId,
        state = model.state,
        runningLabel = { MyMessageBundle.message("switchcwd.running", it) },
        completedLabel = MyMessageBundle.message("switchcwd.ran"),
        failedLabel = MyMessageBundle.message("switchcwd.failed"),
        detail = model.target,
        modifier = modifier,
    )
}

@Composable
private fun SwitchCwdContent(text: String) {
    ToolTextOutput {
        Text(
            text.ifBlank { MyMessageBundle.message("message.noOutput") },
            color = if (text.isBlank()) DevEcoTheme.muted else DevEcoTheme.foreground,
            fontSize = 13.sp,
            lineHeight = 18.sp,
        )
    }
}
