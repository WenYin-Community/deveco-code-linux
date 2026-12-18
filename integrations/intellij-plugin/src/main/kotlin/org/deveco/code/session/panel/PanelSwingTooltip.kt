package org.deveco.code.session.panel

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.JBColor
import com.intellij.ui.ScreenUtil
import com.intellij.ui.awt.RelativePoint
import com.intellij.util.ui.JBInsets
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.delay
import org.deveco.code.DevEcoTheme
import org.deveco.code.platform.devEcoComposePanel
import org.jetbrains.jewel.bridge.toComposeColor
import org.jetbrains.jewel.ui.component.Text
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Insets
import java.awt.Point
import javax.swing.JComponent
import javax.swing.JPanel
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
    val textMeasurer = rememberTextMeasurer()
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
    LaunchedEffect(hovered, host, text, fontSize, fontFamily, density, textMeasurer) {
        popup?.cancel()
        popup = null
        val tooltipHost = host ?: return@LaunchedEffect
        if (!hovered) return@LaunchedEffect
        delay(TOOLTIP_SHOW_DELAY_MS)
        val cursor = pointer.value ?: return@LaunchedEffect
        popup = showPanelSwingTooltip(tooltipHost, cursor, text, fontSize, fontFamily, textMeasurer, density)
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
    textMeasurer: TextMeasurer,
    density: Density,
): JBPopup {
    val style = TextStyle(fontSize = fontSize, fontFamily = fontFamily ?: FontFamily.SansSerif)
    val scale = density.density
    val contentPadding = tooltipContentPadding()
    val horizontalPadding = with(density) {
        (contentPadding.calculateLeftPadding(LayoutDirection.Ltr) +
            contentPadding.calculateRightPadding(LayoutDirection.Ltr)).toPx()
    }
    val verticalPadding = with(density) {
        (contentPadding.calculateTopPadding() + contentPadding.calculateBottomPadding()).toPx()
    }
    val textLayout = textMeasurer.measure(
        text = text,
        style = style,
        constraints = Constraints(maxWidth = Constraints.Infinity),
    )
    // Compose measures in device pixels; Swing popups use logical points.
    val size = Dimension(
        ((textLayout.size.width + horizontalPadding) / scale).roundToInt(),
        ((textLayout.size.height + verticalPadding) / scale).roundToInt(),
    )
    val content = devEcoComposePanel {
        PanelTooltipBody(text, fontSize, fontFamily)
    }.apply { isOpaque = false }
    val container = JPanel(BorderLayout()).apply {
        isOpaque = false
        preferredSize = size
        minimumSize = size
        maximumSize = size
        add(content, BorderLayout.CENTER)
    }
    val popup = JBPopupFactory.getInstance()
        .createComponentPopupBuilder(container, content)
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

@Composable
private fun PanelTooltipBody(
    text: String,
    fontSize: TextUnit,
    fontFamily: FontFamily?,
) {
    val shape = RoundedCornerShape(JBUI.CurrentTheme.Tooltip.CORNER_RADIUS.getUnscaled().dp)
    val background = JBColor.namedColorOrNull("ToolTip.background")?.toComposeColor()
        ?: DevEcoTheme.actionTooltipBackground
    val foreground = JBColor.namedColorOrNull("ToolTip.foreground")?.toComposeColor()
        ?: DevEcoTheme.actionTooltipForeground
    Box(
        Modifier
            .background(background, shape)
            .border(TOOLTIP_BORDER_WIDTH_DP.dp, JBUI.CurrentTheme.Tooltip.borderColor().toComposeColor(), shape)
            .padding(tooltipContentPadding()),
    ) {
        Text(
            text = text,
            color = foreground,
            fontSize = fontSize,
            fontFamily = fontFamily ?: FontFamily.SansSerif,
        )
    }
}

private fun tooltipContentPadding(): PaddingValues {
    val insets = (JBUI.CurrentTheme.HelpTooltip.smallTextBorderInsets() as JBInsets).getUnscaled()
    return PaddingValues(
        start = insets.left.dp,
        top = insets.top.dp,
        end = insets.right.dp,
        bottom = insets.bottom.dp,
    )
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
