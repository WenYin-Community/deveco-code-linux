package org.deveco.code.session.ui.messages.tool

import androidx.compose.foundation.layout.fillMaxWidth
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
import org.deveco.code.session.ui.messages.MarkdownWithCodeBlocks
import org.deveco.code.session.ui.messages.tool.output.ToolTextOutput
import org.jetbrains.jewel.ui.component.Text

private fun toolString(rawInput: Any?, key: String): String? = (rawInput as? JsonObject)
    ?.get(key)
    ?.let { (it as? JsonPrimitive)?.contentOrNull }
    ?.takeIf { it.isNotBlank() }

internal class WebFetchToolModel(private val item: ToolItem) {
    val callId: String get() = item.callId()
    val state: ToolCallState get() = item.toolCallState()
    val running: Boolean get() = state == ToolCallState.RUNNING
    val url: String? get() = toolString(item.rawInput(), "url")
    val markdown: Boolean get() = toolString(item.rawInput(), "format") == "markdown"
    val text: String get() = item.outputText
}

@Composable
internal fun WebFetchToolCard(
    model: WebFetchToolModel,
    expanded: Boolean,
    onToggle: () -> Unit,
    onOpenUrl: (String) -> Unit,
) {
    ToolCallCard(
        expanded = expanded,
        onToggle = onToggle,
        header = { WebFetchToolHeader(model, it) },
        hasContent = model.text.isNotBlank() || !model.running,
        content = { WebFetchContent(model.text, model.markdown, onOpenUrl) },
    )
}

@Composable
private fun WebFetchToolHeader(model: WebFetchToolModel, modifier: Modifier) {
    ToolCallStatusLabel(
        itemId = model.callId,
        state = model.state,
        runningLabel = { MyMessageBundle.message("fetch.running", it) },
        completedLabel = MyMessageBundle.message("fetch.ran"),
        failedLabel = MyMessageBundle.message("fetch.failed"),
        detail = model.url,
        modifier = modifier,
    )
}

@Composable
private fun WebFetchContent(text: String, markdown: Boolean, onOpenUrl: (String) -> Unit) {
    ToolTextOutput {
        if (text.isBlank()) {
            Text(
                MyMessageBundle.message("message.noOutput"),
                color = DevEcoTheme.muted,
                fontSize = 12.sp,
            )
        } else if (markdown) {
            MarkdownWithCodeBlocks(text = text, modifier = Modifier.fillMaxWidth(), onUrlClick = onOpenUrl)
        } else {
            Text(
                text,
                color = DevEcoTheme.foreground,
                fontSize = 13.sp,
                lineHeight = 18.sp,
            )
        }
    }
}
