package org.deveco.code.session.ui.messages.tool

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.sp
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.deveco.code.DevEcoTheme
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.model.conversation.callId
import org.deveco.code.session.model.conversation.outputText
import org.deveco.code.session.model.conversation.rawOutput
import org.deveco.code.session.ui.messages.MarkdownWithCodeBlocks
import org.deveco.code.session.ui.messages.tool.output.ToolEmptyOutput
import org.deveco.code.session.ui.messages.tool.output.ToolTextOutput
import org.jetbrains.jewel.ui.component.Text

internal class GenericToolModel(
    private val item: ToolItem,
    private val toolName: String?,
) {
    val callId: String get() = item.callId()
    val state: ToolCallState get() = item.toolCallState()
    val running: Boolean get() = state == ToolCallState.RUNNING
    val name: String
        get() = toolName?.takeIf { it.isNotBlank() }
            ?: item.native.title
    val output: String get() = genericOutput(item.outputText, item.rawOutput())
}

private data class StructuredGenericOutput(
    val text: String?,
    val extras: JsonObject?,
)

private fun genericOutput(content: String, rawOutput: JsonElement?): String {
    val structured = structuredGenericOutput(rawOutput)
    val base = content.trim().takeIf { it.isNotBlank() } ?: structured.text
    val extras = structured.extras?.toString()
    return when {
        base != null && extras != null -> "$base\n\n$extras"
        base != null -> base
        extras != null -> extras
        else -> rawOutput?.toString()?.takeUnless { it == "{}" }.orEmpty()
    }.trim()
}

private fun structuredGenericOutput(rawOutput: JsonElement?): StructuredGenericOutput {
    if (rawOutput !is JsonObject) return StructuredGenericOutput(rawOutput?.toolText(), null)
    val state = rawOutput["state"] as? JsonObject
    val text = (rawOutput["output"] ?: state?.get("output"))?.toolText()
    val extras = rawOutput.toMutableMap().apply {
        remove("output")
        if (state != null) {
            val stateExtras = state.toMutableMap().apply { remove("output") }
            if (stateExtras.isEmpty()) remove("state") else put("state", JsonObject(stateExtras))
        }
    }
    return StructuredGenericOutput(
        text = text,
        extras = JsonObject(extras).takeIf { it.isNotEmpty() },
    )
}

private fun JsonElement.toolText(): String = when (this) {
    is JsonPrimitive -> contentOrNull.orEmpty()
    else -> toString()
}

@Composable
internal fun GenericToolCard(
    model: GenericToolModel,
    expanded: Boolean,
    onToggle: () -> Unit,
    onOpenUrl: (String) -> Unit,
) {
    ToolCallCard(
        expanded = expanded,
        onToggle = onToggle,
        header = { GenericToolHeader(model, it) },
        hasContent = model.output.isNotBlank() || !model.running,
        content = {
            when {
                model.output.isBlank() -> ToolEmptyOutput()
                else -> ToolTextOutput {
                    MarkdownWithCodeBlocks(
                        text = model.output,
                        modifier = Modifier.fillMaxWidth(),
                        onUrlClick = onOpenUrl,
                    )
                }
            }
        },
    )
}

@Composable
private fun GenericToolHeader(model: GenericToolModel, modifier: Modifier) {
    ToolCallStatusLabel(
        itemId = model.callId,
        state = model.state,
        runningLabel = { org.deveco.code.MyMessageBundle.message("tool.running", it) },
        completedLabel = org.deveco.code.MyMessageBundle.message("tool.ran"),
        failedLabel = org.deveco.code.MyMessageBundle.message("tool.failed"),
        detail = model.name,
        modifier = modifier,
    )
}
