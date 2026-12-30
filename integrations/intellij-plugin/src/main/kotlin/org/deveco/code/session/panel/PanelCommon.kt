package org.deveco.code.session.panel

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.awt.RelativePoint
import com.intellij.openapi.editor.colors.EditorColorsManager
import org.deveco.code.util.clickable
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.platform.devEcoComposePanel
import org.deveco.code.session.ui.selection.selectionExclusion
import org.deveco.code.util.hoverable
import org.jetbrains.jewel.bridge.toComposeColor
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Point
import java.awt.Rectangle
import java.awt.event.KeyEvent
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * The Swing component hosting the panel's Compose scene. Compose popups render
 * into the same Skia canvas and are painted over by SwingPanel interop (the
 * terminal, the browser), so menus and tooltips that must float above those
 * tabs are shown as native JBPopups anchored to this host instead.
 */
internal val LocalPanelSwingHost = staticCompositionLocalOf<JComponent?> { null }

/**
 * Shows Compose content in a native popup so it stays above panel SwingPanels.
 * The fixed Swing wrapper gives JBPopup compact bounds instead of the unbounded
 * preferred size of a standalone ComposePanel. [focusable] = false creates a
 * non-activating popup (like the hover tooltips) that still receives mouse and
 * wheel input but never takes keyboard focus away from the popup that owns it.
 * [onCancelKey] replaces the default Escape handling when the popup is shown.
 */
internal fun showPanelPopup(
    host: JComponent,
    bounds: Rectangle,
    focusable: Boolean = true,
    onCancelKey: (() -> Unit)? = null,
    content: @Composable (dismiss: () -> Unit) -> Unit,
): JBPopup {
    lateinit var popup: JBPopup
    val panel = devEcoComposePanel {
        content { popup.cancel() }
    }.apply {
        isOpaque = false
        background = java.awt.Color(0, 0, 0, 0)
        if (componentCount > 0) getComponent(0).background = java.awt.Color(0, 0, 0, 0)
    }
    val container = JPanel(BorderLayout()).apply {
        isOpaque = false
        preferredSize = bounds.size
        minimumSize = bounds.size
        maximumSize = bounds.size
        add(panel, BorderLayout.CENTER)
    }
    val builder =
        JBPopupFactory.getInstance()
            .createComponentPopupBuilder(container, panel)
            .setRequestFocus(focusable)
            .setFocusable(focusable)
            .setResizable(false)
            .setMovable(false)
            .setShowBorder(false)
            .setShowShadow(true)
            .setCancelOnClickOutside(true)
            .setCancelOnOtherWindowOpen(true)
    if (onCancelKey != null) {
        builder.setCancelKeyEnabled(false)
        builder.setKeyEventHandler { event ->
            if (event.id == KeyEvent.KEY_PRESSED && event.keyCode == KeyEvent.VK_ESCAPE) {
                onCancelKey()
                true
            } else {
                false
            }
        }
    }
    popup = builder.createPopup()
    popup.setSize(bounds.size)
    popup.show(RelativePoint(host, bounds.location))
    return popup
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun PanelVerticalScrollbar(
    listState: LazyListState,
    modifier: Modifier = Modifier,
) {
    VerticalScrollbar(
        adapter = rememberScrollbarAdapter(listState),
        modifier = modifier,
        style = ScrollbarStyle(
            minimalHeight = 16.dp,
            thickness = 6.dp,
            shape = RoundedCornerShape(3.dp),
            hoverDurationMillis = 300,
            unhoverColor = DevEcoTheme.scrollbarThumb.copy(alpha = 0.55f),
            hoverColor = DevEcoTheme.scrollbarThumbHover.copy(alpha = 0.8f),
        ),
    )
}

/**
 * Resizes a shown panel popup in place. Rebuilding it with cancel()/show() while
 * its own Compose content changes item count drops the menu on 261 EAP.
 */
internal fun resizePanelPopup(popup: JBPopup, width: Int, height: Int) {
    val content = popup.content ?: return
    val size = Dimension(width, height)
    content.minimumSize = size
    content.preferredSize = size
    content.maximumSize = size
    content.setSize(size)
    popup.setSize(size)
    content.doLayout()
    content.revalidate()
    content.repaint()
}

/**
 * Moves and resizes a shown popup together. Expanding a single popup to a
 * second pane changes both its size and where it must sit relative to the host
 * or the screen edge, so [resizePanelPopup] alone would clip or misplace it.
 */
internal fun updatePanelPopupBounds(popup: JBPopup, host: JComponent, bounds: Rectangle) {
    if (!host.isShowing || popup.isDisposed) return
    val origin = runCatching { host.locationOnScreen }.getOrNull() ?: return
    popup.setLocation(Point(origin.x + bounds.x, origin.y + bounds.y))
    resizePanelPopup(popup, bounds.width, bounds.height)
}

/** Shared empty state (§9.4 / §10.2 / §11.3 / §13.4): icon, headline, hint. */
@Composable
internal fun PanelEmptyState(
    type: PanelTabType,
    headlineKey: String,
    hintKey: String? = null,
    actionKey: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        TabTypeIcon(type, Modifier.size(28.dp), DevEcoTheme.muted.copy(alpha = 0.6f))
        Spacer(Modifier.height(12.dp))
        Text(
            MyMessageBundle.message(headlineKey),
            color = DevEcoTheme.foreground,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
        )
        if (hintKey != null) {
            Spacer(Modifier.height(6.dp))
            Text(MyMessageBundle.message(hintKey), color = DevEcoTheme.muted, fontSize = 12.sp)
        }
        if (actionKey != null && onAction != null) {
            Spacer(Modifier.height(16.dp))
            PanelTextButton(MyMessageBundle.message(actionKey), onClick = onAction)
        }
    }
}

/** `+N -N` badge pair used by the change list and the new-tab card. */
@Composable
internal fun DiffCounts(
    additions: Int,
    deletions: Int,
    fontSize: TextUnit = 11.sp,
    textStyle: TextStyle? = null,
    additionsColor: Color = DevEcoTheme.lineDiffAdded,
    deletionsColor: Color = DevEcoTheme.lineDiffRemoved,
) {
    // Same palette as the conversation's inline edit counts, so a file's
    // numbers look identical in the tool card and in the panel.
    if (additions == 0 && deletions == 0) return
    val baseStyle = textStyle ?: TextStyle(fontSize = fontSize)
    if (additions >= 0) {
        Text("+$additions", style = baseStyle.copy(color = additionsColor), maxLines = 1)
    }
    if (deletions >= 0) {
        Spacer(Modifier.width(6.dp))
        Text("-$deletions", style = baseStyle.copy(color = deletionsColor), maxLines = 1)
    }
}

/** Small text button used for stop/retry inside cards and toolbars. */
@Composable
internal fun PanelTextButton(label: String, danger: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    var hovered by remember { mutableStateOf(false) }
    val color = when {
        !enabled -> DevEcoTheme.muted.copy(alpha = 0.5f)
        danger -> DevEcoTheme.stopRed
        else -> DevEcoTheme.foreground
    }
    Box(
        Modifier
            .clip(RoundedCornerShape(5.dp))
            .background(if (hovered && enabled) DevEcoTheme.hover else DevEcoTheme.subtleOverlay)
            .hoverable { hovered = it }
            .selectionExclusion()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 4.dp),
    ) {
        Text(label, color = color, fontSize = 11.sp, maxLines = 1)
    }
}

/** Row separator matching the panel's other dividers. */
@Composable
internal fun PanelDivider() {
    Box(Modifier.fillMaxWidth().height(1.dp).background(DevEcoTheme.lightOverlay.copy(alpha = 0.5f)))
}

@Composable
internal fun PanelDividerVertical() {
    Box(
        Modifier
            .padding(horizontal = 6.dp)
            .width(1.dp)
            .height(14.dp)
            .background(DevEcoTheme.lightOverlay.copy(alpha = 0.5f)),
    )
}

internal val panelBackground: Color @Composable
    get() = EditorColorsManager.getInstance().globalScheme.defaultBackground.toComposeColor()
