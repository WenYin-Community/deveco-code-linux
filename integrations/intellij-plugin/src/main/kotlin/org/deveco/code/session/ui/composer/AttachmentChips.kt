package org.deveco.code.session.ui.composer

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.intellij.openapi.application.ApplicationManager
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.model.prompt.PromptPart
import org.deveco.code.session.model.prompt.promptName
import org.deveco.code.session.model.prompt.promptPath
import org.deveco.code.session.ui.messages.FileIcon
import org.deveco.code.util.handCursor
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.icons.AllIconsKeys

private const val THUMB_MAX_PX = 256

internal fun decodeToImageBitmap(imageBytes: ByteArray): androidx.compose.ui.graphics.ImageBitmap? {
    val original = runCatching { javax.imageio.ImageIO.read(imageBytes.inputStream()) }.getOrNull() ?: return null
    val w = original.width
    val h = original.height
    if (w <= 0 || h <= 0) return null
    val scale = minOf(THUMB_MAX_PX.toFloat() / w, THUMB_MAX_PX.toFloat() / h, 1f)
    val tw = (w * scale).toInt().coerceAtLeast(1)
    val th = (h * scale).toInt().coerceAtLeast(1)
    val thumb = java.awt.image.BufferedImage(tw, th, java.awt.image.BufferedImage.TYPE_INT_ARGB)
    val g = thumb.createGraphics()
    try {
        g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.setRenderingHint(java.awt.RenderingHints.KEY_RENDERING, java.awt.RenderingHints.VALUE_RENDER_QUALITY)
        g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
        g.drawImage(original, 0, 0, tw, th, null)
    } finally {
        g.dispose()
    }
    val out = java.io.ByteArrayOutputStream()
    runCatching { javax.imageio.ImageIO.write(thumb, "PNG", out) }.onFailure { return null }
    val pngBytes = out.toByteArray()
    val skiaImage = runCatching { org.jetbrains.skia.Image.makeFromEncoded(pngBytes) }.getOrNull() ?: return null
    return skiaImage.toComposeImageBitmap()
}

internal fun imageBytesForPreview(image: PromptPart.Image, path: String, thumbnail: ByteArray?): ByteArray? =
    thumbnail?.takeIf { it.isNotEmpty() }
        ?: image.cachedBase64Content?.let {
            runCatching { java.util.Base64.getDecoder().decode(it) }.getOrNull()
        }
        ?: runCatching { java.io.File(path).readBytes() }.getOrNull()

// Full-resolution source for the viewer popup: the thumbnail is 256px-capped
// and upscales blurry at the popup size, so it must stay chip-only.
internal fun imageBytesForViewer(image: PromptPart.Image, path: String): ByteArray? =
    runCatching { java.io.File(path).readBytes() }.getOrNull()
        ?: image.cachedBase64Content?.let {
            runCatching { java.util.Base64.getDecoder().decode(it) }.getOrNull()
        }

@Composable
internal fun ComposerAttachments(
    attachments: List<PromptPart>,
    thumbnailFor: (String) -> ByteArray?,
    onRemove: (Int) -> Unit,
    onPreview: (ByteArray) -> Unit,
    onOpenFile: (String) -> Unit = {},
) {
    if (attachments.isNotEmpty()) {
        val openMentionReference = LocalOpenMentionReference.current
        val images = attachments.withIndex().filter { it.value is PromptPart.Image }
        val texts = attachments.withIndex().filter { it.value !is PromptPart.Image }

        if (images.isNotEmpty()) {
            FlowRow(
                Modifier.fillMaxWidth().padding(bottom = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                images.forEach { indexed ->
                    val image = indexed.value as PromptPart.Image
                    val path = image.path.orEmpty()
                    ImageThumbnail(
                        image = image,
                        path = path,
                        thumbnail = thumbnailFor(path),
                        onRemove = { onRemove(indexed.index) },
                        onPreview = {
                            ApplicationManager.getApplication().executeOnPooledThread {
                                val bytes = imageBytesForViewer(image, path)
                                bytes?.let { value ->
                                    ApplicationManager.getApplication().invokeLater { onPreview(value) }
                                }
                            }
                        },
                    )
                }
            }
        }
        if (texts.isNotEmpty()) {
            FlowRow(
                Modifier.fillMaxWidth().padding(bottom = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                texts.forEach { indexed ->
                    val part = indexed.value
                    val path = part.promptPath().orEmpty()
                    val contextPart = part as? PromptPart.Resource.Text
                    val mentionKind = contextPart?.takeIf { it.isMentionContext() }?.mentionContextKind()
                    val reference = contextPart?.mentionReference()
                    val onOpen: (() -> Unit)? = when {
                        contextPart == null -> ({ onOpenFile(path) })
                        mentionKind?.isNavigableReference == true -> ({
                            openMentionReference(mentionKind, reference.orEmpty(), part.promptName().orEmpty())
                        })
                        else -> null
                    }
                    AttachmentChip(
                        name = part.promptName().orEmpty(),
                        path = path,
                        isImage = false,
                        thumbnail = null,
                        contextKind = mentionKind,
                        onRemove = { onRemove(indexed.index) },
                        onOpen = onOpen,
                    )
                }
            }
        }
    }
}

@Composable
private fun ImageThumbnail(
    image: PromptPart.Image,
    path: String,
    thumbnail: ByteArray?,
    onRemove: () -> Unit,
    onPreview: () -> Unit,
) {
    var imageBitmap by remember { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    LaunchedEffect(path, thumbnail) {
        ApplicationManager.getApplication().executeOnPooledThread {
            val decoded = imageBytesForPreview(image, path, thumbnail)?.let { decodeToImageBitmap(it) }
            ApplicationManager.getApplication().invokeLater { imageBitmap = decoded }
        }
    }

    Box(
        modifier = Modifier.size(48.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(DevEcoTheme.popupBackground)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { onPreview() }
            .handCursor(),
    ) {
        if (imageBitmap != null) {
            Image(
                bitmap = imageBitmap!!,
                contentDescription = image.name,
                contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(6.dp)),
            )
        } else {
            Icon(
                key = AllIconsKeys.FileTypes.Image,
                contentDescription = null,
                modifier = Modifier.size(24.dp).align(Alignment.Center),
            )
        }
        // Remove button overlay
        Box(
            Modifier.align(Alignment.TopEnd).padding(2.dp)
                .clip(CircleShape)
                .background(Color(0x99000000))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) { onRemove() }
                .handCursor()
                .padding(2.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                key = AllIconsKeys.Actions.Close,
                contentDescription = "Remove image",
                modifier = Modifier.size(10.dp),
                tint = Color.White,
            )
        }
    }
}

@Composable
private fun AttachmentChip(
    name: String,
    path: String,
    isImage: Boolean,
    thumbnail: ByteArray? = null,
    contextKind: MentionKind? = null,
    onRemove: () -> Unit,
    onPreview: () -> Unit = {},
    onOpen: (() -> Unit)? = null,
) {
    val openAction = when {
        isImage && thumbnail != null -> onPreview
        !isImage -> onOpen
        else -> null
    }
    Row(
        Modifier.height(26.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(DevEcoTheme.muted.copy(alpha = 0.12f))
            .then(
                if (openAction != null)
                    Modifier
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = openAction,
                        )
                        .pointerHoverIcon(PointerIcon.Hand, overrideDescendants = true)
                else Modifier
            )
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (isImage && thumbnail != null) {
            // Thumbnail preview —a small square image with rounded corners, clickable for full view.
            val skiaImage = remember(thumbnail) { runCatching { org.jetbrains.skia.Image.makeFromEncoded(thumbnail) }.getOrNull() }
            val imageBitmap = remember(skiaImage) { skiaImage?.toComposeImageBitmap() }
            if (imageBitmap != null) {
                Image(
                    bitmap = imageBitmap,
                    contentDescription = "Thumbnail of $name",
                    modifier = Modifier.size(20.dp).clip(RoundedCornerShape(3.dp)),
                )
                Spacer(Modifier.width(4.dp))
            } else {
                Icon(
                    key = AllIconsKeys.FileTypes.Image,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                )
                Spacer(Modifier.width(4.dp))
            }
        } else if (contextKind != null) {
            MentionKindIcon(contextKind, Modifier.size(14.dp))
            Spacer(Modifier.width(4.dp))
        } else {
            FileIcon(filePath = path, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(4.dp))
        }
        Text(
            name,
            color = DevEcoTheme.attachmentNameFg,
            fontSize = 13.sp,
            lineHeight = 16.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 180.dp),
        )
        Spacer(Modifier.width(4.dp))
        Box(
            Modifier.clip(CircleShape)
                .clickable { onRemove() }
                .handCursor()
                .padding(2.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                key = AllIconsKeys.Actions.Close,
                contentDescription = "Remove attachment",
                modifier = Modifier.size(12.dp),
            )
        }
    }
}
