package org.deveco.code.session.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.window.PopupPositionProvider
import org.deveco.code.DevEcoTheme
import org.deveco.code.session.ui.selection.LocalSelectionDragActive
import org.jetbrains.jewel.ui.component.Text

@Composable
internal fun TooltipPopup(
    text: String,
    maxWidth: Dp? = null,
    fontFamily: FontFamily? = null,
) {
    if (LocalSelectionDragActive.current) return
    Popup(
        popupPositionProvider = ActionTooltipPositionProvider,
        properties = PopupProperties(focusable = false, dismissOnClickOutside = false),
    ) {
        TooltipContent(text, maxWidth, fontFamily)
    }
}

@Composable
internal fun TooltipContent(
    text: String,
    maxWidth: Dp? = null,
    fontFamily: FontFamily? = null,
) {
    DisableSelection {
        Box(
            Modifier
                .then(if (maxWidth != null) Modifier.widthIn(max = maxWidth) else Modifier)
                .clip(RoundedCornerShape(4.dp))
                .background(DevEcoTheme.actionTooltipBackground)
                .border(1.dp, DevEcoTheme.popupBorder, RoundedCornerShape(4.dp))
                .padding(horizontal = 8.dp, vertical = 4.dp),
        ) {
            Text(
                text = text,
                color = DevEcoTheme.actionTooltipForeground,
                fontSize = 11.sp,
                fontFamily = fontFamily ?: FontFamily.SansSerif,
            )
        }
    }
}

private object ActionTooltipPositionProvider : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        // Show below the anchor, horizontally centered on it; flip above when the
        // window bottom leaves no room, instead of clamping onto the anchor itself.
        val x = anchorBounds.left + anchorBounds.width / 2 - popupContentSize.width / 2
        val yBelow = anchorBounds.bottom + 6
        val y = if (yBelow + popupContentSize.height <= windowSize.height) {
            yBelow
        } else {
            (anchorBounds.top - popupContentSize.height - 6).coerceAtLeast(0)
        }
        return IntOffset(
            x.coerceIn(0, (windowSize.width - popupContentSize.width).coerceAtLeast(0)),
            y,
        )
    }
}
