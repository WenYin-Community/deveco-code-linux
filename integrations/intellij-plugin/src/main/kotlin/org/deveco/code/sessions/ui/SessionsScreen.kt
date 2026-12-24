package org.deveco.code.sessions.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.model.SessionInfo
import org.deveco.code.DevEcoIcon
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.SessionSortMode
import org.deveco.code.session.ui.messages.ActionButton
import org.deveco.code.util.clickable
import org.deveco.code.util.hoverable
import org.jetbrains.jewel.foundation.LocalComponent
import org.jetbrains.jewel.ui.component.Text
import java.awt.Point
import kotlin.math.roundToInt

@OptIn(UnstableApi::class)
internal data class SessionItem(val info: SessionInfo, val pinned: Boolean = false)

@OptIn(UnstableApi::class)
internal data class SessionsUiState(
    val sessions: List<SessionItem> = emptyList(),
    val status: String = MyMessageBundle.message("toolwindow.deveco.status.loading"),
    val busy: Boolean = true,
    val error: String? = null,
)

internal data class SessionDisplayData(
    val runningIds: Set<String>,
    val newSessionIds: Set<String>,
    val abnormalIds: Set<String>,
    val unreadIds: Set<String>,
)

internal data class SessionInteraction(
    val selectedSessionId: String?,
    val hoveredId: String?,
    val menuOpenId: String?,
    val onHoveredIdChange: (String?) -> Unit,
    val onMenuOpenIdChange: (String?) -> Unit,
)

internal data class SessionListCallbacks(
    val onOpen: (SessionInfo) -> Unit,
    val onStop: (SessionInfo) -> Unit,
    val onStopAndDelete: (SessionInfo) -> Unit,
    val onDelete: (SessionInfo) -> Unit,
    val onArchive: (SessionInfo) -> Unit,
    val onTogglePinned: (SessionInfo) -> Unit,
    val onRename: (SessionInfo) -> Unit,
    val onBatchArchive: (List<SessionInfo>) -> Unit,
    val onBatchDelete: (List<SessionInfo>) -> Unit,
)

// Transient multi-select UI state for the sessions list. Kept out of
// SessionsUiState on purpose: a refresh rebuilds the list wholesale, and the
// selection is a view concern that must simply tolerate items disappearing.
internal data class BatchSelectState(val active: Boolean, val checkedIds: Set<String>, val enabled: Boolean)

internal data class BatchSelectCallbacks(
    val onExit: () -> Unit,
    val onEnter: (String) -> Unit,
    val onToggleAll: (Set<String>) -> Unit,
    val onToggleGroup: (Set<String>) -> Unit,
    val onArchive: () -> Unit,
    val onDelete: () -> Unit,
)

internal data class SessionExtraCallbacks(
    val onStopAndDelete: (SessionInfo) -> Unit,
    val onArchive: (SessionInfo) -> Unit,
    val onTogglePinned: (SessionInfo) -> Unit,
    val onRename: (SessionInfo) -> Unit,
    val onMultiSelect: (SessionInfo) -> Unit,
)

private data class SessionSortAction(
    val mode: SessionSortMode,
    val currentIds: List<String>,
    val onSelect: (SessionSortMode, List<String>) -> Unit,
)

@Composable
@OptIn(UnstableApi::class)
internal fun SessionsSection(
    state: SessionsUiState,
    selectedSessionId: String?,
    displayData: SessionDisplayData,
    callbacks: SessionListCallbacks,
    newSessionIds: Set<String>,
    pinnedSortMode: SessionSortMode = SessionSortMode.RECENT,
    pinnedOrder: List<String> = emptyList(),
    onPinnedSortModeChange: (SessionSortMode, List<String>) -> Unit = { _, _ -> },
    onPinnedOrderChange: (List<String>) -> Unit = {},
    recentSortMode: SessionSortMode = SessionSortMode.RECENT,
    recentOrder: List<String> = emptyList(),
    onRecentSortModeChange: (SessionSortMode, List<String>) -> Unit = { _, _ -> },
    onRecentOrderChange: (List<String>) -> Unit = {},
    fixedHeader: @Composable () -> Unit = {},
    header: @Composable () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val panel = DevEcoTheme.panel
    val muted = DevEcoTheme.muted
    val accent = DevEcoTheme.accent
    val scrollState = rememberScrollState()
    LaunchedEffect(selectedSessionId) {
        if (selectedSessionId != null && selectedSessionId in newSessionIds) {
            scrollState.animateScrollBy(-scrollState.value.toFloat())
        }
    }
    var hoveredId by remember { mutableStateOf<String?>(null) }
    var menuOpenId by remember { mutableStateOf<String?>(null) }
    var selectMode by remember { mutableStateOf(false) }
    var selection by remember { mutableStateOf(SessionSelection()) }
    var pinnedCollapsed by remember { mutableStateOf(false) }
    var recentCollapsed by remember { mutableStateOf(false) }
    // Refreshes rebuild the list wholesale; drop checks for sessions that are
    // gone (deleted elsewhere, archived, pruned) and leave select mode when
    // the list empties out.
    LaunchedEffect(state.sessions) {
        val live = state.sessions.map { it.info.sessionId.value }.toSet()
        val pruned = selection.copy(
            checkedIds = selection.checkedIds.intersect(live),
            anchorId = selection.anchorId?.takeIf { it in live },
            shiftRange = selection.shiftRange.intersect(live),
        )
        if (pruned != selection) selection = pruned
        if (live.isEmpty() && selectMode) selectMode = false
    }
    // Collapsing a group changes the visible order, so a previously recorded
    // shift range can no longer be replayed against the same rows.
    LaunchedEffect(pinnedCollapsed, recentCollapsed) {
        if (selection.shiftRange.isNotEmpty()) selection = selection.copy(shiftRange = emptySet())
    }
    val allIds = remember(state.sessions) { state.sessions.map { it.info.sessionId.value }.toSet() }
    val sections = remember(
        state.sessions,
        newSessionIds,
        pinnedSortMode,
        pinnedOrder,
        recentSortMode,
        recentOrder,
    ) {
        sessionSidebarSections(
            sessions = state.sessions,
            newSessionIds = newSessionIds,
            pinnedSortMode = pinnedSortMode,
            pinnedManualOrder = pinnedOrder,
            recentSortMode = recentSortMode,
            recentManualOrder = recentOrder,
        )
    }
    val visibleIds = remember(sections, pinnedCollapsed, recentCollapsed) {
        buildList {
            if (!pinnedCollapsed) addAll(sections.pinned.map { it.info.sessionId.value })
            if (!recentCollapsed) addAll(sections.recent.map { it.info.sessionId.value })
        }
    }
    val onCheckClick: (String, Boolean) -> Unit = { id, shift ->
        // Keep a stale range from hiding rows that are no longer visible.
        val current = selection.copy(shiftRange = selection.shiftRange.intersect(visibleIds.toSet()))
        selection = sessionSelectionClick(visibleIds, current, id, shift)
    }
    val batch = BatchSelectState(active = selectMode, checkedIds = selection.checkedIds, enabled = !state.busy)
    val batchCallbacks = BatchSelectCallbacks(
        onExit = {
            selectMode = false
            selection = SessionSelection()
        },
        onEnter = { id ->
            selectMode = true
            selection = SessionSelection(checkedIds = setOf(id), anchorId = id)
        },
        onToggleAll = { ids ->
            selection = selection.copy(
                checkedIds = if (ids.isNotEmpty() && selection.checkedIds.containsAll(ids)) emptySet() else ids,
                anchorId = null,
                shiftRange = emptySet(),
            )
        },
        // Group toggle keeps the rest of the selection intact, unlike the
        // bottom-bar select-all which replaces the whole selection.
        onToggleGroup = { ids ->
            selection = selection.copy(
                checkedIds = if (ids.isNotEmpty() && selection.checkedIds.containsAll(ids)) {
                    selection.checkedIds - ids
                } else {
                    selection.checkedIds + ids
                },
                anchorId = null,
                shiftRange = emptySet(),
            )
        },
        onArchive = {
            val infos = state.sessions.filter { it.info.sessionId.value in selection.checkedIds }.map { it.info }
            if (infos.isNotEmpty()) callbacks.onBatchArchive(infos)
        },
        onDelete = {
            val infos = state.sessions.filter { it.info.sessionId.value in selection.checkedIds }.map { it.info }
            if (infos.isNotEmpty()) callbacks.onBatchDelete(infos)
        },
    )
    val cardActions = SessionCardActions(
        onOpen = callbacks.onOpen,
        onStop = callbacks.onStop,
        onDelete = callbacks.onDelete,
        onTogglePinned = callbacks.onTogglePinned,
        onToggleCheck = { info, shift -> onCheckClick(info.sessionId.value, shift) },
    )
    val extraCallbacks = SessionExtraCallbacks(
        onStopAndDelete = callbacks.onStopAndDelete,
        onArchive = callbacks.onArchive,
        onTogglePinned = callbacks.onTogglePinned,
        onRename = callbacks.onRename,
        onMultiSelect = { info -> batchCallbacks.onEnter(info.sessionId.value) },
    )
    val interaction = SessionInteraction(
        selectedSessionId = selectedSessionId,
        hoveredId = hoveredId,
        menuOpenId = menuOpenId,
        onHoveredIdChange = { hoveredId = it },
        onMenuOpenIdChange = { menuOpenId = it },
    )

    Box(
        modifier = modifier.fillMaxSize().background(panel).clipToBounds(),
        contentAlignment = Alignment.TopStart,
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
        ) {
            fixedHeader()
            Box(
                modifier = Modifier.fillMaxWidth().weight(1f).clipToBounds(),
            ) {
                Column(
                    modifier = Modifier.fillMaxSize().verticalScroll(scrollState),
                ) {
                    header()
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 20.dp),
                    ) {
                        if (state.error != null) {
                            Text(
                                state.error,
                                color = androidx.compose.ui.graphics.Color(0xFFD65A5A),
                                fontSize = 13.sp,
                                modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                            )
                        }
                        if (state.busy && state.sessions.isEmpty()) {
                            SessionLoadingState(state.status, muted)
                        } else if (state.sessions.isEmpty() && state.error == null) {
                            SessionEmptyState()
                        } else {
                            SessionListContent(
                                sections = sections,
                                muted = muted,
                                accent = accent,
                                displayData = displayData,
                                interaction = interaction,
                                cardActions = cardActions,
                                extraCallbacks = extraCallbacks,
                                batch = batch,
                                batchCallbacks = batchCallbacks,
                                pinnedCollapsed = pinnedCollapsed,
                                recentCollapsed = recentCollapsed,
                                onTogglePinned = { pinnedCollapsed = !pinnedCollapsed },
                                onToggleRecent = { recentCollapsed = !recentCollapsed },
                                pinnedSortMode = pinnedSortMode,
                                onPinnedSortModeChange = onPinnedSortModeChange,
                                onPinnedOrderChange = onPinnedOrderChange,
                                recentSortMode = recentSortMode,
                                onRecentSortModeChange = onRecentSortModeChange,
                                onRecentOrderChange = onRecentOrderChange,
                            )
                        }
                        if (batch.active) {
                            // Keep the last rows reachable above the fixed bottom batch bar.
                            Spacer(Modifier.height(120.dp))
                        }
                    }
                }
                if (scrollState.maxValue > 0) {
                    VerticalScrollbar(
                        adapter = rememberScrollbarAdapter(scrollState),
                        modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(end = 2.dp),
                        style = ScrollbarStyle(
                            minimalHeight = 16.dp,
                            thickness = 6.dp,
                            shape = RoundedCornerShape(3.dp),
                            hoverDurationMillis = 300,
                            unhoverColor = DevEcoTheme.scrollbarThumb,
                            hoverColor = DevEcoTheme.scrollbarThumbHover,
                        ),
                    )
                }
            }
        }
        if (batch.active) {
            BatchBottomBar(
                checkedCount = batch.checkedIds.size,
                totalCount = allIds.size,
                enabled = batch.enabled,
                onToggleAll = { batchCallbacks.onToggleAll(allIds) },
                onExit = batchCallbacks.onExit,
                onArchive = batchCallbacks.onArchive,
                onDelete = batchCallbacks.onDelete,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
    }
}

@Composable
private fun SessionLoadingState(status: String, muted: Color) {
    Box(Modifier.fillMaxWidth().padding(vertical = 16.dp), contentAlignment = Alignment.Center) {
        Text(status, color = muted, fontSize = 13.sp)
    }
}

@Composable
private fun SessionEmptyState() {
    Box(Modifier.fillMaxWidth().padding(vertical = 16.dp), contentAlignment = Alignment.Center) {
        Text(
            MyMessageBundle.message("toolwindow.deveco.empty"),
            fontSize = 16.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
@OptIn(UnstableApi::class)
private fun SessionListContent(
    sections: SessionSidebarSections,
    muted: Color,
    accent: Color,
    displayData: SessionDisplayData,
    interaction: SessionInteraction,
    cardActions: SessionCardActions,
    extraCallbacks: SessionExtraCallbacks,
    batch: BatchSelectState,
    batchCallbacks: BatchSelectCallbacks,
    pinnedCollapsed: Boolean,
    recentCollapsed: Boolean,
    onTogglePinned: () -> Unit,
    onToggleRecent: () -> Unit,
    pinnedSortMode: SessionSortMode,
    onPinnedSortModeChange: (SessionSortMode, List<String>) -> Unit,
    onPinnedOrderChange: (List<String>) -> Unit,
    recentSortMode: SessionSortMode,
    onRecentSortModeChange: (SessionSortMode, List<String>) -> Unit,
    onRecentOrderChange: (List<String>) -> Unit,
) {
    if (sections.pinned.isNotEmpty()) {
        SessionGroup(
            title = MyMessageBundle.message("sessions.section.pinned"),
            sessions = sections.pinned,
            collapsed = pinnedCollapsed,
            onToggleCollapsed = onTogglePinned,
            muted = muted,
            accent = accent,
            displayData = displayData,
            interaction = interaction,
            cardActions = cardActions,
            extraCallbacks = extraCallbacks,
            batch = batch,
            batchCallbacks = batchCallbacks,
            sortAction = if (batch.active) {
                null
            } else {
                SessionSortAction(
                    mode = pinnedSortMode,
                    currentIds = sections.pinned.map { it.info.sessionId.value },
                    onSelect = onPinnedSortModeChange,
                )
            },
            manualReorderEnabled = pinnedSortMode == SessionSortMode.MANUAL && !batch.active,
            onManualOrderChange = onPinnedOrderChange,
        )
    }
    if (sections.pinned.isNotEmpty() && sections.recent.isNotEmpty()) {
        Spacer(Modifier.height(20.dp))
    }
    if (sections.recent.isNotEmpty()) {
        SessionGroup(
            title = MyMessageBundle.message("sessions.section.recent"),
            sessions = sections.recent,
            collapsed = recentCollapsed,
            onToggleCollapsed = onToggleRecent,
            muted = muted,
            accent = accent,
            displayData = displayData,
            interaction = interaction,
            cardActions = cardActions,
            extraCallbacks = extraCallbacks,
            batch = batch,
            batchCallbacks = batchCallbacks,
            sortAction = if (batch.active) {
                null
            } else {
                SessionSortAction(
                    mode = recentSortMode,
                    currentIds = sections.recent.map { it.info.sessionId.value },
                    onSelect = onRecentSortModeChange,
                )
            },
            manualReorderEnabled = recentSortMode == SessionSortMode.MANUAL && !batch.active,
            onManualOrderChange = onRecentOrderChange,
        )
    }
    if (sections.pinned.isEmpty() && sections.recent.isEmpty()) {
        Text(
            MyMessageBundle.message("sessions.noConversations"),
            color = muted,
            fontSize = 13.sp,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}

@Composable
@OptIn(UnstableApi::class)
private fun SessionGroup(
    title: String,
    sessions: List<SessionItem>,
    collapsed: Boolean,
    onToggleCollapsed: () -> Unit,
    muted: Color,
    accent: Color,
    displayData: SessionDisplayData,
    interaction: SessionInteraction,
    cardActions: SessionCardActions,
    extraCallbacks: SessionExtraCallbacks,
    batch: BatchSelectState,
    batchCallbacks: BatchSelectCallbacks,
    sortAction: SessionSortAction? = null,
    manualReorderEnabled: Boolean = false,
    onManualOrderChange: (List<String>) -> Unit = {},
) {
    val ids = sessions.map { it.info.sessionId.value }.toSet()
    val rowHeightPx = with(LocalDensity.current) { 36.dp.toPx() }
    var draggingId by remember { mutableStateOf<String?>(null) }
    var dragOffsetPx by remember { mutableStateOf(0f) }
    SectionTitle(
        text = title,
        color = muted,
        collapsed = collapsed,
        onToggleCollapsed = onToggleCollapsed,
        checkState = if (batch.active) groupCheckState(ids, batch.checkedIds) else null,
        onCheckToggle = if (batch.active) ({ batchCallbacks.onToggleGroup(ids) }) else null,
        sortAction = sortAction,
    )
    if (collapsed) return
    Spacer(Modifier.height(8.dp))
    sessions.forEachIndexed { index, item ->
        val id = item.info.sessionId.value
        val dragging = draggingId == id
        key(id) {
            Box(
                modifier = Modifier.fillMaxWidth()
                    .zIndex(if (dragging) 1f else 0f)
                    .graphicsLayer { translationY = if (dragging) dragOffsetPx else 0f }
                    .then(
                        if (manualReorderEnabled) {
                            Modifier.pointerInput(id, manualReorderEnabled, sessions) {
                                detectDragGestures(
                                    onDragStart = {
                                        draggingId = id
                                        dragOffsetPx = 0f
                                        interaction.onHoveredIdChange(null)
                                    },
                                    onDrag = { change, dragAmount ->
                                        change.consume()
                                        dragOffsetPx += dragAmount.y
                                    },
                                    onDragEnd = {
                                        val from = sessions.indexOfFirst { it.info.sessionId.value == id }
                                        val target = (from + (dragOffsetPx / rowHeightPx).roundToInt())
                                            .coerceIn(0, sessions.lastIndex)
                                        if (from >= 0 && target != from) {
                                            val reordered = sessions.map { it.info.sessionId.value }.toMutableList()
                                            reordered.add(target, reordered.removeAt(from))
                                            onManualOrderChange(reordered)
                                        }
                                        draggingId = null
                                        dragOffsetPx = 0f
                                    },
                                    onDragCancel = {
                                        draggingId = null
                                        dragOffsetPx = 0f
                                    },
                                )
                            }
                        } else {
                            Modifier
                        },
                    ),
            ) {
                SessionListRow(
                    item = item,
                    displayData = displayData,
                    interaction = interaction,
                    accent = accent,
                    actions = cardActions,
                    extraCallbacks = extraCallbacks,
                    batch = batch,
                )
            }
        }
    }
}

@Composable
private fun SectionTitle(
    text: String,
    color: Color,
    collapsed: Boolean,
    onToggleCollapsed: () -> Unit,
    checkState: CheckState? = null,
    onCheckToggle: (() -> Unit)? = null,
    sortAction: SessionSortAction? = null,
) {
    val host = LocalComponent.current
    val density = LocalDensity.current.density
    var hovered by remember { mutableStateOf(false) }
    var groupMenuOpen by remember { mutableStateOf(false) }
    var menuAnchor by remember { mutableStateOf(Point(0, 0)) }
    val rotation by animateFloatAsState(
        targetValue = if (collapsed) -90f else 0f,
        animationSpec = tween(durationMillis = 160),
        label = "session-group-chevron",
    )
    Row(
        modifier = Modifier.fillMaxWidth().height(24.dp)
            .hoverable { hovered = it }
            .padding(start = 8.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier.weight(1f).fillMaxHeight()
                .clickable { onCheckToggle?.invoke() ?: onToggleCollapsed() },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (checkState != null) {
                CheckIndicator(checkState)
                Spacer(Modifier.width(6.dp))
            }
            Text(text, color = color, fontSize = 13.sp, fontWeight = FontWeight.Medium, lineHeight = 16.sp)
            Spacer(Modifier.width(4.dp))
            Box(
                modifier = Modifier.size(20.dp),
                contentAlignment = Alignment.Center,
            ) {
                DevEcoIcon(
                    name = "arrow",
                    modifier = Modifier.size(14.dp).graphicsLayer { rotationZ = rotation },
                )
            }
        }
        if (sortAction != null && (hovered || groupMenuOpen)) {
            Spacer(Modifier.width(2.dp))
            Box(
                Modifier.onGloballyPositioned { coordinates ->
                    val bounds = coordinates.boundsInWindow()
                    menuAnchor = Point(
                        (bounds.right / density).roundToInt() + 4,
                        (bounds.bottom / density).roundToInt() + 4,
                    )
                },
            ) {
                ActionButton(
                    onClick = {
                        groupMenuOpen = true
                        showNativeSessionGroupMenu(
                            anchorHost = host,
                            anchor = menuAnchor,
                            currentMode = sortAction.mode,
                            onSelect = { mode ->
                                sortAction.onSelect(mode, sortAction.currentIds)
                            },
                            onDismiss = { groupMenuOpen = false },
                        )
                    },
                    tint = color,
                    hoverTint = DevEcoTheme.foreground,
                    tooltipText = MyMessageBundle.message("sessions.section.options"),
                    hoverBackground = Color.Transparent,
                ) { iconColor ->
                    OptionsGlyph(iconColor)
                }
            }
        }
    }
}

private fun groupCheckState(ids: Set<String>, checkedIds: Set<String>): CheckState {
    val checked = ids.count { it in checkedIds }
    return when {
        checked == 0 -> CheckState.UNCHECKED
        checked == ids.size -> CheckState.CHECKED
        else -> CheckState.INDETERMINATE
    }
}

// Fixed bottom bar shown in select mode: select-all + close on the first row,
// full-width delete / archive buttons on the second row.
@Composable
private fun BatchBottomBar(
    checkedCount: Int,
    totalCount: Int,
    enabled: Boolean,
    onToggleAll: () -> Unit,
    onExit: () -> Unit,
    onArchive: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val hasChecked = checkedCount > 0
    val selectAllState = when {
        totalCount > 0 && checkedCount == totalCount -> CheckState.CHECKED
        hasChecked -> CheckState.INDETERMINATE
        else -> CheckState.UNCHECKED
    }
    Column(
        modifier = modifier.fillMaxWidth()
            .shadow(12.dp, RectangleShape)
            .background(DevEcoTheme.panel),
    ) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(DevEcoTheme.lightOverlay))
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 28.dp, end = 24.dp, top = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier.clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    enabled = totalCount > 0,
                ) { onToggleAll() }.padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CheckIndicator(selectAllState)
                Spacer(Modifier.width(8.dp))
                Text(
                    MyMessageBundle.message("session.batch.selectAll"),
                    color = DevEcoTheme.foreground,
                    fontSize = 12.sp,
                )
            }
            Spacer(Modifier.weight(1f))
            Box(
                modifier = Modifier.size(24.dp).clip(RoundedCornerShape(4.dp))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { onExit() },
                contentAlignment = Alignment.Center,
            ) {
                CloseGlyph(DevEcoTheme.foreground.copy(alpha = 0.9f))
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 28.dp, end = 28.dp, top = 26.dp, bottom = 15.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            BatchActionButton(
                label = MyMessageBundle.message("session.menu.delete"),
                danger = true,
                enabled = enabled && hasChecked,
                onClick = onDelete,
                modifier = Modifier.weight(1f),
            )
            BatchActionButton(
                label = MyMessageBundle.message("session.menu.archive"),
                danger = false,
                enabled = enabled && hasChecked,
                onClick = onArchive,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun BatchActionButton(
    label: String,
    danger: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var hovered by remember { mutableStateOf(false) }
    // Disabled buttons go gray rather than a faded accent/red, so an empty
    // selection reads as "unavailable" instead of a weak colored action.
    val fg = if (enabled) {
        if (danger) DevEcoTheme.stopRed else DevEcoTheme.foreground
    } else {
        DevEcoTheme.muted.copy(alpha = 0.5f)
    }
    val borderColor = when {
        !enabled -> DevEcoTheme.muted.copy(alpha = 0.3f)
        danger -> DevEcoTheme.stopRed.copy(alpha = 0.3f)
        else -> DevEcoTheme.muted.copy(alpha = 0.5f)
    }
    Box(
        modifier = modifier.height(27.dp)
            .clip(RoundedCornerShape(3.5.dp))
            .background(if (hovered && enabled) DevEcoTheme.subtleOverlay else Color.Transparent)
            .border(1.dp, borderColor, RoundedCornerShape(3.5.dp))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                enabled = enabled,
            ) { onClick() }
            .hoverable { hovered = it },
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = fg, fontSize = 12.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun CloseGlyph(color: Color) {
    Canvas(Modifier.size(11.dp)) {
        val stroke = 1.dp.toPx()
        drawLine(color, Offset(0f, 0f), Offset(size.width, size.height), strokeWidth = stroke, cap = StrokeCap.Round)
        drawLine(color, Offset(size.width, 0f), Offset(0f, size.height), strokeWidth = stroke, cap = StrokeCap.Round)
    }
}

@Composable
private fun OptionsGlyph(color: Color) {
    Canvas(Modifier.size(14.dp)) {
        val stroke = 1.2.dp.toPx()
        val knobRadius = 1.7.dp.toPx()
        val topY = size.height * 0.32f
        val bottomY = size.height * 0.68f
        drawLine(color, Offset(0f, topY), Offset(size.width, topY), strokeWidth = stroke, cap = StrokeCap.Round)
        drawLine(color, Offset(0f, bottomY), Offset(size.width, bottomY), strokeWidth = stroke, cap = StrokeCap.Round)
        drawCircle(
            color = color,
            radius = knobRadius,
            center = Offset(size.width * 0.7f, topY),
            style = androidx.compose.ui.graphics.drawscope.Stroke(stroke),
        )
        drawCircle(
            color = color,
            radius = knobRadius,
            center = Offset(size.width * 0.3f, bottomY),
            style = androidx.compose.ui.graphics.drawscope.Stroke(stroke),
        )
    }
}

@Composable
private fun SessionListItem(
    item: SessionItem,
    displayData: SessionDisplayData,
    interaction: SessionInteraction,
    accent: Color,
    actions: SessionCardActions,
    extraCallbacks: SessionExtraCallbacks,
    batch: BatchSelectState,
) {
    val id = item.info.sessionId.value
    val host = LocalComponent.current
    val running = id in displayData.runningIds
    val isNew = id in displayData.newSessionIds
    val isAbnormal = id in displayData.abnormalIds
    val isUnread = id in displayData.unreadIds
    SessionCard(
        state = SessionCardState(
            item = item,
            isNew = isNew,
            status = sessionCardStatus(running = running, abnormal = isAbnormal, unread = isUnread),
            hovered = (interaction.hoveredId == id && interaction.menuOpenId == null) || interaction.menuOpenId == id,
            selected = interaction.selectedSessionId == id,
            selectMode = batch.active,
            checked = id in batch.checkedIds,
        ),
        accent = accent,
        actions = actions,
        onHoverChange = { v ->
            if (interaction.menuOpenId == null) {
                interaction.onHoveredIdChange(
                    if (v) {
                        id
                    } else if (interaction.hoveredId ==
                        id
                    ) {
                        null
                    } else {
                        interaction.hoveredId
                    },
                )
            }
        },
        onContextMenu = { anchor ->
            interaction.onMenuOpenIdChange(id)
            showNativeSessionContextMenu(
                isRunning = running,
                pinned = item.pinned,
                isEmpty = isEmptyConversation(item.info.title),
                host = host,
                anchor = anchor,
                actions = SessionContextActions(
                    onRename = { extraCallbacks.onRename(item.info) },
                    onStopAndDelete = { extraCallbacks.onStopAndDelete(item.info) },
                    onDelete = { actions.onDelete(item.info) },
                    onArchive = { extraCallbacks.onArchive(item.info) },
                    onTogglePinned = { extraCallbacks.onTogglePinned(item.info) },
                    onMultiSelect = { extraCallbacks.onMultiSelect(item.info) },
                ),
                onDismiss = {
                    interaction.onMenuOpenIdChange(null)
                    interaction.onHoveredIdChange(null)
                },
            )
        },
        tooltipVisible = interaction.hoveredId == id && interaction.menuOpenId == null && !batch.active,
    )
}

@Composable
@OptIn(UnstableApi::class)
private fun SessionListRow(
    item: SessionItem,
    displayData: SessionDisplayData,
    interaction: SessionInteraction,
    accent: Color,
    actions: SessionCardActions,
    extraCallbacks: SessionExtraCallbacks,
    batch: BatchSelectState,
) {
    val id = item.info.sessionId.value
    key(id) {
        SessionListItem(item, displayData, interaction, accent, actions, extraCallbacks, batch)
    }
}
