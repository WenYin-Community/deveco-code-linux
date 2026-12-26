package org.deveco.code.session.ui.markdown

import androidx.compose.foundation.Image
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.dp
import org.deveco.code.session.ui.selection.LocalConversationSelection
import org.deveco.code.session.ui.selection.selectionAtomBlock
import org.scilab.forge.jlatexmath.TeXConstants
import org.scilab.forge.jlatexmath.TeXFormula
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import javax.swing.JLabel

internal const val INLINE_MATH_PLACEHOLDER_TEXT = "\uFFFC"

internal data class MarkdownMathImage(
    val bitmap: ImageBitmap,
    val widthPx: Int,
    val heightPx: Int,
)

@Composable
internal fun renderMathInline(
    math: MarkdownInlineNode.Math,
    inlineContent: MutableMap<String, InlineTextContent>,
    mathOutcomes: MutableMap<String, Boolean>,
): AnnotatedString {
    val theme = LocalMarkdownTheme.current
    val density = LocalDensity.current
    val sizePx = with(density) { theme.textStyle.fontSize.toPx() }
    val rendered = remember(math.content, sizePx, theme.textStyle.color) {
        renderMarkdownMath(math.content, display = false, sizePx, theme.textStyle.color)
    }
    mathOutcomes[math.content] = rendered == null
    if (rendered == null) return AnnotatedString("\u0024${math.content}\u0024")

    val id = "markdown-math-${inlineContent.size}-${math.content.hashCode()}"
    val width = with(density) { rendered.widthPx.toSp() }
    val height = with(density) { rendered.heightPx.toSp() }
    inlineContent[id] = InlineTextContent(
        Placeholder(width, height, PlaceholderVerticalAlign.Center),
    ) {
        Image(
            bitmap = rendered.bitmap,
            contentDescription = math.content,
            modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.Fit,
        )
    }
    return buildAnnotatedString { appendInlineContent(id, INLINE_MATH_PLACEHOLDER_TEXT) }
}

@Composable
internal fun MarkdownMathBlock(block: MarkdownBlockNode.MathBlock, blockKey: String? = null) {
    val theme = LocalMarkdownTheme.current
    val density = LocalDensity.current
    val sizePx = with(density) { theme.textStyle.fontSize.toPx() * 1.25f }
    val rendered = remember(block.content, sizePx, theme.textStyle.color) {
        renderMarkdownMath(block.content, display = true, sizePx, theme.textStyle.color)
    }
    val controller = LocalConversationSelection.current
    val failed = rendered == null
    LaunchedEffect(controller, blockKey, failed) {
        if (controller != null && blockKey != null) controller.updateBlockMathFailed(blockKey, failed)
    }
    if (rendered == null) {
        BasicText(
            text = "\u0024\u0024${block.content}\u0024\u0024",
            style = theme.codeTextStyle,
            modifier = Modifier.fillMaxWidth().selectionAtomBlock(blockKey),
        )
        return
    }

    BoxWithConstraints(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp).selectionAtomBlock(blockKey),
        contentAlignment = Alignment.Center,
    ) {
        val naturalWidth = with(density) { rendered.widthPx.toDp() }
        val width = minOf(maxWidth, naturalWidth)
        Image(
            bitmap = rendered.bitmap,
            contentDescription = block.content,
            modifier = Modifier.width(width).aspectRatio(rendered.widthPx.toFloat() / rendered.heightPx),
            contentScale = ContentScale.Fit,
        )
    }
}

internal fun renderMarkdownMath(
    latex: String,
    display: Boolean,
    sizePx: Float,
    color: Color,
): MarkdownMathImage? = runCatching {
    val formula = TeXFormula(latex)
    val style = if (display) TeXConstants.STYLE_DISPLAY else TeXConstants.STYLE_TEXT
    val icon = formula.createTeXIcon(style, sizePx, TeXConstants.ALIGN_LEFT, color.toAwt())
    val image = BufferedImage(icon.iconWidth, icon.iconHeight, BufferedImage.TYPE_INT_ARGB)
    val graphics = image.createGraphics()
    graphics.setRenderingHint(
        java.awt.RenderingHints.KEY_ANTIALIASING,
        java.awt.RenderingHints.VALUE_ANTIALIAS_ON,
    )
    graphics.setRenderingHint(
        java.awt.RenderingHints.KEY_TEXT_ANTIALIASING,
        java.awt.RenderingHints.VALUE_TEXT_ANTIALIAS_ON,
    )
    icon.paintIcon(JLabel(), graphics, 0, 0)
    graphics.dispose()

    val png = ByteArrayOutputStream().use { output ->
        ImageIO.write(image, "png", output)
        output.toByteArray()
    }
    MarkdownMathImage(
        bitmap = org.jetbrains.skia.Image.makeFromEncoded(png).toComposeImageBitmap(),
        widthPx = icon.iconWidth,
        heightPx = icon.iconHeight,
    )
}.getOrNull()

private fun Color.toAwt(): java.awt.Color = java.awt.Color(red, green, blue, alpha)
