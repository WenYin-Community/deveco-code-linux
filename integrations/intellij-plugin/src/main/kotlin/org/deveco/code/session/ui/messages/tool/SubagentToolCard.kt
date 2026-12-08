package org.deveco.code.session.ui.messages.tool

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.sp
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.AcpToolInputParser
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.model.conversation.callId
import org.deveco.code.session.model.conversation.outputText
import org.deveco.code.session.model.conversation.rawInput
import org.deveco.code.session.ui.messages.MarkdownWithCodeBlocks
import org.deveco.code.session.ui.messages.tool.output.ToolTextOutput
import org.jetbrains.jewel.ui.component.Text

internal class SubagentToolModel(private val item: ToolItem) {
    val callId: String get() = item.callId()
    val state: ToolCallState get() = item.toolCallState()
    val running: Boolean get() = state == ToolCallState.RUNNING
    val description: String?
        get() = (item.rawInput() as? JsonObject)
            ?.get("description")
            ?.jsonPrimitive
            ?.contentOrNull
            ?.takeIf { it.isNotBlank() }
    val output: String get() = item.outputText
    val body: String?
        get() = run {
            val wrapper = AcpToolInputParser.parseTaskWrapper(output)
            if (wrapper?.state == "running") {
                null
            } else {
                val body = wrapper?.body ?: output
                if (running && body.isBlank()) null else body
            }
        }
}

@Composable
internal fun SubagentToolCard(
    model: SubagentToolModel,
    expanded: Boolean,
    onToggle: () -> Unit,
    onOpenUrl: (String) -> Unit,
    onOpenSubagentDetails: (() -> Unit)?,
) {
    if (model.output.isBlank() && !model.running && onOpenSubagentDetails == null) return
    ToolCallCard(
        expanded = expanded,
        onToggle = onToggle,
        header = { SubagentToolHeader(model, it, onOpenSubagentDetails) },
        hasContent = model.body != null || !model.running,
        content = { SubagentToolContent(model.body.orEmpty(), onOpenUrl) },
    )
}

@Composable
private fun SubagentToolHeader(
    model: SubagentToolModel,
    modifier: Modifier,
    onOpenSubagentDetails: (() -> Unit)?,
) {
    ToolCallStatusLabel(
        itemId = model.callId,
        state = model.state,
        runningLabel = { MyMessageBundle.message("subagent.running", it) },
        completedLabel = MyMessageBundle.message("subagent.completed"),
        failedLabel = MyMessageBundle.message("subagent.failed"),
        detail = model.description,
        maxLines = 2,
        modifier = modifier,
        onOpenSubagentDetails = onOpenSubagentDetails,
    )
}

@Composable
private fun SubagentToolContent(body: String, onOpenUrl: (String) -> Unit) {
    ToolTextOutput {
        if (body.isBlank()) {
            Text(
                MyMessageBundle.message("message.noOutput"),
                color = DevEcoTheme.muted,
                fontSize = 13.sp,
                lineHeight = 18.sp,
            )
        } else {
            MarkdownWithCodeBlocks(
                text = body,
                modifier = Modifier.fillMaxWidth(),
                onUrlClick = onOpenUrl,
            )
        }
    }
}
