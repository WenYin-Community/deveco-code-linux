package org.deveco.code.session.ui.messages

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import org.deveco.code.util.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toComposeImageBitmap
import org.jetbrains.skia.Image as SkiaImage
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.fileTypes.FileTypes
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.JBColor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.deveco.code.DevEcoTheme
import org.deveco.code.session.panel.panelPath
import org.deveco.code.session.ui.LocalMarkdownProject
import org.deveco.code.session.model.SESSION_FIND_TOOL_FILE_RUN
import org.deveco.code.session.model.sessionFindIndexedRun
import org.deveco.code.session.ui.findHighlightedText
import org.deveco.code.session.ui.findHitReveal
import org.deveco.code.session.ui.rememberFindHitLayout
import org.deveco.code.session.ui.selection.LocalSelectionDragActive
import org.deveco.code.session.ui.selection.selectionIdentityBlock
import org.deveco.code.session.ui.selection.toolFileKey
import org.deveco.code.util.fileNameFromPath
import org.jetbrains.jewel.bridge.toComposeColor
import org.jetbrains.jewel.ui.component.Icon as JewelIcon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.icons.AllIconsKeys
import java.awt.image.BufferedImage
import javax.swing.Icon

/**
 * Ambient state: the file path currently displayed in the editor preview.
 * Provided by [SessionFileEditor] and read by [FileTreeList] to highlight
 * the file whose content is shown in the right-side editor area.
 */
internal val LocalPreviewedFilePath = compositionLocalOf<String?> { null }

/**
 * Returns the icon color for a file extension.
 * Shared across all tool output renderers for visual consistency.
 */
internal fun getFileNameColor(extension: String): Color {
    return when (extension.lowercase()) {
        "ets" -> Color(0xFF5B8DEF)
        "java" -> Color(0xFFE76F00)
        "ts", "tsx" -> Color(0xFF3178C6)
        "js", "jsx", "mjs" -> Color(0xFFF7DF1E)
        "json", "json5" -> Color(0xFF5B8DEF)
        "xml", "html", "htm" -> Color(0xFFE76F00)
        "kt", "kts" -> Color(0xFF7F52FF)
        "css", "scss", "less" -> Color(0xFF1572B6)
        "md", "markdown" -> Color(0xFF083FA1)
        "png", "jpg", "jpeg", "gif", "svg", "webp" -> Color(0xFF4CAF50)
        else -> DevEcoTheme.foreground
    }
}

/**
 * Bridge layer: Converts a javax.swing.Icon to a Compose ImageBitmap.
 * Renders the Swing icon to a BufferedImage, encodes to PNG, then decodes as Skia Image.
 */
private fun iconToImageBitmap(icon: Icon, size: Int = 16): androidx.compose.ui.graphics.ImageBitmap? {
    val bufferedImage = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
    val graphics = bufferedImage.createGraphics()
    return try {
        graphics.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
        icon.paintIcon(null, graphics, 0, 0)
        // Encode BufferedImage to PNG bytes
        val outputStream = java.io.ByteArrayOutputStream()
        javax.imageio.ImageIO.write(bufferedImage, "PNG", outputStream)
        val pngBytes = outputStream.toByteArray()
        // Decode PNG bytes as Skia Image, then convert to Compose ImageBitmap
        val skiaImage = SkiaImage.makeFromEncoded(pngBytes)
        skiaImage?.toComposeImageBitmap()
    } catch (e: Exception) {
        null
    } finally {
        graphics.dispose()
    }
}

/**
 * File icon component that uses IDE file type icons when available,
 * falling back to colored badges for unknown files.
 *
 * The icon follows the IDE theme (Darcula / Light / etc.) because
 * it uses VirtualFile.fileType.icon from the IntelliJ platform.
 * Files that no longer exist on disk still resolve their IDE file
 * type by name, so deleted files keep their real IDE icon.
 */
@Composable
internal fun FileIcon(
    filePath: String,
    modifier: Modifier = Modifier,
) {
    val extension = FileTreeParser.getFileExtension(filePath)
    // Detect if this is a folder: no extension or path ends with /
    val isFolder = extension.isEmpty() || filePath.endsWith("/")

    if (isFolder) {
        JewelIcon(
            key = AllIconsKeys.Nodes.Folder,
            contentDescription = null,
            modifier = modifier.size(16.dp),
        )
    } else {
        // Try to get the IDE file type icon
        // Normalize path separators for the current OS before lookup
        val nativePath = remember(filePath) {
            filePath.replace('/', java.io.File.separatorChar).replace('\\', java.io.File.separatorChar)
        }
        val virtualFile by produceState<VirtualFile?>(null, nativePath) {
            value = withContext(Dispatchers.IO) {
                LocalFileSystem.getInstance().findFileByPath(nativePath)
            }
        }

        val swingIcon = remember(virtualFile, filePath) {
            virtualFile?.fileType?.icon
                ?: iconByFileName(fileNameFromPath(filePath))
        }
        val imageBitmap = remember(swingIcon) {
            swingIcon?.let { iconToImageBitmap(it, 16) }
        }
        if (imageBitmap != null) {
            Image(
                bitmap = imageBitmap,
                contentDescription = null,
                modifier = modifier.size(16.dp),
            )
        } else {
            // Fallback to colored badge if the IDE has no file type for this name
            FileIconBadge(filePath, modifier)
        }
    }
}

/**
 * Resolves the IDE icon for a file name without requiring the file to exist,
 * e.g. for files deleted after the session referenced them. Returns null when
 * the IDE has no registered file type for the name, so the caller can fall
 * back to the extension badge.
 */
private fun iconByFileName(fileName: String): Icon? {
    val fileType = FileTypeManager.getInstance().getFileTypeByFileName(fileName)
    if (fileType === FileTypes.UNKNOWN) return null
    return fileType.icon
}

/**
 * Colored badge fallback showing file extension.
 */
@Composable
private fun FileIconBadge(
    filePath: String,
    modifier: Modifier = Modifier,
) {
    val extension = FileTreeParser.getFileExtension(filePath)
    val iconColor = getFileNameColor(extension)

    Box(
        modifier = modifier
            .size(16.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(iconColor),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = extension.uppercase().take(2),
            color = Color.White,
            fontSize = 8.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}

/**
 * File tree item component with hover and selection states.
 *
 * Visual states (matching design mockup):
 * - Normal: transparent background, muted text
 * - Hover: subtle gray background
 * - Active/Selected: blue highlight background
 */
@Composable
internal fun FileTreeItem(
    filePath: String,
    isPreviewed: Boolean = false,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    runKey: String = SESSION_FIND_TOOL_FILE_RUN,
    blockKey: String? = null,
    viewportKey: String? = null,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isHovered by interactionSource.collectIsHoveredAsState()
    val dragActive = LocalSelectionDragActive.current

    val extension = FileTreeParser.getFileExtension(filePath)
    val isFolder = extension.isEmpty() || filePath.endsWith("/")

    val backgroundColor = when {
        isPreviewed -> DevEcoTheme.previewedFileBg
        isHovered && !isFolder && !dragActive -> Color(0x33FFFFFF)
        else -> Color.Transparent
    }
    val textColor = when {
        isPreviewed -> DevEcoTheme.previewedFileFg
        else -> DevEcoTheme.muted
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(4.dp))
            .background(backgroundColor)
            .then(
                if (isFolder) Modifier else Modifier.hoverable(interactionSource)
            )
            .then(
                if (isFolder) Modifier else Modifier.clickable(
                    interactionSource = interactionSource,
                    indication = null,
                ) {
                    onClick()
                }
            )
            .padding(horizontal = 6.dp, vertical = 5.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FileIcon(filePath = filePath)
            Spacer(Modifier.width(8.dp))

            val paintedPath = FileTreeParser.normalizePath(filePath)
            val pathLayout = rememberFindHitLayout()
            Text(
                text = findHighlightedText(paintedPath, runKey),
                color = textColor,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                onTextLayout = { pathLayout.value = it },
                modifier = Modifier.weight(1f)
                    .selectionIdentityBlock(blockKey, pathLayout, paintedPath, viewportKey = viewportKey)
                    .findHitReveal(runKey),
            )
        }
    }
}

/**
 * File tree list component that displays file paths with scrollable container.
 * Uses the shared tool output viewport so long lists stay within the unified height.
 */
@Composable
internal fun FileTreeList(
    filePaths: List<String>,
    onFileClick: (String) -> Unit,
    modifier: Modifier = Modifier,
    selectionItemId: String? = null,
) {
    if (filePaths.isEmpty()) return

    val previewedFilePath = LocalPreviewedFilePath.current
    // The accent value is panel-canonical (panelPath of the active FILE tab)
    // while rows keep their tool-output spelling — relative, absolute, either
    // separator — so normalize each row through the same function before
    // comparing; a raw string compare only hits one spelling.
    val basePath = LocalMarkdownProject.current?.basePath

    Column(
        modifier = modifier.fillMaxWidth(),
    ) {
        ToolOutputViewport(autoScrollToEnd = true, viewportKey = selectionItemId) {
            filePaths.forEachIndexed { index, filePath ->
                FileTreeItem(
                    filePath = filePath,
                    isPreviewed = previewedFilePath != null &&
                        panelPath(basePath, filePath) == previewedFilePath,
                    onClick = {
                        onFileClick(filePath)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    runKey = sessionFindIndexedRun(SESSION_FIND_TOOL_FILE_RUN, index),
                    blockKey = selectionItemId?.let { toolFileKey(it, index) },
                    viewportKey = selectionItemId,
                )
                if (index < filePaths.lastIndex) {
                    Spacer(Modifier.height(1.dp))
                }
            }
        }
    }
}
