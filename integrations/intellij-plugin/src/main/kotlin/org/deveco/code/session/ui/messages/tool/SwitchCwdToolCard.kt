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
import org.deveco.code.session.ui.findHighlightedText
import org.deveco.code.session.ui.findHitReveal
import org.deveco.code.session.ui.rememberFindHitLayout
import org.deveco.code.session.ui.selection.selectionIdentityBlock
import org.deveco.code.session.ui.selection.toolOutputKey
import org.deveco.code.session.model.SESSION_FIND_TOOL_BODY_RUN
import org.jetbrains.jewel.ui.component.Text

internal class SwitchCwdToolModel(val item: ToolItem) {
    val callId: String get() = item.callId()
    val state: ToolCallState get() = item.toolCallState()
    val running: Boolean get() = state == ToolCallState.RUNNING
    val target: String?
        get() = (item.rawInput() as? JsonObject)
            ?.get("project_path")
            ?.let { (it as? JsonPrimitive)?.contentOrNull }
            ?.takeIf { it.isNotBlank() }
    val text: String get() = item.outputText
    val presentation: ToolCallPresentation get() = item.toolCallPresentation()
}

@Composable
internal fun SwitchCwdToolCard(
    model: SwitchCwdToolModel,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    ToolCallCard(
        icon = model.presentation.icon,
        expanded = expanded,
        onToggle = onToggle,
        header = { SwitchCwdToolHeader(model, it) },
        hasContent = model.text.isNotBlank() || !model.running,
        content = { SwitchCwdContent(model.item.id, model.text) },
    )
}

@Composable
private fun SwitchCwdToolHeader(model: SwitchCwdToolModel, modifier: Modifier) {
    ToolCallPresentationLabel(model.presentation, modifier)
}

@Composable
private fun SwitchCwdContent(itemId: String, text: String) {
    ToolTextOutput(selectionItemId = itemId) {
        val hitLayout = rememberFindHitLayout()
        Text(
            findHighlightedText(text.ifBlank { MyMessageBundle.message("message.noOutput") }, SESSION_FIND_TOOL_BODY_RUN),
            color = if (text.isBlank()) DevEcoTheme.muted else DevEcoTheme.foreground,
            fontSize = 13.sp,
            lineHeight = 18.sp,
            onTextLayout = { hitLayout.value = it },
            modifier = Modifier
                .selectionIdentityBlock(toolOutputKey(itemId), hitLayout, text, viewportKey = itemId)
                .findHitReveal(SESSION_FIND_TOOL_BODY_RUN, hitLayout),
        )
    }
}
