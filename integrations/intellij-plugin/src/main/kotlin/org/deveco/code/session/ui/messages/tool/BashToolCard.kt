package org.deveco.code.session.ui.messages.tool

import androidx.compose.runtime.Composable
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.background
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.AcpToolInputParser
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.model.conversation.callId
import org.deveco.code.session.model.conversation.outputText
import org.deveco.code.session.model.conversation.rawInput
import org.deveco.code.session.model.conversation.rawOutput
import org.deveco.code.session.ui.messages.tool.output.ToolTextOutput
import org.deveco.code.session.ui.findHighlightedText
import org.deveco.code.session.ui.findHitReveal
import org.deveco.code.session.ui.rememberFindHitLayout
import org.deveco.code.session.model.SESSION_FIND_TOOL_BODY_RUN
import org.deveco.code.session.model.SESSION_FIND_TOOL_DETAIL_RUN
import org.jetbrains.jewel.bridge.theme.retrieveEditorTextStyle
import org.jetbrains.jewel.ui.component.Text

private fun stripAnsiCodes(text: String): String {
    if (text.isEmpty()) return text
    val standard = Regex("\u001B\\[[0-9;?]*[A-Za-z]")
    val escaped = Regex("@[0-9;]*m")
    return text.replace(standard, "").replace(escaped, "")
}

private fun sanitizeToolOutput(text: String): String {
    if (text.isEmpty()) return text
    return text.split('\n').joinToString("\n") { line ->
        line.split('\r').lastOrNull { it.isNotBlank() } ?: ""
    }
}

internal class BashToolModel(private val item: ToolItem) {
    val callId: String get() = item.callId()
    val state: ToolCallState get() = item.toolCallState()
    val running: Boolean get() = state == ToolCallState.RUNNING
    val command: String?
        get() = (item.rawInput() as? JsonObject)
            ?.let { it["command"] ?: it["cmd"] }
            ?.let { (it as? JsonPrimitive)?.content }
            ?.takeIf { it.isNotBlank() }
    val output: String get() = sanitizeToolOutput(stripAnsiCodes(item.outputText))
    val exitCode: Int? get() = AcpToolInputParser.shellExitCode(item.rawOutput())
    val presentation: ToolCallPresentation
        get() {
            val presentation = item.toolCallPresentation()
            val failedByExit = presentation.state != ToolCallState.RUNNING && exitCode != null && exitCode != 0
            return if (failedByExit) presentation.withState(ToolCallState.FAILED) else presentation
        }
}

@Composable
internal fun BashToolCard(
    model: BashToolModel,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    ToolCallCard(
        icon = model.presentation.icon,
        expanded = expanded,
        onToggle = onToggle,
        header = { BashToolHeader(model, expanded, it) },
        hasContent = true,
        content = { BashToolContent(model.command, model.output, model.exitCode) },
    )
}

@Composable
private fun BashToolHeader(
    model: BashToolModel,
    expanded: Boolean,
    modifier: Modifier,
) {
    ToolCallPresentationLabel(
        presentation = model.presentation,
        modifier = modifier,
        includeDetail = !expanded,
    )
}

@Composable
private fun BashToolContent(command: String?, output: String, exitCode: Int?) {
    val editorStyle = retrieveEditorTextStyle()
    ToolTextOutput(
        backgroundColor = DevEcoTheme.toolExecBg,
        borderColor = DevEcoTheme.toolExecBorder,
    ) {
        command?.let {
            val commandLayout = rememberFindHitLayout()
            Text(
                text = findHighlightedText("$ $it", SESSION_FIND_TOOL_DETAIL_RUN),
                color = DevEcoTheme.toolExecFg,
                fontFamily = editorStyle.fontFamily,
                fontSize = editorStyle.fontSize,
                lineHeight = editorStyle.lineHeight,
                onTextLayout = { commandLayout.value = it },
                modifier = Modifier.findHitReveal(SESSION_FIND_TOOL_DETAIL_RUN, commandLayout),
            )
            Spacer(Modifier.height(8.dp))
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(DevEcoTheme.toolExecBorder.copy(alpha = 0.8f)),
            )
            Spacer(Modifier.height(8.dp))
        }
        val hitLayout = rememberFindHitLayout()
        Text(
            text = findHighlightedText(
                output.ifBlank { MyMessageBundle.message("message.noOutput") },
                SESSION_FIND_TOOL_BODY_RUN,
            ),
            color = if (output.isBlank()) DevEcoTheme.muted else DevEcoTheme.toolExecFg,
            fontFamily = editorStyle.fontFamily,
            fontSize = editorStyle.fontSize,
            lineHeight = editorStyle.lineHeight,
            onTextLayout = { hitLayout.value = it },
            modifier = Modifier.findHitReveal(SESSION_FIND_TOOL_BODY_RUN, hitLayout),
        )
        exitCode?.let {
            Spacer(Modifier.height(4.dp))
            Text(
                text = "(exit code: $it)",
                color = DevEcoTheme.muted,
                fontFamily = editorStyle.fontFamily,
                fontSize = editorStyle.fontSize,
                lineHeight = editorStyle.lineHeight,
            )
        }
    }
}
