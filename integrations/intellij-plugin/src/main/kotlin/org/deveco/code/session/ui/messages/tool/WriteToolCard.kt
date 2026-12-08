package org.deveco.code.session.ui.messages.tool

import androidx.compose.runtime.Composable
import org.deveco.code.session.model.ToolFileLocation
import org.deveco.code.session.model.conversation.ToolItem

internal class WriteToolModel(item: ToolItem) {
    internal val edit = EditToolModel(item, write = true)
}

@Composable
internal fun WriteToolCard(
    model: WriteToolModel,
    onOpenFile: (ToolFileLocation) -> Unit,
) {
    SingleFileMutationCard(model.edit, onOpenFile)
}
