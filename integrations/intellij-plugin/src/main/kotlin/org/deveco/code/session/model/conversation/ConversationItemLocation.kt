package org.deveco.code.session.model.conversation

import com.agentclientprotocol.model.ToolCallLocation
import org.deveco.code.acp.AcpToolInputParser
import org.deveco.code.session.model.ToolFileLocation
import org.deveco.code.session.tool.ToolEditTracker

internal fun ConversationItem.displayPath(): String? = (this as? ToolItem)?.run {
    AcpToolInputParser.readOutputPath(rawOutput())
        ?: locations().firstOrNull()?.path?.takeIf { it.isNotBlank() }
        ?: AcpToolInputParser.readPath(rawInput())
}

internal fun ToolItem.displayLine(): Int? = locations().firstOrNull()?.line?.toInt()

internal fun ToolItem.displayRange(): Pair<Int?, Int?> {
    val range = AcpToolInputParser.readRange(rawInput())
    return range?.offset to range?.limit
}

internal fun ConversationItem.displayFileEdits(): List<ToolEditTracker.FileEdit> =
    (this as? ConversationItem.Assistant.ToolItem.FileMutation)?.fileEdits.orEmpty()

internal fun ConversationItem.displayLocation(path: String = displayPath().orEmpty()): ToolFileLocation =
    ToolFileLocation(
        path = path,
        line = (this as? ToolItem)?.displayLine(),
        offset = (this as? ToolItem)?.displayRange()?.first,
        limit = (this as? ToolItem)?.displayRange()?.second,
    )
