package org.deveco.code.session.ui.messages.tool

import androidx.compose.runtime.Composable
import org.deveco.code.session.model.ToolFileLocation
import org.deveco.code.session.model.conversation.ToolItem

@Composable
internal fun EditToolCard(
    model: EditToolModel,
    onOpenFile: (ToolFileLocation) -> Unit,
) {
    SingleFileMutationCard(model, onOpenFile)
}
