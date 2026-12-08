package org.deveco.code.session.ui

import androidx.compose.runtime.staticCompositionLocalOf
import com.intellij.openapi.project.Project
import org.jetbrains.jewel.markdown.processing.MarkdownProcessor
import org.jetbrains.jewel.markdown.rendering.MarkdownBlockRenderer
import org.jetbrains.jewel.markdown.rendering.MarkdownStyling

internal data class MarkdownRenderStyles(
    val wrappedStyling: MarkdownStyling,
    val processor: MarkdownProcessor,
    val wrappedBlockRenderer: MarkdownBlockRenderer,
)

internal val LocalMarkdownRenderStyles = staticCompositionLocalOf<MarkdownRenderStyles> {
    error("MarkdownRenderStyles must be provided by SessionMarkdownTheme")
}

internal val LocalMarkdownProject = staticCompositionLocalOf<Project?> { null }
