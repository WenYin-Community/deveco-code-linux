package org.deveco.code.session.ui.messages.tool

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.deveco.code.DevEcoTheme
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.model.conversation.callId
import org.deveco.code.session.model.conversation.outputText
import org.deveco.code.session.model.conversation.rawInput
import org.deveco.code.session.ui.messages.tool.output.ToolEmptyOutput
import org.deveco.code.session.ui.messages.tool.output.ToolPlainTextOutput
import org.deveco.code.session.ui.messages.tool.output.ToolTextOutput

internal class GrepToolModel(val item: ToolItem) {
    val callId: String get() = item.callId()
    val state: ToolCallState get() = item.toolCallState()
    val running: Boolean get() = state == ToolCallState.RUNNING
    val pattern: String?
        get() = (item.rawInput() as? JsonObject)
            ?.get("pattern")
            ?.let { (it as? JsonPrimitive)?.contentOrNull }
            ?.takeIf { it.isNotBlank() }
    val hit: String get() = item.outputText
    val presentation: ToolCallPresentation get() = item.toolCallPresentation()
}

@Composable
internal fun GrepToolCard(
    model: GrepToolModel,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    ToolCallCard(
        icon = model.presentation.icon,
        expanded = expanded,
        onToggle = onToggle,
        header = { GrepToolHeader(model, it) },
        hasContent = model.hit.isNotBlank() || !model.running,
        content = { GrepContent(model.item.id, model.hit) },
    )
}

@Composable
private fun GrepToolHeader(model: GrepToolModel, modifier: Modifier) {
    ToolCallPresentationLabel(model.presentation, modifier)
}

@Composable
private fun GrepContent(itemId: String, hit: String) {
    if (hit.isBlank()) {
        ToolEmptyOutput()
        return
    }
    ToolTextOutput(
        backgroundColor = DevEcoTheme.toolExecBg,
        borderColor = DevEcoTheme.toolExecBorder,
        selectionItemId = itemId,
    ) { ToolPlainTextOutput(hit) }
}
