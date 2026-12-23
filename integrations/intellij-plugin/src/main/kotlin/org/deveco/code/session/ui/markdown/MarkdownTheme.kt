package org.deveco.code.session.ui.markdown

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp
import org.deveco.code.DevEcoTheme

internal data class MarkdownTheme(
    val textStyle: TextStyle,
    val codeTextStyle: TextStyle,
    val linkColor: Color,
    val mutedColor: Color,
    val inlineCodeBg: Color,
    val linkChipBg: Color,
    val codeBlockBg: Color,
    val codeBlockBorder: Color,
    val tableBorder: Color,
    val tableHeaderBg: Color,
    val tableRowBg: Color,
    val tableAltRowBg: Color,
) {
    companion object {
        fun default(): MarkdownTheme = MarkdownTheme(
            textStyle = TextStyle(color = DevEcoTheme.cardFg, fontSize = 14.sp),
            codeTextStyle = TextStyle(
                color = DevEcoTheme.cardFg,
                fontFamily = FontFamily.Monospace,
                fontSize = 13.sp,
            ),
            linkColor = DevEcoTheme.linkAccent,
            mutedColor = DevEcoTheme.muted,
            inlineCodeBg = DevEcoTheme.inlineCodeBg,
            linkChipBg = DevEcoTheme.linkChipBg,
            codeBlockBg = DevEcoTheme.codeBlockBg,
            codeBlockBorder = DevEcoTheme.codeBlockBorder,
            tableBorder = DevEcoTheme.popupBorder.copy(alpha = 0.55f),
            tableHeaderBg = DevEcoTheme.subtleOverlay,
            tableRowBg = DevEcoTheme.panel,
            tableAltRowBg = DevEcoTheme.panel,
        )
    }
}

internal val LocalMarkdownTheme = staticCompositionLocalOf { MarkdownTheme.default() }

internal interface MarkdownImageRenderer {
    @Composable
    fun RenderImage(image: MarkdownInlineNode.Image, modifier: Modifier, blockKey: String? = null)
}

internal val LocalMarkdownImageRenderer = staticCompositionLocalOf<MarkdownImageRenderer?> { null }
