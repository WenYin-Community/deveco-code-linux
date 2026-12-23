package org.deveco.code.session.ui.markdown

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.project.Project
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.ui.selection.LocalConversationSelection
import org.deveco.code.session.ui.selection.LocalSelectionDragActive
import org.deveco.code.session.ui.selection.selectionAtomBlock
import org.deveco.code.session.ui.selection.selectionExclusion
import org.deveco.code.util.AnchorPopupPositionProvider
import org.deveco.code.util.clickable
import org.jetbrains.jewel.ui.component.Text
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.image.BufferedImage
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Paths
import java.util.Base64
import java.util.Locale
import javax.imageio.ImageIO

private const val IMAGE_NOTIFICATION_GROUP = "DevEco Code Images"
private const val MAX_IMAGE_BYTES = 32 * 1024 * 1024
private const val IMAGE_CONNECT_TIMEOUT_MS = 10_000
private const val IMAGE_READ_TIMEOUT_MS = 30_000

internal class DefaultMarkdownImageRenderer(private val project: Project) : MarkdownImageRenderer {
    @Composable
    override fun RenderImage(image: MarkdownInlineNode.Image, modifier: Modifier, blockKey: String?) {
        val source = image.source
        var state by remember(source) { mutableStateOf<MarkdownImageState>(MarkdownImageState.Loading) }
        LaunchedEffect(source, project) {
            state = withContext(Dispatchers.IO) {
                val bitmap = runCatching { decodeMarkdownImage(loadImageBytes(source, project.basePath)) }
                    .getOrNull()
                if (bitmap == null) MarkdownImageState.Failed else MarkdownImageState.Loaded(bitmap)
            }
        }
        MarkdownImageBlock(project, image, state, modifier, blockKey)
    }
}

private sealed interface MarkdownImageState {
    data object Loading : MarkdownImageState

    data class Loaded(val bitmap: ImageBitmap) : MarkdownImageState

    data object Failed : MarkdownImageState
}

internal enum class MarkdownImagePhase {
    LOADING,
    LOADED,
    FAILED,
}

internal fun markdownImageAltText(image: MarkdownInlineNode.Image): String =
    plainText(image.alt).ifBlank { image.title.orEmpty() }

internal fun markdownImageLoadingText(image: MarkdownInlineNode.Image, loadingLabel: String): String =
    markdownImageAltText(image).ifBlank { loadingLabel }

internal fun markdownImageFailedText(image: MarkdownInlineNode.Image): String = markdownImageFallbackLabel(image)

internal fun markdownImageSelectionText(
    image: MarkdownInlineNode.Image,
    phase: MarkdownImagePhase,
    loadingLabel: String,
): String = when (phase) {
    MarkdownImagePhase.LOADING -> markdownImageLoadingText(image, loadingLabel)
    MarkdownImagePhase.LOADED -> ""
    MarkdownImagePhase.FAILED -> markdownImageFailedText(image)
}

private fun MarkdownImageState.phase(): MarkdownImagePhase = when (this) {
    MarkdownImageState.Loading -> MarkdownImagePhase.LOADING
    MarkdownImageState.Failed -> MarkdownImagePhase.FAILED
    is MarkdownImageState.Loaded -> MarkdownImagePhase.LOADED
}

@Composable
private fun MarkdownImageBlock(
    project: Project,
    image: MarkdownInlineNode.Image,
    state: MarkdownImageState,
    modifier: Modifier,
    blockKey: String?,
) {
    val alt = markdownImageAltText(image)
    val description = alt.ifBlank { MyMessageBundle.message("markdown.image") }
    val controller = LocalConversationSelection.current
    val dragActive = LocalSelectionDragActive.current
    val currentDragActive = rememberUpdatedState(dragActive)
    var hovered by remember(image.source) { mutableStateOf(false) }
    var menuOpen by remember(image.source) { mutableStateOf(false) }
    val focusRequester = remember { FocusRequester() }
    val menuShape = RoundedCornerShape(6.dp)
    val selectionText = markdownImageSelectionText(
        image = image,
        phase = state.phase(),
        loadingLabel = MyMessageBundle.message("markdown.image.loading"),
    )
    LaunchedEffect(controller, blockKey, selectionText) {
        if (controller != null && blockKey != null) controller.updateImageText(blockKey, selectionText)
    }

    Box(
        modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp)
            .selectionAtomBlock(blockKey)
            .pointerInput(image.source) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        when (event.type) {
                            PointerEventType.Enter -> hovered = true
                            PointerEventType.Exit -> hovered = false
                            PointerEventType.Press -> {
                                if (
                                    event.buttons.isSecondaryPressed &&
                                    !currentDragActive.value &&
                                    event.changes.none { it.isConsumed }
                                ) {
                                    event.changes.forEach { it.consume() }
                                    menuOpen = true
                                }
                            }
                        }
                    }
                }
            }
            .semantics {
                role = Role.Image
                contentDescription = description
            },
    ) {
        when (state) {
            MarkdownImageState.Loading -> Text(
                text = markdownImageLoadingText(image, MyMessageBundle.message("markdown.image.loading")),
                color = LocalMarkdownTheme.current.mutedColor,
                style = LocalMarkdownTheme.current.textStyle,
                modifier = Modifier.fillMaxWidth().height(48.dp).padding(vertical = 14.dp),
            )

            MarkdownImageState.Failed -> Text(
                text = buildImageFallback(image, onUrlClick = null, theme = LocalMarkdownTheme.current),
                color = LocalMarkdownTheme.current.mutedColor,
                style = LocalMarkdownTheme.current.textStyle,
                modifier = Modifier.fillMaxWidth(),
            )

            is MarkdownImageState.Loaded -> LoadedMarkdownImage(state.bitmap, description)
        }

        if (state is MarkdownImageState.Loaded && (hovered || menuOpen) && !dragActive) {
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(4.dp)
                    .size(20.dp)
                    .clip(menuShape)
                    .background(DevEcoTheme.popupBackground.copy(alpha = 0.92f))
                    .border(1.dp, DevEcoTheme.popupBorder, menuShape)
                    .selectionExclusion()
                    .clickable { menuOpen = true }
                    .semantics {
                        role = Role.Button
                        contentDescription = MyMessageBundle.message("markdown.image.actions")
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text("⋯", color = DevEcoTheme.muted, fontSize = 13.sp)
            }
        }

        if (menuOpen) {
            LaunchedEffect(Unit) { focusRequester.requestFocus() }
            Popup(
                popupPositionProvider = remember { AnchorPopupPositionProvider(preferAbove = false, alignEnd = true) },
                onDismissRequest = { menuOpen = false },
                properties = PopupProperties(focusable = true),
            ) {
                Column(
                    Modifier
                        .width(190.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(DevEcoTheme.popupBackground)
                        .border(1.dp, DevEcoTheme.popupBorder, RoundedCornerShape(8.dp))
                        .focusRequester(focusRequester)
                        .focusable()
                        .onPreviewKeyEvent { event ->
                            if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                                menuOpen = false
                                true
                            } else {
                                false
                            }
                        }
                        .padding(vertical = 4.dp),
                ) {
                    ImageMenuEntry(MyMessageBundle.message("markdown.image.copy")) {
                        menuOpen = false
                        copyImage(project, image.source)
                    }
                    ImageMenuEntry(MyMessageBundle.message("markdown.image.saveAs")) {
                        menuOpen = false
                        saveImageAs(project, image.source, alt)
                    }
                    ImageMenuEntry(MyMessageBundle.message("markdown.image.download")) {
                        menuOpen = false
                        downloadImage(project, image.source, alt)
                    }
                }
            }
        }
    }
}

@Composable
private fun LoadedMarkdownImage(bitmap: ImageBitmap, description: String) {
    BoxWithConstraints(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.TopStart,
    ) {
        val density = LocalDensity.current
        val naturalWidth = with(density) { bitmap.width.toDp() }
        val width = minOf(maxWidth, naturalWidth).coerceAtLeast(1.dp)
        Image(
            bitmap = bitmap,
            contentDescription = description,
            modifier = Modifier
                .width(width)
                .aspectRatio(bitmap.width.toFloat() / bitmap.height.coerceAtLeast(1))
                .clip(RoundedCornerShape(6.dp)),
            contentScale = ContentScale.Fit,
        )
    }
}

@Composable
private fun ImageMenuEntry(text: String, onClick: () -> Unit) {
    Box(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
    ) {
        Text(text, color = DevEcoTheme.muted, fontSize = 12.sp)
    }
}

private fun decodeMarkdownImage(bytes: ByteArray): ImageBitmap =
    org.jetbrains.skia.Image.makeFromEncoded(bytes).toComposeImageBitmap()

private fun copyImage(project: Project, source: String) {
    ApplicationManager.getApplication().executeOnPooledThread {
        runCatching {
            val image = ImageIO.read(loadImageBytes(source, project.basePath).inputStream())
                ?: error(MyMessageBundle.message("markdown.image.unsupported"))
            ApplicationManager.getApplication().invokeLater {
                runCatching {
                    Toolkit.getDefaultToolkit().systemClipboard.setContents(ImageTransferable(image), null)
                }.onSuccess {
                    notifyImage(project, MyMessageBundle.message("markdown.image.copy.success"), NotificationType.INFORMATION)
                }.onFailure {
                    notifyImageFailure(project, it)
                }
            }
        }.onFailure {
            notifyImageFailure(project, it)
        }
    }
}

private fun saveImageAs(project: Project, source: String, alt: String) {
    val descriptor = FileSaverDescriptor(
        MyMessageBundle.message("markdown.image.saveAs"),
        MyMessageBundle.message("markdown.image.saveAs.description"),
        "png",
        "jpg",
        "jpeg",
        "gif",
        "webp",
        "bmp",
        "svg",
    )
    val target = FileChooserFactory.getInstance()
        .createSaveFileDialog(descriptor, project)
        .save(null as com.intellij.openapi.vfs.VirtualFile?, suggestedFileName(source, alt))
        ?.file
        ?: return
    writeImage(project, source, target, notifySuccess = true)
}

private fun downloadImage(project: Project, source: String, alt: String) {
    ApplicationManager.getApplication().executeOnPooledThread {
        runCatching {
            val bytes = loadImageBytes(source, project.basePath)
            val directory = downloadsDirectory()
            val target = uniqueFile(directory, fileNameWithExtension(suggestedFileName(source, alt), bytes))
            Files.write(target.toPath(), bytes)
            notifyImage(
                project,
                MyMessageBundle.message("markdown.image.download.success", target.absolutePath),
                NotificationType.INFORMATION,
            )
        }.onFailure {
            notifyImageFailure(project, it)
        }
    }
}

private fun writeImage(project: Project, source: String, target: File, notifySuccess: Boolean) {
    ApplicationManager.getApplication().executeOnPooledThread {
        runCatching {
            val bytes = loadImageBytes(source, project.basePath)
            val destination = withImageExtension(target, bytes)
            Files.write(destination.toPath(), bytes)
            if (notifySuccess) {
                notifyImage(
                    project,
                    MyMessageBundle.message("markdown.image.save.success", destination.absolutePath),
                    NotificationType.INFORMATION,
                )
            }
        }.onFailure {
            notifyImageFailure(project, it)
        }
    }
}

private fun loadImageBytes(source: String, basePath: String?): ByteArray {
    val value = source.trim()
    if (value.isEmpty()) error(MyMessageBundle.message("markdown.image.emptySource"))
    if (value.startsWith("data:", ignoreCase = true)) return decodeDataUrl(value)

    val uri = runCatching { URI(value) }.getOrNull()
    val scheme = uri?.scheme?.lowercase(Locale.ROOT)
    if (uri != null && (scheme == "http" || scheme == "https")) return downloadBytes(uri)
    if (uri != null && scheme == "file") return Files.readAllBytes(Paths.get(uri))

    val windowsAbsolute = Regex("""^[A-Za-z]:[\\/]""").containsMatchIn(value)
    if (scheme != null && !windowsAbsolute) {
        error(MyMessageBundle.message("markdown.image.unsupportedSource", scheme))
    }

    val pathText = value.substringBefore('#').substringBefore('?')
    val path = Paths.get(pathText)
    val resolved = if (path.isAbsolute) path else Paths.get(basePath ?: "", pathText)
    return Files.readAllBytes(resolved)
}

private fun downloadBytes(uri: URI): ByteArray {
    val connection = uri.toURL().openConnection().apply {
        connectTimeout = IMAGE_CONNECT_TIMEOUT_MS
        readTimeout = IMAGE_READ_TIMEOUT_MS
        setRequestProperty("User-Agent", "DevEco Code")
    }
    try {
        if (connection is HttpURLConnection && connection.responseCode !in 200..299) {
            error(MyMessageBundle.message("markdown.image.httpError", connection.responseCode))
        }
        if (connection.contentLengthLong > MAX_IMAGE_BYTES) {
            error(MyMessageBundle.message("markdown.image.tooLarge"))
        }
        val bytes = connection.getInputStream().use { it.readNBytes(MAX_IMAGE_BYTES + 1) }
        if (bytes.size > MAX_IMAGE_BYTES) error(MyMessageBundle.message("markdown.image.tooLarge"))
        return bytes
    } finally {
        if (connection is HttpURLConnection) connection.disconnect()
    }
}

private fun decodeDataUrl(source: String): ByteArray {
    val comma = source.indexOf(',')
    if (comma < 0) error(MyMessageBundle.message("markdown.image.invalidData"))
    val metadata = source.substring(5, comma)
    val payload = source.substring(comma + 1)
    return if (metadata.split(';').any { it.equals("base64", ignoreCase = true) }) {
        Base64.getDecoder().decode(payload)
    } else {
        java.net.URLDecoder.decode(payload, StandardCharsets.UTF_8).toByteArray(StandardCharsets.UTF_8)
    }
}

private fun suggestedFileName(source: String, alt: String): String {
    val rawName = runCatching { URI(source).path }.getOrNull()
        ?.substringAfterLast('/')
        ?.takeIf { it.isNotBlank() && !it.contains(':') }
        ?: alt.substringBefore('\n').substringAfterLast('/').substringAfterLast('\\')
    val safe = rawName.replace(Regex("""[\\/:*?"<>|]"""), "_").trim().trim('.').take(120)
    return safe.ifBlank { "image" }
}

private fun fileNameWithExtension(name: String, bytes: ByteArray): String {
    val extension = imageExtension(bytes)
    val current = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
    if (current in IMAGE_EXTENSIONS) return name
    return "${name.substringBeforeLast('.', name)}.$extension"
}

private fun withImageExtension(file: File, bytes: ByteArray): File {
    val name = file.name
    val current = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
    if (current in IMAGE_EXTENSIONS) return file
    return File(file.parentFile, fileNameWithExtension(name, bytes))
}

private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "svg")

private fun imageExtension(bytes: ByteArray): String {
    fun starts(vararg prefix: Int): Boolean =
        bytes.size >= prefix.size && prefix.indices.all { (bytes[it].toInt() and 0xFF) == prefix[it] }

    return when {
        starts(0x89, 0x50, 0x4E, 0x47) -> "png"
        starts(0xFF, 0xD8, 0xFF) -> "jpg"
        starts(0x47, 0x49, 0x46, 0x38) -> "gif"
        starts(0x42, 0x4D) -> "bmp"
        bytes.size >= 12 &&
            String(bytes, 0, 4, StandardCharsets.US_ASCII) == "RIFF" &&
            String(bytes, 8, 4, StandardCharsets.US_ASCII) == "WEBP" -> "webp"
        String(bytes.take(512).toByteArray(), StandardCharsets.UTF_8).trimStart().startsWith("<svg") -> "svg"
        else -> "png"
    }
}

private fun downloadsDirectory(): File {
    val downloads = File(System.getProperty("user.home"), "Downloads")
    if (downloads.isDirectory || downloads.mkdirs()) return downloads
    return File(System.getProperty("user.home"))
}

private fun uniqueFile(directory: File, name: String): File {
    val extension = name.substringAfterLast('.', "")
    val stem = name.substringBeforeLast('.', name)
    var candidate = File(directory, name)
    var index = 1
    while (candidate.exists()) {
        val suffix = if (extension.isBlank()) "" else ".$extension"
        candidate = File(directory, "$stem ($index)$suffix")
        index++
    }
    return candidate
}

private fun notifyImageFailure(project: Project, error: Throwable) {
    val detail = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
    notifyImage(
        project,
        MyMessageBundle.message("markdown.image.failure", detail),
        NotificationType.ERROR,
    )
}

private fun notifyImage(project: Project, content: String, type: NotificationType) {
    NotificationGroupManager.getInstance()
        .getNotificationGroup(IMAGE_NOTIFICATION_GROUP)
        .createNotification(content, type)
        .notify(project)
}

private class ImageTransferable(private val image: BufferedImage) : Transferable {
    override fun getTransferDataFlavors(): Array<DataFlavor> = arrayOf(DataFlavor.imageFlavor)

    override fun isDataFlavorSupported(flavor: DataFlavor): Boolean = flavor == DataFlavor.imageFlavor

    override fun getTransferData(flavor: DataFlavor): Any {
        require(isDataFlavorSupported(flavor))
        return image
    }
}
