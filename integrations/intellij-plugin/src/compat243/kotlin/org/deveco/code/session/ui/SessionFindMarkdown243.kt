package org.deveco.code.session.ui

import androidx.compose.runtime.State
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextLayoutResult
import org.jetbrains.jewel.markdown.rendering.MarkdownBlockRenderer
import org.jetbrains.jewel.markdown.rendering.MarkdownStyling
import org.jetbrains.jewel.intui.markdown.bridge.create as createBlockRenderer

// Jewel 0.27.0 exposes no paragraph text layout, so markdown hits cannot be
// painted on the 243 line at all; a scoped body gets the default renderer and
// only matches without highlighting.
internal fun createFindAwareBlockRenderer(styling: MarkdownStyling): MarkdownBlockRenderer =
    MarkdownBlockRenderer.createBlockRenderer(styling = styling)

// 243 has no paragraph text layout, so the shared markdown-it inline path can
// only match without painting. Keep the symbol so the shared source compiles.
internal fun Modifier.drawFindHighlights(
    paragraphLayout: State<TextLayoutResult?>,
    state: SessionFindState?,
    itemId: String?,
    runKey: String,
): Modifier = this

// Jewel 0.27 paints links with their label, with no file chip to shorten it.
internal fun sessionFindMarkdownLinkText(label: String, destination: String): String = label
