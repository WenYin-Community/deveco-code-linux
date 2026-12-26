package org.deveco.code.session.ui.messages.tool

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.model.conversation.outputText
import org.deveco.code.session.model.conversation.rawInput
import org.deveco.code.session.ui.messages.tool.output.ToolEmptyOutput
import org.deveco.code.session.ui.messages.tool.output.ToolPlainTextOutput
import org.deveco.code.session.ui.messages.tool.output.ToolTextOutput

internal class QuestionToolModel(val item: ToolItem) {
    val running: Boolean get() = item.toolCallState() == ToolCallState.RUNNING
    val summary: String? get() = questionSummary()
    val output: String get() = item.outputText.trim()
    val presentation: ToolCallPresentation get() = item.toolCallPresentation()

    private fun questionSummary(): String? {
        val questions = (item.rawInput() as? JsonObject)?.get("questions") as? JsonArray
        val first = questions.orEmpty()
            .mapNotNull { ((it as? JsonObject)?.get("question") as? JsonPrimitive)?.contentOrNull }
            .map { it.replace(Regex("\\s+"), " ").trim() }
            .firstOrNull { it.isNotEmpty() }
            ?: return null
        val remaining = (questions?.size ?: 1) - 1
        return if (remaining > 0) "$first (+$remaining)" else first
    }
}

@Composable
internal fun QuestionToolCard(
    model: QuestionToolModel,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    ToolCallCard(
        icon = model.presentation.icon,
        expanded = expanded,
        onToggle = onToggle,
        header = { QuestionToolHeader(model, expanded, it) },
        hasContent = model.output.isNotBlank() || !model.running,
        content = {
            when {
                model.output.isBlank() -> ToolEmptyOutput()
                else -> ToolTextOutput(selectionItemId = model.item.id) { ToolPlainTextOutput(model.output) }
            }
        },
    )
}

@Composable
private fun QuestionToolHeader(
    model: QuestionToolModel,
    expanded: Boolean,
    modifier: Modifier,
) {
    ToolCallPresentationLabel(
        presentation = model.presentation,
        modifier = modifier,
        includeDetail = !expanded,
    )
}
