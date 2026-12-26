package org.deveco.code.session.ui.messages.tool

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.sp
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.model.ToolFileLocation
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.model.conversation.callId
import org.deveco.code.session.model.conversation.outputText
import org.deveco.code.session.model.conversation.rawInput
import org.deveco.code.session.ui.messages.tool.output.ToolFileListOutput
import org.deveco.code.session.ui.messages.tool.output.ToolTextOutput
import org.deveco.code.session.ui.selection.selectionIdentityBlock
import org.deveco.code.session.ui.selection.toolOutputKey
import org.deveco.code.session.ui.findHighlightedText
import org.deveco.code.session.ui.findHitReveal
import org.deveco.code.session.ui.rememberFindHitLayout
import org.deveco.code.session.model.SESSION_FIND_TOOL_BODY_RUN
import org.jetbrains.jewel.ui.component.Text

internal class GlobToolModel(val item: ToolItem) {
    val callId: String get() = item.callId()
    val state: ToolCallState get() = item.toolCallState()
    val running: Boolean get() = state == ToolCallState.RUNNING
    val pattern: String?
        get() = (item.rawInput() as? JsonObject)
            ?.get("pattern")
            ?.let { (it as? JsonPrimitive)?.contentOrNull }
            ?.takeIf { it.isNotBlank() }
    val text: String get() = item.outputText
    val paths: List<String>
        get() = text.lineSequence()
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .filterNot { it == "No files found" || it.startsWith("(Results are truncated:") }
            .distinct()
            .toList()
    val presentation: ToolCallPresentation get() = item.toolCallPresentation()
}

@Composable
internal fun GlobToolCard(
    model: GlobToolModel,
    expanded: Boolean,
    onToggle: () -> Unit,
    onOpenFile: (ToolFileLocation) -> Unit,
) {
    ToolCallCard(
        icon = model.presentation.icon,
        expanded = expanded,
        onToggle = onToggle,
        header = { GlobToolHeader(model, it) },
        hasContent = model.paths.isNotEmpty() || model.text.isNotBlank() || !model.running,
        content = {
            if (model.paths.isNotEmpty()) {
                ToolFileListOutput(model.paths, onOpenFile, selectionItemId = model.item.id)
            } else {
                ToolTextOutput(selectionItemId = model.item.id) {
                    val hitLayout = rememberFindHitLayout()
                    Text(
                        findHighlightedText(
                            model.text.ifBlank { MyMessageBundle.message("message.noOutput") },
                            SESSION_FIND_TOOL_BODY_RUN,
                        ),
                        color = if (model.text.isBlank()) DevEcoTheme.muted else DevEcoTheme.foreground,
                        fontSize = 12.sp,
                        onTextLayout = { hitLayout.value = it },
                        modifier = Modifier
                            .selectionIdentityBlock(
                                toolOutputKey(model.item.id), hitLayout, model.text, viewportKey = model.item.id,
                            )
                            .findHitReveal(SESSION_FIND_TOOL_BODY_RUN, hitLayout),
                    )
                }
            }
        },
    )
}

@Composable
private fun GlobToolHeader(model: GlobToolModel, modifier: Modifier) {
    ToolCallPresentationLabel(model.presentation, modifier)
}
