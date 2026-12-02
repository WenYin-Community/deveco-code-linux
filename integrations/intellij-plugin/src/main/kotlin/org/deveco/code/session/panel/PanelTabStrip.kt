package org.deveco.code.session.panel

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.deveco.code.DevEcoIcons
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.ui.messages.ActionButton
import org.deveco.code.util.hoverable
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.component.Tooltip
import org.jetbrains.jewel.ui.icons.AllIconsKeys

private val TAB_HEIGHT = 30.dp
private val DRAG_SLOP_DP = 6.dp
private val TAB_GAP = 4.dp
private const val HIDDEN_TAB_X = -10_000
// Hard ceiling for tabs composed in the strip at once. The real visible count
// is measured from chip widths and can be lower.
internal const val TAB_STRIP_MAX_VISIBLE = 8
// The panel itself never shrinks below 360dp; this keeps the strip from
// overflowing if Compose is laid out before the Swing splitter's clamp lands.
internal val TAB_STRIP_MIN_WIDTH = 360.dp

/** Fixed + and fullscreen actions, plus only the scroll arrows that are actually needed. */
internal fun tabStripActionCount(canScrollLeft: Boolean, canScrollRight: Boolean): Int =
    2 + (if (canScrollLeft) 1 else 0) + (if (canScrollRight) 1 else 0)

/**
 * Scroll window of the tab strip.
 *
 * At most [TAB_STRIP_MAX_VISIBLE] tabs share the strip at a time; the rest are
 * reached by scrolling. Pure so the paging rules are unit-testable.
 */
internal data class TabScrollWindow(
    val firstIndex: Int,
    val count: Int,
    val total: Int,
) {
    val canScrollLeft: Boolean get() = firstIndex > 0
    val canScrollRight: Boolean get() = firstIndex + count < total
}

/**
 * Clamps a requested scroll offset into a valid window.
 *
 * - empty list -> empty window;
 * - the window never starts past the last tab;
 * - it is shifted left so it is never shorter than it has to be (a window that
 *   ended early would leave blank space on the right, which looked like a bug);
 * - it never shows more than [maxVisible].
 */
internal fun tabScrollWindow(total: Int, requestedFirst: Int, maxVisible: Int = TAB_STRIP_MAX_VISIBLE): TabScrollWindow {
    if (total <= 0) return TabScrollWindow(0, 0, 0)
    val count = total.coerceAtMost(maxVisible)
    val first = requestedFirst.coerceIn(0, total - count)
    return TabScrollWindow(first, count, total)
}

/** One page step: how far a single click of < / > moves. */
internal fun tabScrollStep(visibleCount: Int): Int = visibleCount.coerceAtLeast(1)

/**
 * Number of tabs that fit in [budgetPx] once their real widths are known.
 *
 * Tabs are content-sized, so the strip cannot assume a fixed page size (the
 * v10.2 bug: eight tabs were counted on screen when only four fit, which made
 * `<`/`>` look dead). Widths here are measured chip widths, gaps included.
 * A tab wider than the whole budget still counts as one: the layout squeezes
 * it and lets the title fade instead of showing an empty strip.
 */
internal fun tabFitCount(
    widths: List<Int>,
    budgetPx: Int,
    gapPx: Int,
    maxVisible: Int = TAB_STRIP_MAX_VISIBLE,
): Int {
    if (budgetPx <= 0 || widths.isEmpty() || maxVisible <= 0) return 0
    var used = 0
    var count = 0
    for (width in widths.take(maxVisible)) {
        if (width <= 0) break
        val gap = if (count == 0) 0 else gapPx
        if (used + gap + width > budgetPx) break
        used += gap + width
        count++
    }
    return if (count == 0 && widths.first() > 0) 1 else count
}

/**
 * Last window of the strip: the longest suffix of [widths] that still ends on
 * the final tab. Scrolling is windowed, so at the right edge the window must
 * shift left instead of leaving blank space; this scans the measured suffix to
 * find the start that covers every remaining tab. [widths] holds the last
 * [TAB_STRIP_MAX_VISIBLE] tabs (or fewer).
 */
internal fun tabTailWindow(
    widths: List<Int>,
    total: Int,
    budgetPx: Int,
    gapPx: Int,
    maxVisible: Int = TAB_STRIP_MAX_VISIBLE,
): TabScrollWindow {
    if (total <= 0 || widths.isEmpty()) return TabScrollWindow(0, 0, 0)
    val widthsStart = (total - widths.size).coerceAtLeast(0)
    for (start in widthsStart until total) {
        val suffix = widths.drop(start - widthsStart)
        val count = tabFitCount(suffix, budgetPx, gapPx, maxVisible)
        if (count >= total - start) return TabScrollWindow(start, total - start, total)
    }
    return TabScrollWindow(total - 1, 1, total)
}

/**
 * Window that contains [activeIndex]. An already-visible active tab keeps the
 * current window; a hidden one is revealed near the right edge so the strip
 * does not jump farther than necessary.
 */
internal fun tabRevealActive(
    total: Int,
    activeIndex: Int,
    currentFirst: Int,
    maxVisible: Int = TAB_STRIP_MAX_VISIBLE,
): TabScrollWindow {
    if (total <= 0) return TabScrollWindow(0, 0, 0)
    val count = total.coerceAtMost(maxVisible.coerceAtLeast(1))
    val first = currentFirst.coerceIn(0, total - count)
    val active = activeIndex.coerceIn(0, total - 1)
    if (active in first until first + count) return TabScrollWindow(first, count, total)
    val target = (active - count + 1).coerceIn(0, total - count)
    return TabScrollWindow(target, count, total)
}

/**
 * Tab strip: scroll buttons, the tabs themselves, then the fixed + and
 * fullscreen actions pushed to the right edge.
 *
 * There is no overflow dropdown. Tabs wider than the strip are reached by
 * scrolling: only the directions that can actually move show an arrow. Up to
 * [TAB_STRIP_MAX_VISIBLE] tabs are composed at a time, and the page size is the
 * number that fits the measured strip width.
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
    onReorder: (Int, Int) -> Unit = { _, _ -> },
) {
    // Scroll offset lives in the strip, not in PanelState: it is pure view
    // state, and persisting it made a closed tab leave the window short.
    var firstIndex by remember { mutableStateOf(0) }
    var visibleCount by remember { mutableIntStateOf(TAB_STRIP_MAX_VISIBLE) }
    var revealedActiveKey by remember { mutableStateOf<String?>(null) }
    var showScrollLeft by remember { mutableStateOf(false) }
    var showScrollRight by remember { mutableStateOf(false) }
    val density = LocalDensity.current
    val chipBounds = remember { mutableStateMapOf<String, IntRange>() }
    var draggingId by remember { mutableStateOf<String?>(null) }
    val dragSlopPx = with(density) { DRAG_SLOP_DP.toPx() }
    val actionSizePx = with(density) { DevEcoTheme.actionButtonSize.dp.roundToPx() }
    val gapPx = with(density) { TAB_GAP.roundToPx() }
    val chromePx = with(density) {
        (1.dp + 4.dp).roundToPx()
    } + actionSizePx * tabStripActionCount(showScrollLeft, showScrollRight)
    val tabIds = remember(tabs) { tabs.map { it.id }.toSet() }
    chipBounds.keys.retainAll(tabIds)
    val activeTab = tabs.firstOrNull { it.id == activeTabId }
    val activeIndex = tabs.indexOfFirst { it.id == activeTabId }
    val activeKey = activeTab?.let { "${it.id}\u0000${it.type}" }

    BoxWithConstraints(
        Modifier
            .fillMaxWidth()
            .height(TAB_HEIGHT + 6.dp)
            .widthIn(min = TAB_STRIP_MIN_WIDTH)
            .background(DevEcoTheme.panel),
    ) {
        val tabAreaWidthPx = with(density) { maxWidth.roundToPx() } - chromePx
        val currentWindow = tabScrollWindow(tabs.size, firstIndex, visibleCount)
        // A tab closed, added, or a resized panel can leave the remembered
        // offset out of range.
        val atTail = tabs.isNotEmpty() &&
            currentWindow.firstIndex + currentWindow.count >= tabs.size
        // At the tail, also measure the tabs before the window so a wider panel
        // can pull them back in; elsewhere measuring forward is enough.
        val candidateStart = if (atTail) {
            (tabs.size - TAB_STRIP_MAX_VISIBLE).coerceAtLeast(0)
        } else {
            currentWindow.firstIndex
        }
        val candidateTabs = if (tabs.isEmpty()) {
            emptyList()
        } else {
            tabs.subList(
                candidateStart,
                (candidateStart + TAB_STRIP_MAX_VISIBLE).coerceAtMost(tabs.size),
            )
        }
        val measuredWidths = candidateTabs.map { tab ->
            chipBounds[tab.id]?.let { bounds -> bounds.last - bounds.first }
        }
        val targets = if (measuredWidths.isNotEmpty() && measuredWidths.all { it != null && it > 0 }) {
            val widths = measuredWidths.filterNotNull()
            if (atTail) {
                tabTailWindow(widths, tabs.size, tabAreaWidthPx, gapPx)
            } else {
                val measured = tabFitCount(widths, tabAreaWidthPx, gapPx)
                if (measured > 0) {
                    tabScrollWindow(tabs.size, currentWindow.firstIndex, measured)
                } else {
                    currentWindow
                }
            }
        } else {
            currentWindow
        }
        // Hiding the active tab is only legal while the user pages through the
        // strip. Every activation, new tab and in-place type change must bring
        // that tab back, including the card-to-view transition in a blank tab.
        // The reveal is applied in the same side-effect pass as the measured
        // window clamp, so the clamp can never put the old offset back.
        val revealActive = activeKey != null && activeKey != revealedActiveKey
        // The layout measures real chip widths; feed its result back so the
        // paging window and the button enabled states use the actual page size.
        SideEffect {
            val nextFirst = if (revealActive && activeIndex >= 0) {
                revealedActiveKey = activeKey
                tabRevealActive(tabs.size, activeIndex, firstIndex, visibleCount).firstIndex
            } else {
                targets.firstIndex
            }
            if (nextFirst != firstIndex) firstIndex = nextFirst
            val floor = if (tabs.isEmpty()) 0 else 1
            if (targets.count.coerceAtLeast(floor) != visibleCount) {
                visibleCount = targets.count.coerceAtLeast(floor)
            }
            if (targets.canScrollLeft != showScrollLeft) {
                showScrollLeft = targets.canScrollLeft
            }
            if (targets.canScrollRight != showScrollRight) {
                showScrollRight = targets.canScrollRight
            }
        }

        Row(
            Modifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (showScrollLeft) {
                PanelAction(
                    icon = AllIconsKeys.General.ArrowLeft,
                    tooltip = MyMessageBundle.message("panel.tabs.scroll.left"),
                    onClick = {
                        firstIndex = (targets.firstIndex - tabScrollStep(targets.count)).coerceAtLeast(0)
                    },
                )
            }
            TabList(
                tabs = candidateTabs,
                displayStart = (targets.firstIndex - candidateStart).coerceIn(0, candidateTabs.size),
                activeTabId = activeTabId,
                draggingId = draggingId,
                dragSlopPx = dragSlopPx,
                availableWidthPx = tabAreaWidthPx,
                gapPx = gapPx,
                chipBounds = chipBounds,
                onActivate = onActivate,
                onClose = onClose,
                onDragStart = { draggingId = it },
                onDragTo = { tab, pointerX ->
                    val from = tabs.indexOfFirst { it.id == tab.id }
                    val target = tabs.indexOfFirst { other ->
                        val bounds = chipBounds[other.id] ?: return@indexOfFirst false
                        other.id != tab.id && pointerX >= bounds.first && pointerX <= bounds.last
                    }
                    if (from >= 0 && target >= 0 && target != from) onReorder(from, target)
                },
                onDragEnd = { draggingId = null },
            )
            if (showScrollRight) {
                PanelAction(
                    icon = AllIconsKeys.General.ArrowRight,
                    tooltip = MyMessageBundle.message("panel.tabs.scroll.right"),
                    onClick = {
                        firstIndex = (targets.firstIndex + tabScrollStep(targets.count))
                            .coerceAtMost((tabs.size - targets.count).coerceAtLeast(0))
                    },
                )
            }
            PanelPlusAction(MyMessageBundle.message("panel.tabs.new"), onNewTab)
            // The only elastic element in the strip: it owns all slack so the
            // layout actions below stay flush right for one tab or twenty.
            Spacer(Modifier.weight(1f))
            Box(Modifier.width(1.dp).height(16.dp).background(DevEcoTheme.lightOverlay.copy(alpha = 0.5f)))
            Spacer(Modifier.width(4.dp))
            PanelAction(
                icon = AllIconsKeys.Windows.Collapse,
                tooltip = MyMessageBundle.message(if (fullscreen) "panel.fullscreen.exit" else "panel.fullscreen.enter"),
                active = fullscreen,
                onClick = onToggleFullscreen,
            )
        }
    }
}

/**
 * Measures every candidate chip at its natural width, places the ones that fit,
 * and parks the rest just outside the clip so their widths are still reported
 * for the next pass. This is what makes the page size match what the user sees
 * even though tabs are content-sized (v10.3).
 */
@Composable
private fun TabList(
    tabs: List<PanelTab>,
    displayStart: Int,
    activeTabId: String?,
    draggingId: String?,
    dragSlopPx: Float,
    availableWidthPx: Int,
    gapPx: Int,
    chipBounds: MutableMap<String, IntRange>,
    onActivate: (String) -> Unit,
    onClose: (String) -> Unit,
    onDragStart: (String) -> Unit,
    onDragTo: (PanelTab, Float) -> Unit,
    onDragEnd: () -> Unit,
) {
    Layout(
        modifier = Modifier.clipToBounds(),
        content = {
            tabs.forEach { tab ->
                key(tab.id) {
                    PanelTabChip(
                        tab = tab,
                        active = tab.id == activeTabId,
                        dragging = draggingId == tab.id,
                        onActivate = { onActivate(tab.id) },
                        onClose = { onClose(tab.id) },
                        onBounds = { start, end -> chipBounds[tab.id] = start..end },
                        onDragStart = { onDragStart(tab.id) },
                        onDragTo = { pointerX -> onDragTo(tab, pointerX) },
                        onDragEnd = onDragEnd,
                        dragSlopPx = dragSlopPx,
                    )
                }
            }
        },
    ) { measurables, constraints ->
        val budget = if (constraints.hasBoundedWidth) {
            availableWidthPx.coerceIn(0, constraints.maxWidth)
        } else {
            availableWidthPx.coerceAtLeast(0)
        }
        // Each chip may compress to the strip budget (title fades), while chips
        // that fit keep their content width. Measuring against the same budget
        // avoids a second pass and keeps long titles from swallowing the strip.
        val measured = measurables.map {
            it.measure(Constraints(maxWidth = budget, maxHeight = constraints.maxHeight))
        }
        val widths = measured.map { it.width }
        val count = tabFitCount(
            widths.drop(displayStart),
            budget,
            gapPx,
        )
        val firstVisible = displayStart.coerceIn(0, widths.lastIndex.coerceAtLeast(0))
        val visible = measured.subList(
            firstVisible,
            (firstVisible + count).coerceAtMost(measured.size),
        )
        val used = visible.sumOf { it.width } +
            gapPx * (count - 1).coerceAtLeast(0)
        val height = measured.maxOfOrNull { it.height } ?: 0
        layout(used.coerceIn(0, if (budget > 0) budget else used), height) {
            var x = 0
            measured.forEachIndexed { index, placeable ->
                if (index in firstVisible until firstVisible + count) {
                    placeable.placeRelative(x, (height - placeable.height) / 2)
                    x += placeable.width + gapPx
                } else {
                    // Keep it composed/measured for width reporting, but out of
                    // sight and out of the `>` button's hit area.
                    placeable.place(HIDDEN_TAB_X, 0)
                }
            }
        }
    }
}

@Composable
@OptIn(ExperimentalFoundationApi::class)
private fun PanelTabChip(
    tab: PanelTab,
    active: Boolean,
    dragging: Boolean,
    dragSlopPx: Float,
    onActivate: () -> Unit,
    onClose: () -> Unit,
    onBounds: (Int, Int) -> Unit,
    onDragStart: () -> Unit,
    onDragTo: (Float) -> Unit,
    onDragEnd: () -> Unit,
) {
    var hovered by remember { mutableStateOf(false) }
    var stripOriginX by remember { mutableStateOf(0f) }
    val background = when {
        active -> DevEcoTheme.selectedBg
        hovered -> DevEcoTheme.hover
        else -> Color.Transparent
    }
    Tooltip(tooltip = { Text(tab.title, fontSize = 12.sp) }) {
    Row(
        Modifier
            .height(TAB_HEIGHT)
            .clip(RoundedCornerShape(6.dp))
            .background(if (dragging) DevEcoTheme.hover else background)
            .hoverable { hovered = it }
            .onGloballyPositioned { coordinates ->
                val origin = coordinates.positionInParent()
                stripOriginX = origin.x
                onBounds(origin.x.toInt(), (origin.x + coordinates.size.width).toInt())
            }
            .clickable(onClick = onActivate)
            // §7.5 P1: horizontal drag past the slop reorders; a plain click
            // still activates because the events are only consumed once moving.
            .pointerInput(tab.id, dragSlopPx) {
                awaitPointerEventScope {
                    while (true) {
                        val press = awaitPointerEvent(PointerEventPass.Initial)
                        if (press.type != PointerEventType.Press) continue
                        val startX = press.changes.first().position.x
                        var moved = false
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val change = event.changes.firstOrNull() ?: break
                            if (event.type == PointerEventType.Release || !change.pressed) {
                                if (moved) {
                                    change.consume()
                                    onDragEnd()
                                }
                                break
                            }
                            if (event.type != PointerEventType.Move) continue
                            if (!moved && kotlin.math.abs(change.position.x - startX) < dragSlopPx) continue
                            if (!moved) {
                                moved = true
                                onDragStart()
                            }
                            change.consume()
                            onDragTo(stripOriginX + change.position.x)
                        }
                    }
                }
            }
            .padding(start = 8.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TabTypeIcon(tab.type, Modifier.size(14.dp), if (active) DevEcoTheme.accent else DevEcoTheme.muted)
        Spacer(Modifier.width(6.dp))
        // A title that does not fit gets a soft fade on its right edge (Codex
        // reference) instead of a hard ellipsis, so the cut reads as "more".
        var textOverflowed by remember(tab.title) { mutableStateOf(false) }
        Box(
            Modifier
                .weight(1f, fill = false)
                .widthIn(max = PanelMetrics.TAB_MAX_TITLE_WIDTH_DP.dp),
        ) {
            Text(
                tab.title,
                color = if (active) DevEcoTheme.foreground else DevEcoTheme.muted,
                fontSize = 12.sp,
                fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Clip,
                onTextLayout = { result -> textOverflowed = result.hasVisualOverflow },
            )
            if (textOverflowed) {
                // The fade must match the chip's real background, including
                // hover and drag, or it shows up as a lighter block (v9).
                val fadeColor = when {
                    dragging -> DevEcoTheme.hover
                    active -> DevEcoTheme.selectedBg
                    hovered -> DevEcoTheme.hover
                    else -> DevEcoTheme.panel
                }
                Box(
                    Modifier
                        .align(Alignment.CenterEnd)
                        .width(22.dp)
                        .height(TAB_HEIGHT - 8.dp)
                        .background(
                            Brush.horizontalGradient(
                                0f to fadeColor.copy(alpha = 0f),
                                1f to fadeColor,
                            ),
                        ),
                )
            }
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
}

@Composable
internal fun PanelAction(
    icon: org.jetbrains.jewel.ui.icon.IconKey,
    tooltip: String,
    active: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    // Reuses the conversation's ActionButton so hover metrics and the native
    // Jewel tooltip (IDE delays/colors/radius) match the rest of the plugin —
    // a contentDescription alone never shows a tooltip (§6 P1).
    ActionButton(
        onClick = onClick,
        tint = if (active) DevEcoTheme.accent else DevEcoTheme.muted.copy(alpha = DevEcoTheme.mutedActionAlpha),
        hoverTint = DevEcoTheme.linkAccent,
        enabled = enabled,
        tooltipText = tooltip,
    ) { color ->
        Icon(
            key = icon,
            contentDescription = tooltip,
            modifier = Modifier.size(DevEcoTheme.actionIconSize.dp),
            tint = color,
        )
    }
}

/**
 * The platform's general Add icon is a hairline glyph that clips to a single
 * vertical stroke at this size, so the tab-strip control draws its own plus.
 */
@Composable
private fun PanelPlusAction(tooltip: String, onClick: () -> Unit) {
    ActionButton(
        onClick = onClick,
        tint = DevEcoTheme.muted.copy(alpha = DevEcoTheme.mutedActionAlpha),
        hoverTint = DevEcoTheme.linkAccent,
        enabled = true,
        tooltipText = tooltip,
    ) { color ->
        PlusGlyph(Modifier.size(DevEcoTheme.actionIconSize.dp), color)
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
        PanelTabType.PROJECT_FILES -> Icon(AllIconsKeys.Nodes.Folder, null, modifier, tint = tint)
        PanelTabType.ARTIFACTS -> Icon(AllIconsKeys.FileTypes.Any_type, null, modifier, tint = tint)
        PanelTabType.SUBAGENTS -> Icon(DevEcoIcons.iconKey("panel-subagent"), null, modifier, tint = tint)
    }
}
