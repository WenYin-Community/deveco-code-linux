package org.deveco.code.session.panel

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.JBColor
import com.intellij.ui.ScreenUtil
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBInsets
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.delay
import org.deveco.code.DevEcoTheme
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Insets
import java.awt.LayoutManager
import java.awt.Point
import java.awt.RenderingHints
import javax.swing.BorderFactory
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import kotlin.math.roundToInt

private const val TOOLTIP_SHOW_DELAY_MS = 500L
private const val TOOLTIP_OFFSET_RIGHT = 4
private const val TOOLTIP_OFFSET_BELOW = 24
private const val TOOLTIP_BORDER_WIDTH_DP = 1

/**
 * Hover tooltip hosted in a native JBPopup anchored to [LocalPanelSwingHost].
 * A Compose or Jewel tooltip is drawn on the panel's Skia canvas, which the
 * terminal, browser, diff and file-preview `SwingPanel` interop paints over, so
 * those tooltips disappear under the active tab's content. The native window
 * always floats above the interop surface.
 *
 * The body mirrors the IDE `ToolTip` look (single-line text, theme padding,
 * corner radius, border and colors) so it matches the Jewel tooltips used
 * elsewhere in the IDE.
 *
 * After the show delay the popup is placed once from the pointer hotspot, then
 * stays put: moving inside the control does not move it, leaving the control
 * hides it.
 */
@Composable
internal fun PanelSwingTooltip(
    text: String,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = 12.sp,
    fontFamily: FontFamily? = null,
    content: @Composable () -> Unit,
) {
    val host = LocalPanelSwingHost.current
    val density = LocalDensity.current
    var hovered by remember { mutableStateOf(false) }
    val pointer = remember { mutableStateOf<Offset?>(null) }
    var nodeOrigin by remember { mutableStateOf<Offset?>(null) }
    var popup by remember { mutableStateOf<JBPopup?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            popup?.cancel()
            popup = null
        }
    }
    LaunchedEffect(hovered, host, text, fontSize, fontFamily, density) {
        popup?.cancel()
        popup = null
        val tooltipHost = host ?: return@LaunchedEffect
        if (!hovered) return@LaunchedEffect
        delay(TOOLTIP_SHOW_DELAY_MS)
        val cursor = pointer.value ?: return@LaunchedEffect
        popup = showPanelSwingTooltip(tooltipHost, cursor, text, fontSize, fontFamily, density)
    }
    Box(
        modifier
            .onGloballyPositioned { nodeOrigin = it.boundsInWindow().topLeft }
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        when (event.type) {
                            PointerEventType.Enter, PointerEventType.Move -> {
                                hovered = true
                                val position = event.changes.firstOrNull()?.position
                                val origin = nodeOrigin
                                if (position != null && origin != null && !position.x.isNaN() && !position.y.isNaN()) {
                                    pointer.value = origin + position
                                }
                            }
                            PointerEventType.Exit -> hovered = false
                            else -> Unit
                        }
                    }
                }
            },
    ) {
        content()
    }
}

private fun showPanelSwingTooltip(
    host: JComponent,
    cursor: Offset,
    text: String,
    fontSize: TextUnit,
    fontFamily: FontFamily?,
    density: Density,
): JBPopup {
    val scale = density.density
    val insets = tooltipInsets()
    val background = JBColor.namedColorOrNull("ToolTip.background")
        ?: Color(DevEcoTheme.actionTooltipBackground.toArgb(), true)
    val foreground = JBColor.namedColorOrNull("ToolTip.foreground")
        ?: Color(DevEcoTheme.actionTooltipForeground.toArgb(), true)
    val label = JBLabel(text, SwingConstants.CENTER).apply {
        isOpaque = false
        this.foreground = foreground
        font = tooltipFont(fontSize, fontFamily)
        border = BorderFactory.createEmptyBorder(insets.top, insets.left, insets.bottom, insets.right)
    }
    val container = TooltipBodyPanel(BorderLayout(), background, JBUI.CurrentTheme.Tooltip.borderColor()).apply {
        add(label, BorderLayout.CENTER)
    }
    val size = container.preferredSize
    val popup = JBPopupFactory.getInstance()
        .createComponentPopupBuilder(container, container)
        .setRequestFocus(false)
        .setFocusable(false)
        .setResizable(false)
        .setMovable(false)
        .setShowBorder(false)
        .setShowShadow(true)
        .setCancelOnClickOutside(true)
        .setCancelOnOtherWindowOpen(true)
        .setCancelOnWindowDeactivation(true)
        .setNormalWindowLevel(true)
        .setCancelKeyEnabled(false)
        .setFocusOwners(arrayOf(host))
        .createPopup()
    popup.setSize(size)
    popup.show(RelativePoint.fromScreen(panelTooltipScreenPoint(host, cursor, size, scale)))
    return popup
}

private fun tooltipFont(fontSize: TextUnit, fontFamily: FontFamily?): Font {
    val base = JBUI.Fonts.label()
    val family = if (fontFamily == FontFamily.Monospace) Font.MONOSPACED else base.family
    val size = fontSize.value.takeIf { it.isFinite() && it > 0f } ?: 12f
    return JBUI.Fonts.create(family, size.roundToInt())
}

private fun tooltipInsets(): Insets =
    (JBUI.CurrentTheme.HelpTooltip.smallTextBorderInsets() as JBInsets).getUnscaled()

private class TooltipBodyPanel(
    layout: LayoutManager,
    private val fill: Color,
    private val outline: Color,
) : JPanel(layout) {
    init {
        isOpaque = false
        border = BorderFactory.createEmptyBorder(
            TOOLTIP_BORDER_WIDTH_DP,
            TOOLTIP_BORDER_WIDTH_DP,
            TOOLTIP_BORDER_WIDTH_DP,
            TOOLTIP_BORDER_WIDTH_DP,
        )
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        val arc = JBUI.CurrentTheme.Tooltip.CORNER_RADIUS.getUnscaled().roundToInt()
        g2.color = fill
        g2.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)
        g2.color = outline
        g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
        g2.dispose()
    }
}

/**
 * Fixed screen location for the popup: below-right of the pointer hotspot by
 * default, mirroring to the left of the hotspot when the screen right edge
 * leaves no room, and flipping above the hotspot when the bottom edge does.
 * Either axis is clamped to the screen work area.
 */
internal fun panelTooltipScreenPoint(host: JComponent, cursor: Offset, size: Dimension, scale: Float): Point {
    val cursorScreen = RelativePoint(host, cursor.toLogical(scale)).getScreenPoint()
    val screen = ScreenUtil.getScreenRectangle(cursorScreen)
    val insets = SwingUtilities.getWindowAncestor(host)?.graphicsConfiguration
        ?.let { ScreenUtil.getScreenInsets(it) }
        ?: Insets(0, 0, 0, 0)
    val minX = screen.x + insets.left
    val screenRight = screen.x + screen.width - insets.right
    val maxX = (screenRight - size.width).coerceAtLeast(minX)
    val minY = screen.y + insets.top
    val maxY = screen.y + screen.height - insets.bottom
    val rightX = cursorScreen.x + TOOLTIP_OFFSET_RIGHT
    val x = if (rightX + size.width <= screenRight) rightX else cursorScreen.x - TOOLTIP_OFFSET_RIGHT - size.width
    val below = cursorScreen.y + TOOLTIP_OFFSET_BELOW
    val y = if (below + size.height <= maxY) below else cursorScreen.y - TOOLTIP_OFFSET_BELOW - size.height
    return Point(x.coerceIn(minX, maxX), y.coerceIn(minY, maxY))
}

private fun Offset.toLogical(scale: Float): Point = Point((x / scale).roundToInt(), (y / scale).roundToInt())
