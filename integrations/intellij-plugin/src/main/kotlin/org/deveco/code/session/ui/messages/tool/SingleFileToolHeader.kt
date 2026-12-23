package org.deveco.code.session.ui.messages.tool

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import org.deveco.code.DevEcoTheme
import org.deveco.code.session.model.ToolFileLocation
import org.deveco.code.session.panel.DiffCounts
import org.deveco.code.session.panel.resolvePanelPreviewPath
import org.deveco.code.session.ui.LocalMarkdownProject
import org.deveco.code.session.ui.messages.FileTreeParser
import org.deveco.code.session.ui.findHighlightedText
import org.deveco.code.session.ui.findHitReveal
import org.deveco.code.session.model.SESSION_FIND_TOOL_FAILURE_RUN
import org.deveco.code.session.model.SESSION_FIND_TOOL_FILE_RUN
import org.deveco.code.session.ui.selection.selectionExclusion
import org.deveco.code.util.clickable
import org.deveco.code.util.hoverable
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.component.Tooltip

@Composable
internal fun SingleFileToolHeader(
    presentation: ToolCallPresentation,
    failureSummary: String?,
    location: ToolFileLocation?,
    onOpenFile: (ToolFileLocation) -> Unit,
    additions: Int? = null,
    deletions: Int? = null,
) {
    Row(
        Modifier
            .fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(14.dp),
            contentAlignment = Alignment.Center,
        ) {
            ToolCallTypeIcon(presentation.icon)
        }
        Spacer(Modifier.width(7.dp))
        ToolCallStatusText(
            itemId = presentation.itemId,
            state = presentation.state,
            runningLabel = presentation.runningLabel,
            completedLabel = presentation.completedLabel,
            failedLabel = presentation.failedLabel,
        )
        if (location != null) {
            Spacer(Modifier.width(4.dp))
            // A directory cannot be previewed, and resolving one rescans its
            // subtree; directoryCached is a pure VFS cache read, safe at
            // composition time. An uncached path (the CLI may have just
            // written it) stays clickable — the preview's resolve
            // short-circuits directories before any refresh runs.
            val project = LocalMarkdownProject.current
            val isDirectory = remember(location.path, project) { directoryCached(project, location.path) }
            ClickableFileName(
                fileName = presentation.detail ?: FileTreeParser.getFileName(location.path),
                filePath = location.path,
                isDirectory = isDirectory,
                onClick = { onOpenFile(location) },
                modifier = Modifier.weight(1f, fill = false),
            )
        }
        if (additions != null && deletions != null && additions >= 0 && deletions >= 0) {
            Spacer(Modifier.width(6.dp))
            DiffCounts(
                additions = additions,
                deletions = deletions,
                textStyle = toolCallStatusStyle(),
            )
        }
        if (failureSummary != null) {
            Spacer(Modifier.width(4.dp))
            FailureSummary(
                summary = failureSummary,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
@OptIn(ExperimentalFoundationApi::class)
private fun ClickableFileName(
    fileName: String,
    filePath: String,
    isDirectory: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var hovered by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    DisableSelection {
        Tooltip(
            tooltip = {
                Text(
                    text = filePath,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                )
            },
            modifier = modifier,
        ) {
            val label = if (isDirectory) {
                AnnotatedString("$fileName/")
            } else {
                findHighlightedText(fileName, SESSION_FIND_TOOL_FILE_RUN)
            }
            Text(
                // Every row uses the shared navigation route: directories open
                // the tree and files open the preview.
                text = label,
                style = toolCallStatusStyle().copy(
                    color = DevEcoTheme.linkAccent,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textDecoration = if (hovered) TextDecoration.Underline else null,
                modifier = Modifier
                    .selectionExclusion()
                    .clickable(
                        interactionSource = interactionSource,
                        indication = null,
                        onClick = onClick,
                    )
                    .hoverable { hovered = it }
                    .findHitReveal(SESSION_FIND_TOOL_FILE_RUN),
            )
        }
    }
}

@Composable
@OptIn(ExperimentalFoundationApi::class)
private fun FailureSummary(
    summary: String,
    modifier: Modifier = Modifier,
) {
    Tooltip(
        tooltip = {
            // The popup renders in a separate layout root; keep its text out of the message SelectionContainer.
            DisableSelection {
                Text(
                    text = summary,
                    color = DevEcoTheme.muted,
                    fontSize = 11.sp,
                )
            }
        },
        modifier = modifier,
    ) {
        Text(
            text = findHighlightedText(summary, SESSION_FIND_TOOL_FAILURE_RUN),
            style = toolCallStatusStyle().copy(color = DevEcoTheme.muted),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth().findHitReveal(SESSION_FIND_TOOL_FAILURE_RUN),
        )
    }
}

// Resolves the row path the same way the preview's resolve does (relative
// paths against the project), then reads only the VFS cache: no refresh, no
// disk IO. An uncached path reports "not a directory", so the row stays
// clickable and the preview's directory guard is the backstop.
private fun directoryCached(project: Project?, path: String): Boolean {
    val resolved = project?.let { resolvePanelPreviewPath(it.basePath, path) } ?: path
    return LocalFileSystem.getInstance().findFileByPathIfCached(resolved.replace('\\', '/'))?.isDirectory == true
}
