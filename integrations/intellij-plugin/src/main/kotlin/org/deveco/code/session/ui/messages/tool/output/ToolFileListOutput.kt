package org.deveco.code.session.ui.messages.tool.output

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.deveco.code.session.model.ToolFileLocation
import org.deveco.code.session.ui.messages.FileTreeList

@Composable
internal fun ToolFileListOutput(
    paths: List<String>,
    onOpenFile: (ToolFileLocation) -> Unit,
    selectionItemId: String? = null,
) {
    if (paths.isEmpty()) return
    Box(Modifier.padding(start = 16.dp)) {
        FileTreeList(
            filePaths = paths,
            onFileClick = { path -> onOpenFile(ToolFileLocation(path)) },
            selectionItemId = selectionItemId,
        )
    }
}
