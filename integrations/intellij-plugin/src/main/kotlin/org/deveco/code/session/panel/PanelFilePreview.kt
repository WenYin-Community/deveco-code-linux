package org.deveco.code.session.panel

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.SwingPanel
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.project.Project
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.editor.SessionEditorPreview
import org.deveco.code.session.model.ToolFileLocation
import org.deveco.code.session.ui.TooltipPopup
import org.deveco.code.session.ui.composer.isSupportedImageFile
import org.deveco.code.session.ui.messages.ActionButton
import org.deveco.code.session.ui.messages.DropdownIconKey
import org.deveco.code.session.ui.messages.FileIcon
import org.jetbrains.jewel.bridge.JewelComposePanel
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.icons.AllIconsKeys
import org.jetbrains.skia.Image as SkiaImage
import java.awt.BorderLayout
import javax.swing.JPanel

@Composable
internal fun PanelFilePreview(
    project: Project,
    path: String,
    onBack: () -> Unit = {},
    onOpenInIde: (String) -> Unit,
    onPreviewPath: (String) -> Unit,
    line: Int? = null,
    limit: Int? = null,
    // Re-open marker of the per-file tab (PanelTabState.previewNonce): changes
    // on every click of an already-open file so the preview re-reads even when
    // path, line and limit are all identical.
    revision: Int = 0,
    allowProjectFileSelection: Boolean = false,
    startInReadMode: Boolean = true,
    showMarkdownModeToggle: Boolean = false,
    showBack: Boolean = true,
    modifier: Modifier = Modifier,
) {
    // SwingPanel recreates its underlying Swing hierarchy when the factory's
    // host identity changes. Keep the same host for file switches so disposing
    // the previous editor cannot detach the new editor's component.
    val host = remember(project) { JPanel(BorderLayout()) }
    var failed by remember(path, line, limit) { mutableStateOf(false) }
    var attempt by remember(path, line, limit) { mutableStateOf(0) }
    val isMarkdown = remember(path) { path.endsWith(".md", ignoreCase = true) }
    var readMode by remember(path) { mutableStateOf(isMarkdown && startInReadMode) }
    val currentReadMode by rememberUpdatedState(readMode)
    val previewRef = remember { mutableStateOf<SessionEditorPreview?>(null) }
    DisposableEffect(project, path, line, limit, revision, attempt) {
        failed = false
        val preview = SessionEditorPreview(
            project,
            host,
            onBack,
            onMounted = { failed = false },
            binaryPreview = { file, bytes, _ ->
                val image = bytes?.takeIf { isSupportedImageFile(file.name) }
                    ?.let { runCatching { SkiaImage.makeFromEncoded(it) }.getOrNull() }
                if (bytes == null || (isSupportedImageFile(file.name) && image == null)) {
                    failed = true
                    return@SessionEditorPreview false
                }
                val panel = JewelComposePanel {
                    if (image == null) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text(MyMessageBundle.message("panel.file.binary.unavailable"), color = DevEcoTheme.muted)
                        }
                    } else {
                        BoxWithConstraints(Modifier.fillMaxSize()) {
                            val density = LocalDensity.current
                            val padding = with(density) { 16.dp.toPx() }
                            val size = panelImageDisplaySize(image.width, image.height, maxWidth, density.density, padding)
                            Box(
                                Modifier.fillMaxWidth().heightIn(min = maxHeight).verticalScroll(rememberScrollState()),
                                contentAlignment = Alignment.Center,
                            ) {
                                Image(
                                    bitmap = image.toComposeImageBitmap(),
                                    contentDescription = file.name,
                                    modifier = Modifier.padding(16.dp).width(size.first).height(size.second),
                                    contentScale = ContentScale.Fit,
                                )
                            }
                        }
                    }
                }
                host.removeAll()
                host.add(panel, BorderLayout.CENTER)
                host.revalidate()
                host.repaint()
                true
            },
            onOpenFailed = { failed = true },
            showHeader = false,
            startInReadMode = currentReadMode,
        )
        previewRef.value = preview
        preview.open(ToolFileLocation(path = path, line = line, limit = limit))
        // A new file's editor may already be mounted in the shared host when
        // the previous effect is disposed. Release only the old editor.
        onDispose {
            if (previewRef.value === preview) previewRef.value = null
            preview.dispose(clearHost = false)
        }
    }
    DisposableEffect(project) {
        onDispose { host.removeAll() }
    }
    Column(modifier.fillMaxWidth().background(panelBackground)) {
        Row(Modifier.fillMaxWidth().height(32.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            // Per-file panel tabs keep the tab strip's close as their only
            // exit (showBack=false); in-tab previews keep the back affordance.
            if (showBack) {
                ActionButton(
                    onClick = onBack,
                    tint = DevEcoTheme.muted,
                    hoverTint = DevEcoTheme.linkAccent,
                    tooltipText = MyMessageBundle.message("panel.back"),
                ) { color ->
                    Icon(AllIconsKeys.General.ArrowLeft, MyMessageBundle.message("panel.back"), Modifier.size(16.dp), tint = color)
                }
                PanelDividerVertical()
            }
            FileIcon(path, Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(
                text = panelFileName(path),
                color = DevEcoTheme.foreground,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                // No weight (v8): the name is capped by the row's remaining
                // width and the single spacer below owns the slack, so the
                // trailing action sits flush right for short and long names.
                modifier = Modifier.widthIn(max = 220.dp),
            )
            if (allowProjectFileSelection) {
                PanelFilePickerAction { choosePanelProjectFile(project, path, onPreviewPath) }
            }
            // The only elastic element in the header (v8).
            Spacer(Modifier.weight(1f))
            if (isMarkdown && showMarkdownModeToggle && !failed) {
                val modeLabel = MyMessageBundle.message(
                    if (readMode) "panel.file.markdown.edit" else "panel.file.markdown.read",
                )
                val modeInteraction = remember { MutableInteractionSource() }
                val modeHovered by modeInteraction.collectIsHoveredAsState()
                Box {
                    ActionButton(
                        onClick = {
                            val next = !readMode
                            readMode = next
                            previewRef.value?.setMarkdownReadMode(next)
                        },
                        tint = DevEcoTheme.muted,
                        hoverTint = DevEcoTheme.linkAccent,
                        contentDescription = modeLabel,
                        interactionSource = modeInteraction,
                    ) { color ->
                        Icon(
                            if (readMode) AllIconsKeys.Actions.Edit else AllIconsKeys.General.ReaderMode,
                            modeLabel,
                            Modifier.size(16.dp),
                            tint = color,
                        )
                    }
                    if (modeHovered) {
                        TooltipPopup(modeLabel)
                    }
                }
                Spacer(Modifier.width(2.dp))
            }
            PanelTextButton(MyMessageBundle.message("panel.file.open.ide")) { onOpenInIde(path) }
        }
        PanelDivider()
        if (failed) {
            UnsupportedPage(
                "panel.file.failed",
                "panel.file.failed.hint",
                actionKey = "panel.file.retry",
                onAction = { attempt++ },
            )
        } else {
            SwingPanel(modifier = Modifier.fillMaxSize(), background = DevEcoTheme.messageBackground, factory = { host })
        }
    }
}

@Composable
private fun PanelFilePickerAction(onClick: () -> Unit) {
    ActionButton(
        onClick = onClick,
        tint = DevEcoTheme.muted,
        hoverTint = DevEcoTheme.linkAccent,
        tooltipText = MyMessageBundle.message("panel.file.choose.another"),
    ) { color ->
        Icon(DropdownIconKey, MyMessageBundle.message("panel.file.choose.another"), Modifier.size(12.dp), tint = color)
    }
}

private fun choosePanelProjectFile(project: Project, currentPath: String, onPreviewPath: (String) -> Unit) {
    val descriptor = FileChooserDescriptor(true, false, false, false, false, false).apply {
        title = MyMessageBundle.message("panel.newtab.file.chooser")
    }
    val current = LocalFileSystem.getInstance().findFileByPath(currentPath.replace('\\', '/'))
    val root = project.basePath?.replace('\\', '/')?.let(LocalFileSystem.getInstance()::findFileByPath)
    val file = FileChooser.chooseFile(descriptor, project, current ?: root) ?: return
    if (root != null && VfsUtilCore.isAncestor(root, file, false)) onPreviewPath(file.path)
}

internal fun panelImageDisplaySize(
    width: Int,
    height: Int,
    viewportWidth: androidx.compose.ui.unit.Dp,
    density: Float,
    paddingPx: Float,
): Pair<androidx.compose.ui.unit.Dp, androidx.compose.ui.unit.Dp> {
    require(width > 0 && height > 0)
    val scale = (((viewportWidth.value * density - paddingPx * 2).coerceAtLeast(1f)) / width).coerceAtMost(1f)
    return (width * scale / density).dp to (height * scale / density).dp
}

internal fun resolvePanelPreviewPath(basePath: String?, path: String): String {
    val candidate = runCatching { java.nio.file.Paths.get(path) }.getOrNull() ?: return path
    // Absolute spellings normalize too: separator style and `..` segments must
    // not fork the FILE tab identity, which compares previewPath strings.
    if (candidate.isAbsolute) return candidate.normalize().toString()
    return basePath?.let {
        runCatching { java.nio.file.Paths.get(it).resolve(candidate).normalize().toString() }.getOrNull()
    }
        ?: path
}
