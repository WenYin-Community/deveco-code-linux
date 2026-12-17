package org.deveco.code.session.panel

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.ScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import org.deveco.code.util.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.JBColor
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.deveco.code.DevEcoIcons
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.platform.devEcoComposePanel
import org.deveco.code.session.ui.messages.ActionButton
import org.deveco.code.util.hoverable
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.bridge.toComposeColor
import org.jetbrains.jewel.ui.icon.PathIconKey
import org.jetbrains.jewel.ui.icons.AllIconsKeys
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Rectangle
import javax.swing.JComponent
import javax.swing.JPanel
import kotlin.math.abs
import kotlin.math.roundToInt

private val TAB_HEIGHT = 30.dp
internal val PANEL_TAB_STRIP_HEIGHT = TAB_HEIGHT + 6.dp
internal val PANEL_ACTION_BUTTON_SIZE = 28.dp
internal val PANEL_ACTION_ICON_SIZE = 16.dp
private val DRAG_SLOP_DP = 6.dp
private val TAB_GAP = 4.dp
private val TAB_STRIP_INSET = 8.dp
private val TAB_CORNER_RADIUS = 8.dp
private val TAB_SHAPE = RoundedCornerShape(TAB_CORNER_RADIUS)
private val TAB_MIN_WIDTH = 88.dp
private val TAB_MAX_WIDTH = 240.dp
private val FULLSCREEN_EXIT_MIN_WIDTH = 88.dp
private val FULLSCREEN_EXIT_HEIGHT = 28.dp
private val TAB_WHEEL_STEP = 20.dp
private const val TAB_WHEEL_SMOOTHING = 0.14f
private val TAB_MENU_WIDTH = 200.dp
private val TAB_MENU_SEARCH_HEIGHT = 32.dp
private val TAB_MENU_SEARCH_DIVIDER = 1.dp
private val TAB_MENU_ROW_HEIGHT = 30.dp
private val TAB_MENU_VERTICAL_PADDING = 8.dp
private val TAB_MENU_MIN_HEIGHT = 40.dp
private val TAB_MENU_MAX_HEIGHT = 320.dp
private val TAB_MENU_MAX_LIST_HEIGHT = TAB_MENU_MAX_HEIGHT - TAB_MENU_SEARCH_HEIGHT - TAB_MENU_SEARCH_DIVIDER
private val TAB_MENU_ANCHOR_GAP = 2.dp
private const val TAB_DRAG_SCALE = 0.025f
private val TAB_DRAG_LIFT = 1.dp
private val TAB_DRAG_SHADOW = 7.dp
private val TAB_DRAG_EDGE_SCROLL_ZONE = 24.dp
private val TAB_DRAG_EDGE_SCROLL_STEP = 4.dp
private val TAB_REORDER_SPEC = spring<Float>(
    dampingRatio = 0.8f,
    stiffness = Spring.StiffnessMedium,
)
private val TabListCheckmarkIconKey = PathIconKey("/icons/checkmark.svg", DevEcoTheme::class.java)
// The panel itself never shrinks below 360dp; this keeps the strip from
// overflowing if Compose is laid out before the Swing splitter's clamp lands.
internal val TAB_STRIP_MIN_WIDTH = 360.dp

internal data class TabWheelStep(val count: Int, val remainder: Float)

/** Consumes whole mouse-wheel steps while preserving fractional trackpad input. */
internal fun consumeTabWheel(remainder: Float, delta: Float): TabWheelStep {
    val accumulated = remainder + delta
    val count = accumulated.toInt()
    return TabWheelStep(count, accumulated - count)
}

/** Applies wheel steps to the pixel offset and clamps it to the scroll range. */
internal fun tabWheelScrollTarget(
    currentPx: Int,
    steps: Int,
    stepPx: Int,
    maxPx: Int,
): Int = (currentPx + steps * stepPx).coerceIn(0, maxPx.coerceAtLeast(0))

/**
 * Tabs share the strip width equally: they are all the same width and shrink
 * together as the panel narrows, until the minimum width turns overflow into
 * horizontal scrolling.
 */
internal fun equalTabWidth(availableWidth: Dp, tabCount: Int): Dp {
    if (tabCount <= 0) return 0.dp
    val gapWidth = TAB_GAP * (tabCount - 1)
    return ((availableWidth - gapWidth) / tabCount).coerceIn(TAB_MIN_WIDTH, TAB_MAX_WIDTH)
}

/** Nearest slot for the dragged tab's center; equal widths make this exact. */
internal fun tabReorderTarget(centerPx: Float, tabWidthPx: Float, gapPx: Float, tabCount: Int): Int {
    if (tabCount <= 0 || tabWidthPx <= 0f) return 0
    return (centerPx / (tabWidthPx + gapPx)).roundToInt().coerceIn(0, tabCount - 1)
}

/**
 * Keeps the dragged chip under the pointer while never letting it leave the
 * viewport. A chip at the edge must stay readable instead of being clipped.
 */
internal fun tabDragTranslationX(
    pointerViewportXPx: Float,
    grabOffsetPx: Float,
    slotXPx: Float,
    scrollPx: Int,
    viewportWidthPx: Float,
    tabWidthPx: Float,
): Float {
    val maxVisibleX = (viewportWidthPx - tabWidthPx).coerceAtLeast(0f)
    val visibleX = (pointerViewportXPx - grabOffsetPx).coerceIn(0f, maxVisibleX)
    return visibleX - (slotXPx - scrollPx)
}

/** Auto-scroll only while the pointer is dragged into a viewport edge zone. */
internal fun tabDragScrollDirection(
    pointerXPx: Float,
    viewportWidthPx: Float,
    edgeZonePx: Float,
): Int = when {
    viewportWidthPx <= 0f || edgeZonePx <= 0f -> 0
    pointerXPx < edgeZonePx -> -1
    pointerXPx > viewportWidthPx - edgeZonePx -> 1
    else -> 0
}

private data class TabDrag(
    val tabId: String,
    val grabOffsetPx: Float,
    val pointerViewportXPx: Float,
)

/**
 * Tab strip: a horizontally scrollable tab list, then the fixed +, fullscreen
 * and panel-toggle actions pinned to the right edge. The wheel moves the strip
 * horizontally and tab chips remain directly draggable for reordering.
 */
@Composable
internal fun PanelTabStrip(
    tabs: List<PanelTab>,
    activeTabId: String?,
    fullscreen: Boolean,
    onActivate: (String) -> Unit,
    onClose: (String) -> Unit,
    onNewTab: () -> Unit,
    onToggleFullscreen: () -> Unit,
    onTogglePanel: () -> Unit,
    onReorder: (Int, Int) -> Unit = { _, _ -> },
    // Hover tooltip per tab: file tabs show their full path (the title is
    // only the base name, so truncated same-name tabs are indistinguishable),
    // every other kind keeps its title.
    tabTooltip: (PanelTab) -> String = { it.title },
) {
    // Scroll offset lives in the strip, not in PanelState: it is pure view
    // state, and persisting it made a closed tab leave the strip offset.
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()
    var wheelScrollTarget by remember { mutableIntStateOf(0) }
    var wheelScrollJob by remember { mutableStateOf<Job?>(null) }
    val density = LocalDensity.current
    val wheelStepPx = with(density) { TAB_WHEEL_STEP.roundToPx() }

    Row(
        Modifier
            .fillMaxWidth()
            .height(PANEL_TAB_STRIP_HEIGHT)
            .widthIn(min = TAB_STRIP_MIN_WIDTH)
            .background(panelBackground),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Spacer(Modifier.width(TAB_STRIP_INSET))
        TabList(
            tabs = tabs,
            activeTabId = activeTabId,
            scrollState = scrollState,
            wheelStepPx = wheelStepPx,
            onWheelSteps = { steps ->
                val currentPx = if (wheelScrollJob?.isActive == true) {
                    wheelScrollTarget
                } else {
                    scrollState.value
                }
                wheelScrollTarget = tabWheelScrollTarget(
                    currentPx = currentPx,
                    steps = steps,
                    stepPx = wheelStepPx,
                    maxPx = scrollState.maxValue,
                )
                // One persistent chase loop: restarting a tween per wheel event
                // resets its slow start, so a fast flick crawled and then snapped
                // on release. Chasing the target per frame keeps momentum smooth.
                if (wheelScrollJob?.isActive != true) {
                    wheelScrollJob = scope.launch {
                        while (true) {
                            val distance = (wheelScrollTarget - scrollState.value).toFloat()
                            if (abs(distance) < 1f) break
                            val consumed = scrollState.scrollBy(distance * TAB_WHEEL_SMOOTHING)
                            if (abs(consumed) < 0.5f) break
                            withFrameNanos { }
                        }
                    }
                }
            },
            onActivate = onActivate,
            onClose = onClose,
            onReorder = onReorder,
            tabTooltip = tabTooltip,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(TAB_STRIP_INSET))
        if (tabs.size > 1) {
            PanelTabListAction(tabs, activeTabId, onActivate)
            Spacer(Modifier.width(TAB_GAP))
        }
        PanelPlusAction(MyMessageBundle.message("panel.tabs.new"), onNewTab)
        Spacer(Modifier.width(TAB_GAP))
        if (fullscreen) {
            PanelExitFullscreenAction(
                label = MyMessageBundle.message("panel.fullscreen.exit"),
                onClick = onToggleFullscreen,
            )
        } else {
            PanelExpandAction(
                tooltip = MyMessageBundle.message("panel.fullscreen.enter"),
                onClick = onToggleFullscreen,
            )
        }
        Spacer(Modifier.width(TAB_GAP))
        PanelToggleAction(onClick = onTogglePanel)
        Spacer(Modifier.width(TAB_STRIP_INSET))
    }
}

/** Horizontally scrollable tab viewport with wheel-to-horizontal navigation. */
@Composable
private fun TabList(
    modifier: Modifier,
    tabs: List<PanelTab>,
    activeTabId: String?,
    scrollState: ScrollState,
    wheelStepPx: Int,
    onWheelSteps: (Int) -> Unit,
    onActivate: (String) -> Unit,
    onClose: (String) -> Unit,
    onReorder: (Int, Int) -> Unit,
    tabTooltip: (PanelTab) -> String,
) {
    val latestOnWheelSteps by rememberUpdatedState(onWheelSteps)
    val latestOnReorder by rememberUpdatedState(onReorder)
    val latestTabs by rememberUpdatedState(tabs)
    var drag by remember { mutableStateOf<TabDrag?>(null) }
    var dragScrollDirection by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    val dragSlopPx = with(density) { DRAG_SLOP_DP.toPx() }
    val dragEdgeZonePx = with(density) { TAB_DRAG_EDGE_SCROLL_ZONE.toPx() }
    val dragEdgeScrollStepPx = with(density) { TAB_DRAG_EDGE_SCROLL_STEP.toPx() }
    LaunchedEffect(dragScrollDirection, dragEdgeScrollStepPx) {
        if (dragScrollDirection == 0) return@LaunchedEffect
        while (true) {
            val consumed = scrollState.scrollBy(dragScrollDirection * dragEdgeScrollStepPx)
            if (abs(consumed) < 0.5f) break
            withFrameNanos { }
        }
    }
    BoxWithConstraints(
        modifier = modifier
            .fillMaxHeight()
            .clipToBounds()
            // Drag lives on the stable viewport, not on the chip: a reorder
            // moves the chip node, which would corrupt chip-local drag deltas
            // and make the tab oscillate between two slots.
            .pointerInput(dragSlopPx) {
                awaitPointerEventScope {
                    while (true) {
                        val press = awaitPointerEvent(PointerEventPass.Initial)
                        if (press.type != PointerEventType.Press) continue
                        val down = press.changes.firstOrNull() ?: continue
                        dragScrollDirection = 0
                        val pressX = down.position.x
                        val count = latestTabs.size
                        if (count == 0) continue
                        val widthPx = equalTabWidth(size.width.toDp(), count).toPx()
                        val gapPx = TAB_GAP.toPx()
                        val contentX = pressX + scrollState.value
                        val slot = (contentX / (widthPx + gapPx)).toInt()
                        if (slot !in latestTabs.indices) continue
                        val grabOffset = contentX - slot * (widthPx + gapPx)
                        if (grabOffset > widthPx) continue
                        val tab = latestTabs[slot]
                        var moved = false
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val change = event.changes.firstOrNull()
                            if (change == null) {
                                drag = null
                                dragScrollDirection = 0
                                break
                            }
                            if (event.type == PointerEventType.Release || !change.pressed) {
                                dragScrollDirection = 0
                                if (moved) {
                                    change.consume()
                                    drag = null
                                }
                                break
                            }
                            if (event.type != PointerEventType.Move) continue
                            if (!moved && abs(change.position.x - pressX) < dragSlopPx) continue
                            moved = true
                            change.consume()
                            val pointerContentX = change.position.x + scrollState.value
                            drag = TabDrag(tab.id, grabOffset, change.position.x)
                            val edgeDirection = tabDragScrollDirection(
                                pointerXPx = change.position.x,
                                viewportWidthPx = size.width.toFloat(),
                                edgeZonePx = dragEdgeZonePx,
                            )
                            if (dragScrollDirection != edgeDirection) {
                                dragScrollDirection = edgeDirection
                            }
                            val center = pointerContentX - grabOffset + widthPx / 2f
                            val target = tabReorderTarget(center, widthPx, gapPx, latestTabs.size)
                            val from = latestTabs.indexOfFirst { it.id == tab.id }
                            if (from >= 0 && target != from) latestOnReorder(from, target)
                        }
                    }
                }
            }
            .pointerInput(wheelStepPx) {
                awaitPointerEventScope {
                    var remainder = 0f
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.type != PointerEventType.Scroll) continue
                        val scroll = event.changes.firstOrNull()?.scrollDelta ?: continue
                        val delta = if (abs(scroll.x) > abs(scroll.y)) scroll.x else scroll.y
                        if (delta == 0f) continue
                        val wheel = consumeTabWheel(remainder, delta)
                        remainder = wheel.remainder
                        if (wheel.count != 0) latestOnWheelSteps(wheel.count)
                        event.changes.forEach { it.consume() }
                    }
                }
            },
    ) {
        val tabWidth = equalTabWidth(maxWidth, tabs.size)
        val tabWidthPx = with(density) { tabWidth.toPx() }
        val gapPx = with(density) { TAB_GAP.toPx() }
        val viewportWidthPx = with(density) { maxWidth.toPx() }
        val activeDrag = drag
        Row(
            Modifier
                .fillMaxHeight()
                .horizontalScroll(scrollState),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            tabs.forEachIndexed { index, tab ->
                if (index > 0) Spacer(Modifier.width(TAB_GAP))
                key(tab.id) {
                    val dragging = activeDrag?.tabId == tab.id
                    val slotX = index * (tabWidthPx + gapPx)
                    PanelTabChip(
                        tab = tab,
                        width = tabWidth,
                        layoutX = slotX,
                        active = tab.id == activeTabId,
                        showLeadingSeparator = index > 0 &&
                            !dragging &&
                            tab.id != activeTabId &&
                            tabs.getOrNull(index - 1)?.id != activeTabId,
                        dragging = dragging,
                        dragActive = activeDrag != null,
                        dragTranslationX = activeDrag
                            ?.takeIf { it.tabId == tab.id }
                            ?.let { drag ->
                                tabDragTranslationX(
                                    pointerViewportXPx = drag.pointerViewportXPx,
                                    grabOffsetPx = drag.grabOffsetPx,
                                    slotXPx = slotX,
                                    scrollPx = scrollState.value,
                                    viewportWidthPx = viewportWidthPx,
                                    tabWidthPx = tabWidthPx,
                                )
                            } ?: 0f,
                        onActivate = { onActivate(tab.id) },
                        onClose = { onClose(tab.id) },
                        tooltip = tabTooltip(tab),
                    )
                }
            }
        }
    }
}

@Composable
@OptIn(ExperimentalFoundationApi::class)
private fun PanelTabChip(
    tab: PanelTab,
    width: Dp,
    layoutX: Float,
    active: Boolean,
    showLeadingSeparator: Boolean,
    dragging: Boolean,
    dragActive: Boolean,
    dragTranslationX: Float,
    onActivate: () -> Unit,
    onClose: () -> Unit,
    tooltip: String,
) {
    var hovered by remember { mutableStateOf(false) }
    var wasDragging by remember { mutableStateOf(false) }
    var previousTargetX by remember { mutableFloatStateOf(Float.NaN) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    val reorderShift = remember { Animatable(0f) }
    val dragLift by animateFloatAsState(
        targetValue = if (dragging) 1f else 0f,
        animationSpec = tween(
            durationMillis = 120,
            easing = FastOutSlowInEasing,
        ),
        label = "tab-drag-lift",
    )
    val bringIntoViewRequester = remember { BringIntoViewRequester() }
    val background = when {
        active -> DevEcoTheme.subtleOverlay
        hovered -> DevEcoTheme.hover
        else -> Color.Transparent
    }
    LaunchedEffect(layoutX) {
        if (previousTargetX.isNaN()) {
            previousTargetX = layoutX
            return@LaunchedEffect
        }
        val shift = previousTargetX - layoutX
        previousTargetX = layoutX
        // The dragged chip follows the pointer directly; only the tabs
        // yielding space animate from their old position to the new one.
        if (dragging || abs(shift) < 0.5f) return@LaunchedEffect
        reorderShift.snapTo(reorderShift.value + shift)
        reorderShift.animateTo(0f, TAB_REORDER_SPEC)
    }
    LaunchedEffect(dragTranslationX) {
        if (dragging) dragOffset = dragTranslationX
    }
    LaunchedEffect(dragging) {
        if (dragging) {
            wasDragging = true
            reorderShift.snapTo(0f)
            return@LaunchedEffect
        }
        if (abs(dragOffset) > 0.5f) {
            reorderShift.snapTo(dragOffset)
            dragOffset = 0f
            reorderShift.animateTo(0f, TAB_REORDER_SPEC)
        }
        if (wasDragging) {
            wasDragging = false
            bringIntoViewRequester.bringIntoView()
        }
    }
    LaunchedEffect(active) {
        if (active) bringIntoViewRequester.bringIntoView()
    }
    val chip = @Composable {
        Row(
        Modifier
            .width(width)
            .height(TAB_HEIGHT)
            .zIndex(if (dragging) 1f else 0f)
            .graphicsLayer {
                translationX = if (dragging) dragTranslationX else reorderShift.value
                translationY = -TAB_DRAG_LIFT.toPx() * dragLift
                val scale = 1f + TAB_DRAG_SCALE * dragLift
                scaleX = scale
                scaleY = scale
                shadowElevation = TAB_DRAG_SHADOW.toPx() * dragLift
                shape = TAB_SHAPE
                clip = false
            }
            .clip(TAB_SHAPE)
            .background(if (dragging) DevEcoTheme.hover else background)
            .hoverable { hovered = it }
            .bringIntoViewRequester(bringIntoViewRequester)
            .clickable(onClick = onActivate)
            .padding(end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showLeadingSeparator) {
            Box(Modifier.width(1.dp).height(14.dp).background(DevEcoTheme.lightOverlay.copy(alpha = 0.45f)))
            Spacer(Modifier.width(8.dp))
        } else {
            Spacer(Modifier.width(1.dp))
            Spacer(Modifier.width(8.dp))
        }
        TabTypeIcon(tab.type, Modifier.size(14.dp), if (active) DevEcoTheme.foreground else DevEcoTheme.muted)
        Spacer(Modifier.width(6.dp))
        Box(Modifier.weight(1f)) {
            Text(
                tab.title,
                color = if (active) DevEcoTheme.foreground else DevEcoTheme.muted,
                fontSize = 12.sp,
                fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Spacer(Modifier.width(4.dp))
        Box(
            Modifier
                .size(16.dp)
                .clip(RoundedCornerShape(4.dp))
                .clickable(onClick = onClose),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                key = AllIconsKeys.Windows.Close,
                contentDescription = MyMessageBundle.message("panel.tab.close"),
                modifier = Modifier.size(10.dp),
                tint = DevEcoTheme.muted,
            )
        }
    }
    }
    if (dragActive) {
        chip()
    } else {
        // File-path tooltips use monospace; a native popup is required because
        // the tab strip sits above SwingPanel interop that paints over Compose
        // popups.
        val isFile = tab.type == PanelTabType.FILE
        PanelSwingTooltip(
            text = tooltip,
            fontSize = if (isFile) 11.sp else 12.sp,
            fontFamily = if (isFile) FontFamily.Monospace else null,
        ) { chip() }
    }
}

@Composable
internal fun PanelAction(
    icon: org.jetbrains.jewel.ui.icon.IconKey,
    tooltip: String,
    active: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    // Reuses the conversation's ActionButton for hover metrics; the tooltip is
    // a native popup so tab content that uses SwingPanel interop cannot cover it.
    PanelSwingTooltip(tooltip) {
        ActionButton(
            onClick = onClick,
            tint = if (active) DevEcoTheme.accent else DevEcoTheme.muted.copy(alpha = DevEcoTheme.mutedActionAlpha),
            hoverTint = DevEcoTheme.linkAccent,
            enabled = enabled,
            tooltipText = null,
            contentDescription = tooltip,
        ) { color ->
            Icon(
                key = icon,
                contentDescription = tooltip,
                modifier = Modifier.size(DevEcoTheme.actionIconSize.dp),
                tint = color,
            )
        }
    }
}

/**
 * Overflow affordance for a crowded strip: lists every tab so one that scrolled
 * out of view is still a single click away. Only present with multiple tabs.
 */
@Composable
private fun PanelTabListAction(
    tabs: List<PanelTab>,
    activeTabId: String?,
    onActivate: (String) -> Unit,
) {
    val host = LocalPanelSwingHost.current
    val density = LocalDensity.current
    var anchor by remember { mutableStateOf<Rect?>(null) }
    var popup by remember { mutableStateOf<JBPopup?>(null) }
    DisposableEffect(Unit) {
        onDispose { popup?.cancel() }
    }
    Box(Modifier.onGloballyPositioned { anchor = it.boundsInWindow() }) {
        PanelSwingTooltip(MyMessageBundle.message("panel.tabs.list")) {
            ActionButton(
                onClick = {
                    val bounds = anchor
                    if (host != null && bounds != null) {
                        popup?.cancel()
                        popup = showTabListPopup(
                            host = host,
                            anchor = tabListPopupAnchor(bounds, density.density),
                            tabs = tabs,
                            activeTabId = activeTabId,
                            width = TAB_MENU_WIDTH.value.roundToInt(),
                            height = (
                                TAB_MENU_SEARCH_HEIGHT +
                                    TAB_MENU_SEARCH_DIVIDER +
                                    (TAB_MENU_ROW_HEIGHT * tabs.size + TAB_MENU_VERTICAL_PADDING)
                                        .coerceIn(TAB_MENU_MIN_HEIGHT, TAB_MENU_MAX_LIST_HEIGHT)
                                ).value.roundToInt(),
                            anchorGap = TAB_MENU_ANCHOR_GAP.value.roundToInt(),
                            onActivate = onActivate,
                        )
                    }
                },
                tint = DevEcoTheme.foreground,
                hoverTint = DevEcoTheme.linkAccent,
                tooltipText = null,
                contentDescription = MyMessageBundle.message("panel.tabs.list"),
                buttonSize = PANEL_ACTION_BUTTON_SIZE,
            ) { color ->
                ChevronDownGlyph(Modifier.size(PANEL_ACTION_ICON_SIZE), color)
            }
        }
    }
}

/**
 * Compose reports window bounds in device pixels, while JBPopup and Swing use
 * logical points. Convert before right-aligning the menu to its anchor.
 */
internal fun tabListPopupAnchor(anchor: Rect, density: Float) = Rect(
    left = anchor.left / density,
    top = anchor.top / density,
    right = anchor.right / density,
    bottom = anchor.bottom / density,
)

@Composable
private fun PanelTabListMenu(
    tabs: List<PanelTab>,
    activeTabId: String?,
    onActivate: (String) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val filteredTabs = remember(tabs, query) { filterPanelTabs(tabs, query) }
    val scrollState = rememberScrollState()
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        withFrameNanos { }
        focusRequester.requestFocus()
    }
    LaunchedEffect(query) { scrollState.scrollTo(0) }

    Column(
        Modifier
            .fillMaxSize()
            .background(panelBackground, RoundedCornerShape(6.dp))
            .border(1.dp, DevEcoTheme.popupBorder, RoundedCornerShape(6.dp)),
    ) {
        PanelTabSearchField(
            query = query,
            onQueryChange = { query = it },
            focusRequester = focusRequester,
        )
        Box(Modifier.fillMaxWidth().height(TAB_MENU_SEARCH_DIVIDER).background(DevEcoTheme.popupBorder))
        Box(Modifier.weight(1f)) {
            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(scrollState)
                    .padding(vertical = 4.dp),
            ) {
                if (filteredTabs.isEmpty()) {
                    Text(
                        MyMessageBundle.message("panel.tabs.search.empty"),
                        color = DevEcoTheme.muted,
                        fontSize = 12.sp,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                } else {
                    filteredTabs.forEach { tab ->
                        PanelTabListItem(
                            tab = tab,
                            active = tab.id == activeTabId,
                        ) {
                            onActivate(tab.id)
                        }
                    }
                }
            }
            if (scrollState.maxValue > 0) {
                VerticalScrollbar(
                    adapter = rememberScrollbarAdapter(scrollState),
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .fillMaxHeight()
                        .padding(end = 2.dp),
                    style = ScrollbarStyle(
                        minimalHeight = 16.dp,
                        thickness = 6.dp,
                        shape = RoundedCornerShape(3.dp),
                        hoverDurationMillis = 300,
                        unhoverColor = JBColor(0x33000000, 0x33FFFFFF).toComposeColor(),
                        hoverColor = JBColor(0x66000000, 0x66FFFFFF).toComposeColor(),
                    ),
                )
            }
        }
    }
}

internal fun filterPanelTabs(tabs: List<PanelTab>, query: String): List<PanelTab> {
    if (query.isBlank()) return tabs
    return tabs.filter { it.title.contains(query.trim(), ignoreCase = true) }
}

@Composable
private fun PanelTabSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    focusRequester: FocusRequester,
) {
    Box(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp)) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(24.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(DevEcoTheme.inputBackground)
                .border(1.dp, DevEcoTheme.popupBorder, RoundedCornerShape(4.dp))
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(AllIconsKeys.Actions.Search, null, Modifier.size(12.dp), tint = DevEcoTheme.muted)
            Spacer(Modifier.width(6.dp))
            Box(Modifier.weight(1f)) {
                if (query.isEmpty()) {
                    Text(
                        MyMessageBundle.message("panel.tabs.search"),
                        color = DevEcoTheme.muted,
                        fontSize = 11.sp,
                        maxLines = 1,
                    )
                }
                BasicTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    singleLine = true,
                    textStyle = TextStyle(color = DevEcoTheme.foreground, fontSize = 11.sp),
                    cursorBrush = SolidColor(DevEcoTheme.accent),
                    modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
                )
            }
            if (query.isNotEmpty()) {
                Box(
                    Modifier
                        .size(16.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .clickable { onQueryChange("") },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        AllIconsKeys.Windows.Close,
                        MyMessageBundle.message("panel.tabs.search.clear"),
                        Modifier.size(9.dp),
                        tint = DevEcoTheme.muted,
                    )
                }
            }
        }
    }
}

/**
 * Compose popups share the panel's Skia canvas, which the terminal and browser
 * SwingPanels paint over, so the tab menu uses a native JBPopup anchored to the
 * panel's Swing host instead.
 */
private fun showTabListPopup(
    host: JComponent,
    anchor: Rect,
    tabs: List<PanelTab>,
    activeTabId: String?,
    width: Int,
    height: Int,
    anchorGap: Int,
    onActivate: (String) -> Unit,
): JBPopup {
    lateinit var popup: JBPopup
    val menu = devEcoComposePanel {
        PanelTabListMenu(tabs, activeTabId) { id ->
            popup.cancel()
            onActivate(id)
        }
    }.apply {
        isOpaque = false
    }
    // ComposePanel derives its preferred size from the scene, which is unbounded
    // inside a popup. A fixed-size Swing wrapper gives JBPopup the compact menu
    // bounds while the Compose content fills it.
    val menuContainer = JPanel(BorderLayout()).apply {
        isOpaque = false
        preferredSize = Dimension(width, height)
        minimumSize = Dimension(width, height)
        maximumSize = Dimension(width, height)
        add(menu, BorderLayout.CENTER)
    }
    popup = JBPopupFactory.getInstance()
        .createComponentPopupBuilder(menuContainer, menu)
        .setRequestFocus(true)
        .setResizable(false)
        .setMovable(false)
        .setShowBorder(false)
        .setCancelOnClickOutside(true)
        .setCancelOnOtherWindowOpen(true)
        .createPopup()
    val bounds = tabListPopupBounds(anchor, width, height, anchorGap)
    popup.setSize(Dimension(width, height))
    popup.show(RelativePoint(host, bounds.location))
    return popup
}

internal fun tabListPopupBounds(
    anchor: Rect,
    width: Int,
    height: Int,
    anchorGap: Int,
) = Rectangle(
    anchor.right.roundToInt() - width,
    anchor.bottom.roundToInt() + anchorGap,
    width,
    height,
)

@Composable
private fun PanelTabListItem(tab: PanelTab, active: Boolean, onClick: () -> Unit) {
    var hovered by remember { mutableStateOf(false) }
    Row(
        Modifier
            .fillMaxWidth()
            .height(TAB_MENU_ROW_HEIGHT)
            .background(if (hovered) DevEcoTheme.hover else Color.Transparent)
            .hoverable { hovered = it }
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TabTypeIcon(tab.type, Modifier.size(14.dp), if (active) DevEcoTheme.foreground else DevEcoTheme.muted)
        Spacer(Modifier.width(8.dp))
        Text(
            tab.title,
            color = if (active) DevEcoTheme.foreground else DevEcoTheme.muted,
            fontSize = 12.sp,
            fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 220.dp),
        )
        if (active) {
            Spacer(Modifier.width(8.dp))
            Icon(
                key = TabListCheckmarkIconKey,
                contentDescription = null,
                modifier = Modifier.size(12.dp),
                tint = DevEcoTheme.accent,
            )
        }
    }
}

/** Downward chevron drawn to the same stroke weight as the strip's plus glyph. */
@Composable
private fun ChevronDownGlyph(modifier: Modifier, tint: Color) {
    Canvas(modifier) {
        val stroke = size.minDimension * 0.12f
        val insetX = size.width * 0.22f
        val topY = size.height * 0.36f
        val bottomY = size.height * 0.66f
        drawLine(
            color = tint,
            start = Offset(insetX, topY),
            end = Offset(size.width / 2f, bottomY),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = tint,
            start = Offset(size.width / 2f, bottomY),
            end = Offset(size.width - insetX, topY),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
    }
}

/**
 * The platform's general Add icon is a hairline glyph that clips to a single
 * vertical stroke at this size, so the tab-strip control draws its own plus.
 */
@Composable
private fun PanelPlusAction(tooltip: String, onClick: () -> Unit) {
    PanelSwingTooltip(tooltip) {
        ActionButton(
            onClick = onClick,
            tint = DevEcoTheme.foreground,
            hoverTint = DevEcoTheme.linkAccent,
            enabled = true,
            tooltipText = null,
            contentDescription = tooltip,
            buttonSize = PANEL_ACTION_BUTTON_SIZE,
        ) { color ->
            PlusGlyph(Modifier.size(PANEL_ACTION_ICON_SIZE), color)
        }
    }
}

@Composable
private fun PanelExpandAction(tooltip: String, onClick: () -> Unit) {
    PanelSwingTooltip(tooltip) {
        ActionButton(
            onClick = onClick,
            tint = DevEcoTheme.foreground,
            hoverTint = DevEcoTheme.linkAccent,
            tooltipText = null,
            contentDescription = tooltip,
            buttonSize = PANEL_ACTION_BUTTON_SIZE,
        ) { color ->
            ExpandPanelGlyph(
                fullscreen = false,
                modifier = Modifier.size(PANEL_ACTION_ICON_SIZE),
                tint = color,
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PanelToggleAction(onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    var hovered by remember { mutableStateOf(false) }
    val active = hovered || focused
    val button = @Composable {
        Box(
            Modifier
                .size(PANEL_ACTION_BUTTON_SIZE)
                .clip(RoundedCornerShape(8.dp))
                .background(if (active) DevEcoTheme.lightOverlay else DevEcoTheme.subtleOverlay)
                .hoverable { hovered = it }
                .focusable(interactionSource = interaction)
                .semantics { role = Role.Button }
                .clickable(
                    interactionSource = interaction,
                    indication = null,
                    onClick = onClick,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                key = DevEcoIcons.iconKey("panel-toggle"),
                contentDescription = MyMessageBundle.message("panel.entry.toggle.tooltip"),
                modifier = Modifier.size(PANEL_ACTION_ICON_SIZE),
                tint = if (active) DevEcoTheme.linkAccent else DevEcoTheme.foreground,
            )
        }
    }
    PanelSwingTooltip(MyMessageBundle.message("panel.entry.toggle.tooltip")) { button() }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PanelExitFullscreenAction(label: String, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    var hovered by remember { mutableStateOf(false) }
    val active = hovered || focused
    val color = if (active) DevEcoTheme.linkAccent else DevEcoTheme.foreground
    val button = @Composable {
        Row(
            Modifier
                .height(FULLSCREEN_EXIT_HEIGHT)
                .widthIn(min = FULLSCREEN_EXIT_MIN_WIDTH)
                .clip(RoundedCornerShape(8.dp))
                .background(if (active) DevEcoTheme.lightOverlay else DevEcoTheme.subtleOverlay)
                .hoverable { hovered = it }
                .focusable(interactionSource = interaction)
                .semantics { role = Role.Button }
                .clickable(
                    interactionSource = interaction,
                    indication = null,
                    onClick = onClick,
                )
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ExpandPanelGlyph(
                fullscreen = true,
                modifier = Modifier.size(PANEL_ACTION_ICON_SIZE),
                tint = color,
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = label,
                color = color,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
        }
    }
    PanelSwingTooltip(label) { button() }
}

/** Two diagonal corner brackets, matching the compact editor-toolbar expand affordance. */
@Composable
private fun ExpandPanelGlyph(fullscreen: Boolean, modifier: Modifier, tint: Color) {
    Canvas(modifier) {
        val stroke = size.minDimension * 0.10f
        val inset = size.minDimension * 0.18f
        val arm = size.minDimension * 0.30f
        val topLeft = if (fullscreen) Offset(inset, inset) else Offset(size.width - inset, inset)
        val bottomRight = if (fullscreen) {
            Offset(size.width - inset, size.height - inset)
        } else {
            Offset(inset, size.height - inset)
        }
        val horizontal = if (fullscreen) 1f else -1f
        drawLine(
            color = tint,
            start = topLeft,
            end = topLeft + Offset(arm * horizontal, 0f),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = tint,
            start = topLeft,
            end = topLeft + Offset(0f, arm),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = tint,
            start = bottomRight,
            end = bottomRight - Offset(arm * horizontal, 0f),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = tint,
            start = bottomRight,
            end = bottomRight - Offset(0f, arm),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
    }
}

@Composable
internal fun PlusGlyph(modifier: Modifier = Modifier, tint: Color = Color.Unspecified) {
    val color = if (tint == Color.Unspecified) DevEcoTheme.foreground else tint
    Canvas(modifier) {
        val stroke = size.minDimension * 0.12f
        val inset = size.minDimension * 0.18f
        drawLine(
            color = color,
            start = Offset(size.width / 2f, inset),
            end = Offset(size.width / 2f, size.height - inset),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = color,
            start = Offset(inset, size.height / 2f),
            end = Offset(size.width - inset, size.height / 2f),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
    }
}

@Composable
internal fun TabTypeIcon(type: PanelTabType, modifier: Modifier = Modifier, tint: Color = Color.Unspecified) {
    when (type) {
        PanelTabType.BLANK -> PlusGlyph(modifier, tint)
        PanelTabType.CHANGES -> Icon(DevEcoIcons.iconKey("panel-changes"), null, modifier, tint = tint)
        PanelTabType.BROWSER -> Icon(DevEcoIcons.iconKey("panel-browser"), null, modifier, tint = tint)
        PanelTabType.TERMINAL -> Icon(DevEcoIcons.iconKey("panel-terminal"), null, modifier, tint = tint)
        PanelTabType.SIDE_CHAT -> Icon(DevEcoIcons.iconKey("panel-sidechat"), null, modifier, tint = tint)
        PanelTabType.PROJECT_FILES -> Icon(AllIconsKeys.Actions.ShowAsTree, null, modifier, tint = tint)
        PanelTabType.ARTIFACTS -> Icon(AllIconsKeys.Nodes.Artifact, null, modifier, tint = tint)
        PanelTabType.SUBAGENTS -> Icon(DevEcoIcons.iconKey("panel-subagent"), null, modifier, tint = tint)
        PanelTabType.FILE -> Icon(AllIconsKeys.FileTypes.Any_type, null, modifier, tint = tint)
    }
}
