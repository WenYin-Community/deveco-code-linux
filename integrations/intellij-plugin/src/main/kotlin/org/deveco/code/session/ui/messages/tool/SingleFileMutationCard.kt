package org.deveco.code.session.ui.messages.tool

import androidx.compose.runtime.Composable
import org.deveco.code.session.model.ToolFileLocation

@Composable
internal fun SingleFileMutationCard(
    model: EditToolModel,
    onOpenFile: (ToolFileLocation) -> Unit,
) {
    val fileEdit = model.rows.singleOrNull()
    SingleFileToolCard(
        presentation = model.presentation,
        failureSummary = model.failureSummary,
        location = model.location,
        onOpenFile = onOpenFile,
        additions = fileEdit?.additions,
        deletions = fileEdit?.deletions,
    )
}

@Composable
internal fun SingleFileToolCard(
    presentation: ToolCallPresentation,
    failureSummary: String?,
    location: ToolFileLocation?,
    onOpenFile: (ToolFileLocation) -> Unit,
    additions: Int? = null,
    deletions: Int? = null,
) {
    SingleFileToolHeader(
        presentation = presentation,
        failureSummary = failureSummary,
        location = location,
        onOpenFile = onOpenFile,
        additions = additions,
        deletions = deletions,
    )
}
