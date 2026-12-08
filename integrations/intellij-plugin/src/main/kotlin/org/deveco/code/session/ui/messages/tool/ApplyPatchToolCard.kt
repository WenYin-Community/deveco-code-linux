package org.deveco.code.session.ui.messages.tool

import androidx.compose.runtime.Composable
import org.deveco.code.session.model.ToolFileLocation

@Composable
internal fun ApplyPatchToolCard(
    model: EditToolModel,
    expanded: Boolean,
    onToggle: () -> Unit,
    onOpenFile: (ToolFileLocation) -> Unit,
) {
    EditCardBody(model, expanded, onToggle, onOpenFile)
}
