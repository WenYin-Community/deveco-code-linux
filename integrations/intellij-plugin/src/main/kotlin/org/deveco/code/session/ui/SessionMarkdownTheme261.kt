package org.deveco.code.session.ui

import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.sp
import com.intellij.openapi.project.Project
import com.intellij.ui.JBColor
import org.deveco.code.DevEcoTheme
import org.deveco.code.session.ui.markdown.DefaultMarkdownImageRenderer
import org.deveco.code.session.ui.markdown.LocalMarkdownImageRenderer
import org.deveco.code.session.ui.markdown.LocalMarkdownTheme
import org.deveco.code.session.ui.markdown.MarkdownTheme
import org.deveco.code.session.ui.selection.LocalSelectionHighlightColor
import org.jetbrains.jewel.bridge.theme.retrieveEditorTextStyle
import org.jetbrains.jewel.bridge.toComposeColor

@Composable
internal fun SessionMarkdownTheme(project: Project, content: @Composable () -> Unit) {
    val textColor = JBColor(0x1E1F22, 0xF2F3F5).toComposeColor()
    val accentColor = JBColor.namedColor("Link.activeForeground", 0x589DF6).toComposeColor()
    val codeTextColor = JBColor.namedColor("Editor.foreground", 0x000000).toComposeColor()
    val codeTextStyle = retrieveEditorTextStyle().copy(color = codeTextColor)
    val baseTextStyle = TextStyle(color = textColor, fontSize = 14.sp, lineHeight = 24.sp)
    val tableBorderColor = JBColor(0xD0D7DE, 0x3C3C3C).toComposeColor()
    val tableRowBg = JBColor(0xF6F8FA, 0x2D2D2D).toComposeColor()
    val tableAltRowBg = JBColor(0xFFFFFF, 0x252525).toComposeColor()
    val isLightTheme = JBColor.namedColor("Editor.background", 0xFFFFFF)
        .toComposeColor()
        .luminance() >= 0.5f
    val selectionHighlightColor = remember(isLightTheme) {
        if (isLightTheme) Color(0xFFA6D2FF) else Color(0xFF2F5FB0).copy(alpha = 0.85f)
    }
    val selectionColors = remember(selectionHighlightColor) {
        TextSelectionColors(handleColor = selectionHighlightColor, backgroundColor = selectionHighlightColor)
    }
    val markdownTheme = MarkdownTheme(
        textStyle = baseTextStyle,
        codeTextStyle = codeTextStyle,
        linkColor = accentColor,
        mutedColor = DevEcoTheme.muted,
        inlineCodeBg = DevEcoTheme.inlineCodeBg,
        linkChipBg = DevEcoTheme.linkChipBg,
        codeBlockBg = DevEcoTheme.codeBlockBg,
        codeBlockBorder = DevEcoTheme.codeBlockBorder,
        tableBorder = tableBorderColor,
        tableHeaderBg = tableRowBg,
        tableRowBg = tableRowBg,
        tableAltRowBg = tableAltRowBg,
    )
    val imageRenderer = remember(project) { DefaultMarkdownImageRenderer(project) }
    CompositionLocalProvider(
        LocalTextSelectionColors provides selectionColors,
        LocalSelectionHighlightColor provides selectionHighlightColor,
        LocalMarkdownProject provides project,
        LocalMarkdownTheme provides markdownTheme,
        LocalMarkdownImageRenderer provides imageRenderer,
    ) {
        content()
    }
}
