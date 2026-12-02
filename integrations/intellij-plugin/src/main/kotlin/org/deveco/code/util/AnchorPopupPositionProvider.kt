package org.deveco.code.util

import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.window.PopupPositionProvider

/**
 * Anchors a popup to one edge of its anchor, flipping to the other side when
 * the preferred one does not fit and otherwise picking whichever has more
 * room. Shared by the composer popups (above, left-aligned) and the extension
 * panel's tab overflow list (below, right-aligned) so both keep the platform's
 * placement behaviour instead of each re-deriving it.
 */
internal class AnchorPopupPositionProvider(private val preferAbove: Boolean, private val alignEnd: Boolean = false) :
    PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val gap = 4
        val x = if (alignEnd) anchorBounds.right - popupContentSize.width else anchorBounds.left
        val clampedX = x.coerceIn(0, (windowSize.width - popupContentSize.width).coerceAtLeast(0))

        val aboveY = anchorBounds.top - popupContentSize.height - gap
        val belowY = anchorBounds.bottom + gap
        if (preferAbove && aboveY >= 0) return IntOffset(clampedX, aboveY)
        if (!preferAbove && belowY + popupContentSize.height <= windowSize.height) {
            return IntOffset(clampedX, belowY)
        }
        if (preferAbove && belowY + popupContentSize.height <= windowSize.height) {
            return IntOffset(clampedX, belowY)
        }
        if (!preferAbove && aboveY >= 0) return IntOffset(clampedX, aboveY)

        val spaceAbove = anchorBounds.top - gap
        val spaceBelow = windowSize.height - anchorBounds.bottom - gap
        return if (spaceAbove >= spaceBelow) {
            IntOffset(clampedX, maxOf(0, aboveY))
        } else {
            IntOffset(clampedX, maxOf(0, windowSize.height - popupContentSize.height - gap))
        }
    }
}
