package org.deveco.code.session.ui.messages.tool

import androidx.compose.foundation.background
import org.deveco.code.util.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.deveco.code.DevEcoTheme
import org.deveco.code.session.model.ToolFileLocation
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.model.conversation.displayLine
import org.deveco.code.session.model.conversation.displayPath
import org.deveco.code.session.ui.messages.FileIcon
import org.deveco.code.session.ui.messages.FileTreeParser
import org.deveco.code.session.ui.findHighlightedText
import org.deveco.code.session.ui.findHitReveal
import org.deveco.code.session.ui.rememberFindHitLayout
import org.deveco.code.session.ui.selection.LocalSelectionDragActive
import org.deveco.code.session.ui.selection.childPathKey
import org.deveco.code.session.ui.selection.childTextKey
import org.deveco.code.session.ui.selection.selectionIdentityBlock
import org.deveco.code.session.model.SESSION_FIND_CHILD_PATH_RUN
import org.deveco.code.session.model.SESSION_FIND_CHILD_TEXT_RUN
import org.deveco.code.util.hoverable
import org.jetbrains.jewel.ui.component.Text

@Composable
internal fun ToolChildItem(
    item: ToolItem,
    onOpenFile: (ToolFileLocation) -> Unit,
) {
    val path = item.displayPath()
    if (path == null || (!FileTreeParser.isFilePath(path) && !FileTreeParser.isDirectoryPath(path))) {
        val textLayout = rememberFindHitLayout()
        Text(
            findHighlightedText(item.text, SESSION_FIND_CHILD_TEXT_RUN),
            color = DevEcoTheme.foreground,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
            lineHeight = 17.sp,
            onTextLayout = { textLayout.value = it },
            modifier = Modifier.fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 2.dp)
                .selectionIdentityBlock(childTextKey(item.id), textLayout, item.text)
                .findHitReveal(SESSION_FIND_CHILD_TEXT_RUN),
        )
        return
    }
    val pathLayout = rememberFindHitLayout()
    val paintedPath = FileTreeParser.normalizePath(path)
    val dragActive = LocalSelectionDragActive.current
    var hovered by remember { mutableStateOf(false) }
    Row(
        Modifier
            .fillMaxWidth()
            .clickable { onOpenFile(ToolFileLocation(path, line = item.displayLine())) }
            .hoverable { hovered = it }
            .background(if (hovered && !dragActive) DevEcoTheme.muted.copy(alpha = 0.08f) else Color.Transparent)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FileIcon(filePath = path)
        Spacer(Modifier.width(8.dp))
        Text(
            text = findHighlightedText(paintedPath, SESSION_FIND_CHILD_PATH_RUN),
            color = DevEcoTheme.muted,
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace,
            onTextLayout = { pathLayout.value = it },
            modifier = Modifier
                .selectionIdentityBlock(childPathKey(item.id), pathLayout, paintedPath)
                .findHitReveal(SESSION_FIND_CHILD_PATH_RUN),
        )
    }
}
