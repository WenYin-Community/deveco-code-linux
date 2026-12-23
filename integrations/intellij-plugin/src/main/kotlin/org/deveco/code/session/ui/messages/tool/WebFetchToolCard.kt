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
import org.deveco.code.session.ui.messages.tool.output.ToolPlainTextOutput
import org.deveco.code.session.ui.messages.tool.output.ToolTextOutput
import org.jetbrains.jewel.ui.component.Text

private fun toolString(rawInput: Any?, key: String): String? = (rawInput as? JsonObject)
    ?.get(key)
    ?.let { (it as? JsonPrimitive)?.contentOrNull }
    ?.takeIf { it.isNotBlank() }

internal class WebFetchToolModel(val item: ToolItem) {
    val callId: String get() = item.callId()
    val state: ToolCallState get() = item.toolCallState()
    val running: Boolean get() = state == ToolCallState.RUNNING
    val url: String? get() = toolString(item.rawInput(), "url")
    val text: String get() = item.outputText
    val presentation: ToolCallPresentation get() = item.toolCallPresentation()
}

@Composable
internal fun WebFetchToolCard(
    model: WebFetchToolModel,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    ToolCallCard(
        icon = model.presentation.icon,
        expanded = expanded,
        onToggle = onToggle,
        header = { WebFetchToolHeader(model, it) },
        hasContent = model.text.isNotBlank() || !model.running,
        content = { WebFetchContent(model.item.id, model.text) },
    )
}

@Composable
private fun WebFetchToolHeader(model: WebFetchToolModel, modifier: Modifier) {
    ToolCallPresentationLabel(model.presentation, modifier)
}

@Composable
private fun WebFetchContent(itemId: String, text: String) {
    ToolTextOutput(selectionItemId = itemId) {
        if (text.isBlank()) {
            Text(
                MyMessageBundle.message("message.noOutput"),
                color = DevEcoTheme.muted,
                fontSize = 12.sp,
            )
        } else {
            ToolPlainTextOutput(text)
        }
    }
}
