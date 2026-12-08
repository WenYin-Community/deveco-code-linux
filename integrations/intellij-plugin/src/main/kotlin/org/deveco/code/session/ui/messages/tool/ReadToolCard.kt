package org.deveco.code.session.ui.messages.tool

import androidx.compose.runtime.Composable
import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.AcpToolInputParser
import org.deveco.code.session.model.ToolFileLocation
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.model.conversation.callId
import org.deveco.code.session.model.conversation.displayLocation
import org.deveco.code.session.model.conversation.failureSummary
import org.deveco.code.session.model.conversation.rawInput

internal class ReadToolModel(private val item: ToolItem) {
    val callId: String get() = item.callId()
    val state: ToolCallState get() = item.toolCallState()
    val paths: List<String>
        get() = listOfNotNull(AcpToolInputParser.readPath(item.rawInput()))
    val location: ToolFileLocation?
        get() = paths.lastOrNull()?.takeIf { it.isNotBlank() }?.let(item::displayLocation)
    val failureSummary: String? get() = item.failureSummary()
}

@Composable
internal fun ReadToolCard(
    model: ReadToolModel,
    onOpenFile: (ToolFileLocation) -> Unit,
) {
    SingleFileToolCard(
        callId = model.callId,
        state = model.state,
        runningLabel = { MyMessageBundle.message("read.running", it) },
        completedLabel = if (model.paths.isEmpty()) {
            MyMessageBundle.message("tool.ran")
        } else {
            MyMessageBundle.message("read.ran")
        },
        failedLabel = MyMessageBundle.message("read.failed"),
        failureSummary = model.failureSummary,
        location = model.location,
        onOpenFile = onOpenFile,
    )
}
