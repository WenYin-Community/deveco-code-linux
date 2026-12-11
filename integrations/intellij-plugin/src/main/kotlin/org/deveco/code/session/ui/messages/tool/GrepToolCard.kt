package org.deveco.code.session.ui.messages.tool

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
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
import org.deveco.code.session.ui.messages.linkifyGrepReferences
import org.deveco.code.session.ui.messages.tool.output.ToolEmptyOutput
import org.deveco.code.session.ui.messages.tool.output.ToolTextOutput

internal class GrepToolModel(private val item: ToolItem) {
    val callId: String get() = item.callId()
    val state: ToolCallState get() = item.toolCallState()
    val running: Boolean get() = state == ToolCallState.RUNNING
    val pattern: String?
        get() = (item.rawInput() as? JsonObject)
            ?.get("pattern")
            ?.let { (it as? JsonPrimitive)?.contentOrNull }
            ?.takeIf { it.isNotBlank() }
    val hit: String get() = item.outputText
}

@Composable
internal fun GrepToolCard(
    model: GrepToolModel,
    expanded: Boolean,
    onToggle: () -> Unit,
    onOpenUrl: (String) -> Unit,
) {
    ToolCallCard(
        expanded = expanded,
        onToggle = onToggle,
        header = { GrepToolHeader(model, it) },
        hasContent = model.hit.isNotBlank() || !model.running,
        content = { GrepContent(model.hit, onOpenUrl) },
    )
}

@Composable
private fun GrepToolHeader(model: GrepToolModel, modifier: Modifier) {
    ToolCallStatusLabel(
        itemId = model.callId,
        state = model.state,
        runningLabel = { MyMessageBundle.message("search.content.running", it) },
        completedLabel = MyMessageBundle.message("search.content.ran"),
        failedLabel = MyMessageBundle.message("search.content.failed"),
        detail = model.pattern,
        modifier = modifier,
    )
}

@Composable
private fun GrepContent(hit: String, onOpenUrl: (String) -> Unit) {
    if (hit.isBlank()) {
        ToolEmptyOutput()
        return
    }
    ToolTextOutput(
        backgroundColor = DevEcoTheme.toolSearchBg,
        borderColor = DevEcoTheme.toolSearchBorder,
    ) {
        // File headers and Line rows carry the search's own structure, so they
        // can linkify more aggressively than arbitrary agent markdown.
        MarkdownWithCodeBlocks(
            text = linkifyGrepReferences(hit),
            modifier = Modifier.fillMaxWidth(),
            onUrlClick = onOpenUrl,
        )
    }
}
