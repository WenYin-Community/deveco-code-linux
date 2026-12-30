package org.deveco.code.session.panel

import androidx.compose.ui.geometry.Rect
import com.intellij.openapi.ui.popup.MaskProvider
import com.intellij.ui.ScreenUtil
import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.DevEcoHttpApi
import java.awt.Dimension
import java.awt.Rectangle
import java.awt.Shape
import java.awt.geom.Area
import java.awt.geom.RoundRectangle2D
import javax.swing.JComponent
import kotlin.math.roundToInt

/**
 * Geometry of one popup window in the panel host's user-space coordinates.
 * [submenuOnLeft] only matters for the connected range menu: the commit pane
 * flips to the left of the main menu when the screen's right edge is close.
 */
internal data class PickerPopupBounds(
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
    val submenuOnLeft: Boolean = false,
) {
    fun toRectangle(): Rectangle = Rectangle(x, y, width, height)
}

/**
 * Clips the connected range popup to the cards it actually shows. The popup
 * window grows to the commit pane's height when expanded, while the menu card
 * keeps its own height; the area under the menu stays transparent instead of
 * painting an empty strip.
 */
internal class RangePopupMask(
    private val menuWidth: Int,
    private val menuHeight: Int,
    private val submenuWidth: Int,
    private val submenuOnLeft: Boolean,
    private val gap: Int = 4,
    private val cornerRadius: Float = 6f,
) : MaskProvider {
    var expanded: Boolean = false
    var submenuHeight: Int = 0

    override fun getMask(size: Dimension): Shape {
        val shape = Area()
        if (!expanded) {
            shape.add(card(0, 0, menuWidth, menuHeight))
            return shape
        }
        val menuX = if (submenuOnLeft) submenuWidth + gap else 0
        val submenuX = if (submenuOnLeft) 0 else menuWidth + gap
        shape.add(card(menuX, 0, menuWidth, menuHeight))
        shape.add(card(submenuX, 0, submenuWidth, submenuHeight))
        return shape
    }

    private fun card(x: Int, y: Int, width: Int, height: Int): Area {
        val area = Area()
        if (width <= 0 || height <= 0) return area
        val arc = cornerRadius * 2f
        area.add(
            Area(
                RoundRectangle2D.Float(
                    x.toFloat(),
                    y.toFloat(),
                    width.toFloat(),
                    height.toFloat(),
                    arc,
                    arc,
                ),
            ),
        )
        return area
    }
}

/**
 * Places a popup below [anchor] inside [container] (the usable screen area in
 * host coordinates), flipping above when the bottom is full and keeping the
 * whole window inside the screen. When [submenuWidth] is non-zero the popup is
 * one connected two-pane window: the submenu sits right of the menu, or left
 * of it when the right side cannot fit. Sizes are in the same units as the
 * host rectangle (AWT user-space pixels, which equal dp at 100% scaling).
 */
internal fun pickerPopupBounds(
    anchor: Rectangle,
    container: Rectangle,
    menuWidth: Int,
    menuHeight: Int,
    submenuWidth: Int = 0,
    submenuHeight: Int = 0,
    alignEnd: Boolean = false,
    gap: Int = 2,
): PickerPopupBounds {
    val areaWidth = container.width.coerceAtLeast(1)
    val areaHeight = container.height.coerceAtLeast(1)
    val left = container.x
    val right = container.x + areaWidth
    val top = container.y
    val bottom = container.y + areaHeight

    val menuWidthFitted = menuWidth.coerceAtMost(areaWidth)
    val submenuWidthFitted =
        if (submenuWidth > 0) submenuWidth.coerceAtMost((areaWidth - menuWidthFitted).coerceAtLeast(0)) else 0
    val totalWidth = menuWidthFitted + submenuWidthFitted
    val height = maxOf(menuHeight, submenuHeight).coerceIn(1, areaHeight)

    var submenuOnLeft = false
    val preferredX =
        when {
            submenuWidthFitted > 0 && anchor.x + totalWidth <= right -> anchor.x

            submenuWidthFitted > 0 && anchor.x - submenuWidthFitted >= left -> {
                submenuOnLeft = true
                anchor.x - submenuWidthFitted
            }

            submenuWidthFitted > 0 -> right - totalWidth

            alignEnd -> anchor.x + anchor.width - totalWidth

            else -> anchor.x
        }
    val x = preferredX.coerceIn(left, (right - totalWidth).coerceAtLeast(left))

    val below = anchor.y + anchor.height + gap
    val above = anchor.y - height - gap
    val y =
        when {
            below + height <= bottom -> below
            above >= top -> above
            else -> (bottom - height).coerceAtLeast(top)
        }
    return PickerPopupBounds(x, y, totalWidth, height, submenuOnLeft)
}

/** Compose window pixels to the host's user-space coordinates. */
internal fun logicalAnchor(anchor: Rect, density: Float): Rectangle {
    val scale = density.takeIf { it > 0f } ?: 1f
    return Rectangle(
        (anchor.left / scale).roundToInt(),
        (anchor.top / scale).roundToInt(),
        ((anchor.right - anchor.left) / scale).roundToInt(),
        ((anchor.bottom - anchor.top) / scale).roundToInt(),
    )
}

/** Usable screen rectangle relative to the panel host, so popups can cross it. */
internal fun screenBoundsInHost(host: JComponent): Rectangle? {
    val origin = host.locationOnScreen ?: return null
    val screen = ScreenUtil.getScreenRectangle(origin)
    return Rectangle(screen.x - origin.x, screen.y - origin.y, screen.width, screen.height)
}

/** `refs/heads/feature/x` → `feature/x`; remote refs keep their remote prefix. */
internal fun shortRefName(ref: String): String = when {
    ref.startsWith("refs/heads/") -> ref.removePrefix("refs/heads/")
    ref.startsWith("refs/remotes/") -> ref.removePrefix("refs/remotes/")
    else -> ref
}

/** Case-insensitive branch search over the display name and the full ref. */
internal fun filterBranches(
    branches: List<DevEcoHttpApi.VcsBranchInfo>,
    query: String,
): List<DevEcoHttpApi.VcsBranchInfo> {
    val needle = query.trim().lowercase()
    if (needle.isEmpty()) return branches
    return branches.filter { branch ->
        branch.name.lowercase().contains(needle) || branch.ref.lowercase().contains(needle)
    }
}

internal fun currentBranchLabel(info: DevEcoHttpApi.VcsInfo): String {
    val name = info.branch?.takeIf { it.isNotBlank() } ?: info.headOid?.take(7)
    return if (name != null) {
        MyMessageBundle.message("panel.changes.branch.current", name)
    } else {
        MyMessageBundle.message("panel.changes.vcs.detached")
    }
}

/** What the source chip shows: the checked-out branch or the fixed ref. */
internal fun branchSourceLabel(source: BranchEndpoint, info: DevEcoHttpApi.VcsInfo): String = when (source) {
    BranchEndpoint.Current -> currentBranchLabel(info)
    is BranchEndpoint.Fixed -> shortRefName(source.ref)
}

private fun commitSummaryText(shortOid: String, subject: String?, merge: Boolean): String {
    val base = MyMessageBundle.message("panel.changes.vcs.commit", shortOid)
    val withSubject = if (subject.isNullOrBlank()) base else "$base · $subject"
    return if (merge) "$withSubject · ${MyMessageBundle.message("panel.changes.vcs.mergeCommit")}" else withSubject
}

/** The context line above the file list for the committed range. */
internal fun commitScopeSummary(
    selection: ChangesSelection,
    resolution: DevEcoHttpApi.VcsResolution?,
    info: DevEcoHttpApi.VcsInfo,
): String = when (val commit = selection.commit) {
    is CommitChoice.Pinned -> {
        val subject =
            commit.subject.ifBlank {
                if (resolution?.commitOid == commit.oid) resolution.subject.orEmpty() else ""
            }
        val matching =
            resolution?.takeIf { it.kind == "committed" && it.commitOid == commit.oid }
        commitSummaryText(commit.shortOid, subject, matching?.parentCount?.let { it > 1 } == true)
    }

    CommitChoice.FollowHead -> {
        val resolved = resolution?.takeIf { it.kind == "committed" && !it.commitOid.isNullOrBlank() }
        if (resolved != null) {
            commitSummaryText(resolved.commitOid!!.take(7), resolved.subject, resolved.parentCount > 1)
        } else {
            val branch = info.branch ?: MyMessageBundle.message("panel.changes.vcs.detached")
            MyMessageBundle.message(
                "panel.changes.vcs.rangeContext",
                branch,
                MyMessageBundle.message("panel.changes.range.committed"),
            )
        }
    }
}
