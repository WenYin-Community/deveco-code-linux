package org.deveco.code.session.ui.messages.tool.output

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.model.SESSION_FIND_TOOL_BODY_RUN
import org.deveco.code.session.ui.findHighlightedText
import org.deveco.code.session.ui.findHitReveal
import org.deveco.code.session.ui.rememberFindHitLayout
import org.deveco.code.session.ui.messages.ToolOutputViewport
import org.deveco.code.session.ui.selection.selectionIdentityBlock
import org.deveco.code.session.ui.selection.toolOutputKey
import org.jetbrains.jewel.ui.component.Text

internal val LocalToolOutputSelectionItemId = staticCompositionLocalOf<String?> { null }

internal fun derivedToolOutputKey(itemId: String?, text: String): String? =
    itemId?.takeIf { text.isNotBlank() }?.let(::toolOutputKey)

@Composable
internal fun ToolTextOutput(
    backgroundColor: Color = DevEcoTheme.toolOutputBg,
    borderColor: Color = DevEcoTheme.toolOutputBorder,
    selectionItemId: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(DevEcoTheme.toolOutputRadius.dp)
    Box(
        Modifier
            .fillMaxWidth()
            .padding(start = DevEcoTheme.toolIndent.dp)
            .clip(shape)
            .background(backgroundColor)
            .border(1.dp, borderColor, shape),
    ) {
        CompositionLocalProvider(LocalToolOutputSelectionItemId provides selectionItemId) {
            ToolOutputViewport(
                contentPadding = PaddingValues(
                    horizontal = DevEcoTheme.toolOutputPaddingH.dp,
                    vertical = 4.dp,
                ),
                viewportKey = selectionItemId,
                content = content,
            )
        }
    }
}

@Composable
internal fun ToolEmptyOutput() {
    ToolTextOutput {
        Text(
            MyMessageBundle.message("message.noOutput"),
            color = DevEcoTheme.muted,
            fontSize = 13.sp,
            lineHeight = 18.sp,
        )
    }
}

@Composable
internal fun ToolPlainTextOutput(
    text: String, runKey: String = SESSION_FIND_TOOL_BODY_RUN,
    blockKey: String? = null, viewportKey: String? = null,
) {
    val hitLayout = rememberFindHitLayout()
    val scopedId = LocalToolOutputSelectionItemId.current
    val resolvedBlockKey = blockKey ?: derivedToolOutputKey(scopedId, text)
    val viewport = viewportKey ?: scopedId
    Text(
        text = findHighlightedText(text, runKey),
        color = DevEcoTheme.foreground,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        onTextLayout = { hitLayout.value = it },
        modifier = Modifier.fillMaxWidth().selectionIdentityBlock(resolvedBlockKey, hitLayout, text, viewport)
            .findHitReveal(runKey, hitLayout),
    )
}
