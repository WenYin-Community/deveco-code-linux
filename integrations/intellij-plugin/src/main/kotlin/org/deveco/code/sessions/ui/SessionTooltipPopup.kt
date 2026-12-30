package org.deveco.code.sessions.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.intellij.openapi.application.ApplicationActivationListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.ScreenUtil
import com.intellij.ui.awt.RelativePoint
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.delay
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.platform.devEcoComposePanel
import org.jetbrains.jewel.foundation.LocalComponent
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.Insets
import java.awt.Point
import java.awt.Window
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingUtilities
import kotlin.math.roundToInt

private const val TOOLTIP_SHOW_DELAY_MS = 180L
private const val TOOLTIP_GAP = 6
private const val TOOLTIP_PADDING_HORIZONTAL_DP = 10f
private const val TOOLTIP_PADDING_VERTICAL_DP = 9f
private const val TOOLTIP_MIN_WIDTH_DP = 196f
private const val TOOLTIP_MAX_WIDTH_DP = 272f
private const val TOOLTIP_WIDTH_SLACK_DP = 6f
private const val TOOLTIP_HEIGHT_SLACK_DP = 2f
private const val TOOLTIP_TITLE_MEASURE_SLACK_DP = 8f
private const val TOOLTIP_ICON_WIDTH_DP = 14f
private const val TOOLTIP_ICON_GAP_DP = 6f
private const val TOOLTIP_INFO_ROW_HEIGHT_DP = 16f
private const val TOOLTIP_ROW_GAP_DP = 5f

@Composable
internal fun SessionHoverTooltip(
    visible: Boolean,
    anchorX: Int?,
    rowTop: Int?,
    size: Dimension?,
    title: String,
    updatedAt: String?,
) {
    val host = LocalComponent.current
    var popup by remember { mutableStateOf<JBPopup?>(null) }
    val dismiss = {
        val toCancel = popup
        popup = null
        // Deferred: onDispose fires inside the Swing paint pass, and a synchronous popup
        // teardown can block the EDT in native input-method lookup on macOS.
        if (toCancel != null) {
            ApplicationManager.getApplication().invokeLater { toCancel.cancel() }
        }
    }

    DisposableEffect(Unit) {
        onDispose(dismiss)
    }
    DisposableEffect(visible, host) {
        if (!visible) return@DisposableEffect onDispose {}
        val window = SwingUtilities.getWindowAncestor(host)
        val listener = object : WindowAdapter() {
            override fun windowDeactivated(e: WindowEvent) = dismiss()
            override fun windowLostFocus(e: WindowEvent) = dismiss()
            override fun windowIconified(e: WindowEvent) = dismiss()
            override fun windowClosed(e: WindowEvent) = dismiss()
        }
        window?.addWindowFocusListener(listener)
        window?.addWindowListener(listener)
        onDispose {
            window?.removeWindowFocusListener(listener)
            window?.removeWindowListener(listener)
            dismiss()
        }
    }
    DisposableEffect(visible) {
        if (!visible) return@DisposableEffect onDispose {}
        val connection = ApplicationManager.getApplication().messageBus.connect()
        connection.subscribe(
            ApplicationActivationListener.TOPIC,
            object : ApplicationActivationListener {
                override fun applicationDeactivated(frame: com.intellij.openapi.wm.IdeFrame) {
                    ApplicationManager.getApplication().invokeLater(dismiss)
                }

                override fun delayedApplicationDeactivated(window: Window) {
                    ApplicationManager.getApplication().invokeLater(dismiss)
                }
            },
        )
        onDispose { connection.disconnect() }
    }
    LaunchedEffect(visible, host, anchorX, rowTop, size, title, updatedAt) {
        dismiss()
        if (!visible || anchorX == null || rowTop == null || size == null) return@LaunchedEffect
        delay(TOOLTIP_SHOW_DELAY_MS)
        if (!isHostWindowActive(host)) return@LaunchedEffect
        popup = showSessionTooltipPopup(
            host = host,
            anchor = Point(anchorX + JBUI.scale(TOOLTIP_GAP), rowTop),
            size = size,
            title = title,
            updatedAt = updatedAt,
        )
    }
}

private fun showSessionTooltipPopup(
    host: JComponent,
    anchor: Point,
    size: Dimension,
    title: String,
    updatedAt: String?,
): JBPopup {
    val content = devEcoComposePanel {
        SessionTooltipCard(title = title, updatedAt = updatedAt)
    }.apply { makeTransparent() }
    val container = JPanel(BorderLayout()).apply {
        makeTransparent()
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
        .setShowShadow(false)
        .setCancelOnClickOutside(true)
        .setCancelOnOtherWindowOpen(true)
        .setCancelOnWindowDeactivation(true)
        .setNormalWindowLevel(true)
        .setCancelKeyEnabled(false)
        .setFocusOwners(arrayOf(host))
        .createPopup()
    popup.setSize(size)
    popup.content.makeTransparent()
    popup.show(RelativePoint(host, anchor))
    // AbstractPopup.show() shifts a popup that would cross the screen bottom up over the
    // hovered row (anchor.y is the row's top edge). The popup window then sits under the
    // pointer, the row loses hover, the tooltip dismisses, hover returns, and the cycle
    // flickers. Override with a location that already fits: unchanged when there is room
    // below, otherwise flipped fully above the row so it never covers the row.
    popup.setLocation(sessionTooltipLocation(host, anchor, size))
    return popup
}

internal fun sessionTipFlipsAbove(host: JComponent, anchor: Point, size: Dimension): Boolean {
    val screenPoint = RelativePoint(host, anchor).getScreenPoint()
    val screen = ScreenUtil.getScreenRectangle(screenPoint)
    val insets = SwingUtilities.getWindowAncestor(host)?.graphicsConfiguration
        ?.let { ScreenUtil.getScreenInsets(it) }
        ?: Insets(0, 0, 0, 0)
    return screenPoint.y + size.height > screen.y + screen.height - insets.bottom
}

private fun sessionTooltipLocation(host: JComponent, anchor: Point, size: Dimension): Point {
    val screenPoint = RelativePoint(host, anchor).getScreenPoint()
    val screen = ScreenUtil.getScreenRectangle(screenPoint)
    val insets = SwingUtilities.getWindowAncestor(host)?.graphicsConfiguration
        ?.let { ScreenUtil.getScreenInsets(it) }
        ?: Insets(0, 0, 0, 0)
    val minX = screen.x + insets.left
    val minY = screen.y + insets.top
    val maxX = (screen.x + screen.width - insets.right - size.width).coerceAtLeast(minX)
    val x = screenPoint.x.coerceIn(minX, maxX)
    val y = if (sessionTipFlipsAbove(host, anchor, size)) {
        screenPoint.y - size.height
    } else {
        screenPoint.y
    }
    return Point(x, y.coerceAtLeast(minY))
}

internal fun sessionTooltipPopupSize(
    textMeasurer: TextMeasurer,
    density: Density,
    title: String,
    updatedAt: String?,
): Dimension {
    val timestamp = sessionUpdatedTimestamp(updatedAt)
    val infoText = MyMessageBundle.message("session.tooltip.localComputer")
    val updatedText = timestamp?.let { MyMessageBundle.message("session.tooltip.updatedAt", it) }
    val paddingHorizontal = with(density) { TOOLTIP_PADDING_HORIZONTAL_DP.dp.toPx() }
    val paddingVertical = with(density) { TOOLTIP_PADDING_VERTICAL_DP.dp.toPx() }
    val minWidth = with(density) { TOOLTIP_MIN_WIDTH_DP.dp.toPx() }
    val maxWidth = with(density) { TOOLTIP_MAX_WIDTH_DP.dp.toPx() }
    val widthSlack = with(density) { TOOLTIP_WIDTH_SLACK_DP.dp.toPx() }
    val heightSlack = with(density) { TOOLTIP_HEIGHT_SLACK_DP.dp.toPx() }
    val titleMeasureSlack = with(density) { TOOLTIP_TITLE_MEASURE_SLACK_DP.dp.toPx() }
    val iconWidth = with(density) { TOOLTIP_ICON_WIDTH_DP.dp.toPx() }
    val iconGap = with(density) { TOOLTIP_ICON_GAP_DP.dp.toPx() }
    val rowGap = with(density) { TOOLTIP_ROW_GAP_DP.dp.toPx() }
    val infoRowHeight = with(density) { TOOLTIP_INFO_ROW_HEIGHT_DP.dp.toPx() }
    val titleStyle = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Medium)
    val infoStyle = TextStyle(fontSize = 12.sp)
    val maxContentWidth = (maxWidth - paddingHorizontal * 2 - widthSlack - titleMeasureSlack).coerceAtLeast(0f)
    val titleLayout = textMeasurer.measure(
        text = title,
        style = titleStyle,
        overflow = TextOverflow.Ellipsis,
        maxLines = 2,
        constraints = Constraints(maxWidth = maxContentWidth.roundToInt()),
    )
    val infoWidth = textMeasurer.measure(
        text = infoText,
        style = infoStyle,
        constraints = Constraints(maxWidth = Constraints.Infinity),
    ).size.width.toFloat() + iconWidth + iconGap
    val updatedWidth = updatedText?.let {
        textMeasurer.measure(
            text = it,
            style = infoStyle,
            constraints = Constraints(maxWidth = Constraints.Infinity),
        ).size.width.toFloat() + iconWidth + iconGap
    } ?: 0f
    val contentWidth = maxOf(
        titleLayout.size.width.toFloat(),
        infoWidth,
        updatedWidth,
    )
    val width = (contentWidth + paddingHorizontal * 2 + widthSlack)
        .coerceIn(minWidth, maxWidth)
    val contentHeight = paddingVertical * 2 + heightSlack +
        titleLayout.size.height +
        rowGap +
        infoRowHeight +
        if (updatedText != null) rowGap + infoRowHeight else 0f
    // Measured values are Compose pixels; Swing popup sizes use logical units.
    val scale = density.density
    return Dimension(
        (width / scale).roundToInt(),
        (contentHeight / scale).roundToInt(),
    )
}

private fun isHostWindowActive(host: JComponent): Boolean {
    val window = SwingUtilities.getWindowAncestor(host) ?: return false
    return window.isShowing && window.isActive
}

@Composable
private fun SessionTooltipCard(title: String, updatedAt: String?) {
    val shape = RoundedCornerShape(10.dp)
    Box(
        Modifier.fillMaxSize()
            .clip(shape)
            .background(DevEcoTheme.sessionTooltipBackground)
            .border(1.dp, DevEcoTheme.sessionTooltipBorder, shape)
            .padding(
                horizontal = TOOLTIP_PADDING_HORIZONTAL_DP.dp,
                vertical = TOOLTIP_PADDING_VERTICAL_DP.dp,
            ),
    ) {
        SessionTooltip(title = title, updatedAt = updatedAt)
    }
}

private fun JComponent.makeTransparent() {
    isOpaque = false
    background = Color(0, 0, 0, 0)
    (this as? java.awt.Container)?.components?.forEach { child ->
        (child as? JComponent)?.makeTransparent()
    }
}
