package org.deveco.code.sessions.ui

import com.agentclientprotocol.annotations.UnstableApi
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.agentclientprotocol.model.SessionInfo
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.util.hoverable
import org.jetbrains.jewel.ui.component.Text
import java.time.LocalDate

@OptIn(UnstableApi::class)
internal data class SessionItem(
    val info: SessionInfo,
    val favorite: Boolean = false,
)

@OptIn(UnstableApi::class)
internal data class SessionsUiState(
    val sessions: List<SessionItem> = emptyList(),
    val status: String = MyMessageBundle.message("toolwindow.deveco.status.loading"),
    val busy: Boolean = true,
    val error: String? = null,
)

internal data class SessionDisplayData(
    val runningIds: Set<String>,
    val startedAtMap: Map<String, Long>,
    val lastDurationMap: Map<String, Long>,
    val activityMap: Map<String, String>,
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
    val onToggleFavorite: (SessionInfo) -> Unit,
    val onRename: (SessionInfo) -> Unit,
    val onBatchArchive: (List<SessionInfo>) -> Unit,
    val onBatchDelete: (List<SessionInfo>) -> Unit,
)

// Transient multi-select UI state for the sessions list. Kept out of
// SessionsUiState on purpose: a refresh rebuilds the list wholesale, and the
// selection is a view concern that must simply tolerate items disappearing.
internal data class BatchSelectState(
    val active: Boolean,
    val checkedIds: Set<String>,
    val enabled: Boolean,
)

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
    val onToggleFavorite: (SessionInfo) -> Unit,
    val onRename: (SessionInfo) -> Unit,
    val onMultiSelect: (SessionInfo) -> Unit,
)

private fun partitionSessions(
    sessions: List<SessionItem>,
    newSessionIds: Set<String>,
): Triple<List<SessionItem>, List<SessionItem>, List<SessionItem>> {
    val newOnes = sessions.filter { it.info.sessionId.value in newSessionIds }
    val rest = sessions.filter { it.info.sessionId.value !in newSessionIds }
    val favorites = rest.filter { it.favorite }.sortedByDescending { it.info.updatedAt ?: "" }
    val others = rest.filter { !it.favorite }.sortedByDescending { it.info.updatedAt ?: "" }
    return Triple(favorites, newOnes, others)
}

@Composable
@OptIn(UnstableApi::class)
internal fun SessionsSection(
    state: SessionsUiState,
    selectedSessionId: String?,
    displayData: SessionDisplayData,
    callbacks: SessionListCallbacks,
    newSessionIds: Set<String>,
    modifier: Modifier = Modifier,
) {
    val panel = DevEcoTheme.panel
    val muted = DevEcoTheme.muted
    val accent = DevEcoTheme.accent
    val hover = DevEcoTheme.hover
    val titleFg = DevEcoTheme.titleFg
    val scrollState = rememberScrollState()
    LaunchedEffect(selectedSessionId) {
        if (selectedSessionId != null && selectedSessionId in newSessionIds) {
            scrollState.animateScrollBy(-scrollState.value.toFloat())
        }
    }
    var hoveredId by remember { mutableStateOf<String?>(null) }
    var menuOpenId by remember { mutableStateOf<String?>(null) }
    var favoriteCollapsed by remember { mutableStateOf(false) }
    var selectMode by remember { mutableStateOf(false) }
    var checkedIds by remember { mutableStateOf(emptySet<String>()) }
    // Refreshes rebuild the list wholesale; drop checks for sessions that are
    // gone (deleted elsewhere, archived, pruned) and leave select mode when
    // the list empties out.
    LaunchedEffect(state.sessions) {
        val live = state.sessions.map { it.info.sessionId.value }.toSet()
        val pruned = checkedIds.intersect(live)
        if (pruned.size != checkedIds.size) checkedIds = pruned
        if (live.isEmpty() && selectMode) selectMode = false
    }
    val allIds = remember(state.sessions) { state.sessions.map { it.info.sessionId.value }.toSet() }
    val toggleChecked: (String) -> Unit = { id ->
        checkedIds = if (id in checkedIds) checkedIds - id else checkedIds + id
    }
    val batch = BatchSelectState(active = selectMode, checkedIds = checkedIds, enabled = !state.busy)
    val batchCallbacks = BatchSelectCallbacks(
        onExit = {
            selectMode = false
            checkedIds = emptySet()
        },
        onEnter = { id ->
            selectMode = true
            checkedIds = setOf(id)
            // Collapsed favorites would hide checked rows behind the group checkbox.
            favoriteCollapsed = false
        },
        onToggleAll = { ids ->
            checkedIds = if (ids.isNotEmpty() && checkedIds.containsAll(ids)) emptySet() else ids
        },
        // Group toggle keeps the rest of the selection intact, unlike the
        // bottom-bar select-all which replaces the whole selection.
        onToggleGroup = { ids ->
            checkedIds = if (ids.isNotEmpty() && checkedIds.containsAll(ids)) checkedIds - ids else checkedIds + ids
        },
        onArchive = {
            val infos = state.sessions.filter { it.info.sessionId.value in checkedIds }.map { it.info }
            if (infos.isNotEmpty()) callbacks.onBatchArchive(infos)
        },
        onDelete = {
            val infos = state.sessions.filter { it.info.sessionId.value in checkedIds }.map { it.info }
            if (infos.isNotEmpty()) callbacks.onBatchDelete(infos)
        },
    )
    val cardColors = SessionCardColors(hover = hover, muted = muted, accent = accent)
    val cardActions = SessionCardActions(
        onOpen = callbacks.onOpen,
        onStop = callbacks.onStop,
        onDelete = callbacks.onDelete,
        onToggleCheck = { info -> toggleChecked(info.sessionId.value) },
    )
    val extraCallbacks = SessionExtraCallbacks(
        onStopAndDelete = callbacks.onStopAndDelete,
        onArchive = callbacks.onArchive,
        onToggleFavorite = callbacks.onToggleFavorite,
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
            modifier = Modifier.fillMaxSize()
                .verticalScroll(scrollState).padding(start = 16.dp, end = 16.dp, top = 16.dp),
        ) {
            val (favoriteSessions, newSessions, otherSessions) = remember(state.sessions, newSessionIds) { partitionSessions(state.sessions, newSessionIds) }

            if (state.error != null) {
                Text(state.error, color = androidx.compose.ui.graphics.Color(0xFFD65A5A), fontSize = 13.sp,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp))
            }
            if (state.busy && state.sessions.isEmpty()) {
                SessionLoadingState(state.status, muted)
            } else if (state.sessions.isEmpty() && state.error == null) {
                SessionEmptyState()
            } else {
                SessionListContent(
                    favoriteSessions, newSessions, otherSessions, titleFg, muted,
                    favoriteCollapsed, { favoriteCollapsed = !favoriteCollapsed },
                    displayData, interaction, cardColors, cardActions, extraCallbacks,
                    batch, batchCallbacks,
                )
            }
            if (batch.active) {
                // Keep the last rows reachable above the fixed bottom batch bar.
                Spacer(Modifier.height(120.dp))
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
    favoriteSessions: List<SessionItem>,
    newSessions: List<SessionItem>,
    otherSessions: List<SessionItem>,
    titleFg: Color,
    muted: Color,
    favoriteCollapsed: Boolean,
    onToggleFavorite: () -> Unit,
    displayData: SessionDisplayData,
    interaction: SessionInteraction,
    cardColors: SessionCardColors,
    cardActions: SessionCardActions,
    extraCallbacks: SessionExtraCallbacks,
    batch: BatchSelectState,
    batchCallbacks: BatchSelectCallbacks,
) {
    SectionTitle(MyMessageBundle.message("sessions.section.title"), titleFg)
    Spacer(Modifier.height(8.dp))
    if (favoriteSessions.isNotEmpty()) {
        val favoriteIds = favoriteSessions.map { it.info.sessionId.value }.toSet()
        SectionTitle(
            MyMessageBundle.message("sessions.section.favorite"), titleFg,
            showArrow = !batch.active,
            collapsed = favoriteCollapsed,
            onToggle = if (batch.active) null else onToggleFavorite,
            checkState = if (batch.active) groupCheckState(favoriteIds, batch.checkedIds) else null,
            onCheckToggle = if (batch.active) ({ batchCallbacks.onToggleGroup(favoriteIds) }) else null,
        )
        Spacer(Modifier.height(8.dp))
        if (!favoriteCollapsed) {
            favoriteSessions.forEach { item ->
                SessionListRow(item, displayData, interaction, cardColors, cardActions, extraCallbacks, batch)
            }
        }
    }
    if (otherSessions.isEmpty() && newSessions.isEmpty()) {
        Text(
            MyMessageBundle.message("sessions.noConversations"),
            color = muted, fontSize = 11.sp,
            modifier = Modifier.padding(start = 12.dp, top = 4.dp, bottom = 4.dp),
        )
    } else {
        val newIds = newSessions.map { it.info.sessionId.value }.toSet()
        val todayLabel = MyMessageBundle.message("sessions.time.today")
        val combined = (newSessions + otherSessions).sortedWith(
            compareByDescending<SessionItem> { it.info.sessionId.value in newIds }
                .thenByDescending { it.info.updatedAt ?: "" }
        )
        val grouped = combined.groupBy {
            if (it.info.sessionId.value in newIds) todayLabel
            else timeGroupLabel(it.info.updatedAt)
        }
        grouped.forEach { (label, list) ->
            val groupIds = list.map { it.info.sessionId.value }.toSet()
            Spacer(Modifier.height(8.dp))
            SectionTitle(
                label, titleFg,
                checkState = if (batch.active) groupCheckState(groupIds, batch.checkedIds) else null,
                onCheckToggle = if (batch.active) ({ batchCallbacks.onToggleGroup(groupIds) }) else null,
            )
            Spacer(Modifier.height(8.dp))
            list.filter { it.info.sessionId.value in newIds }.forEach { item ->
                SessionListRow(item, displayData, interaction, cardColors, cardActions, extraCallbacks, batch)
            }
            list.filter { it.info.sessionId.value !in newIds }.forEach { item ->
                SessionListRow(item, displayData, interaction, cardColors, cardActions, extraCallbacks, batch)
            }
        }
    }
}

@Composable
private fun SectionTitle(
    text: String,
    color: Color,
    showArrow: Boolean = false,
    collapsed: Boolean = false,
    onToggle: (() -> Unit)? = null,
    checkState: CheckState? = null,
    onCheckToggle: (() -> Unit)? = null,
) {
    val base = Modifier.fillMaxWidth().height(20.dp)
    val mod = when {
        onCheckToggle != null -> base.clickable { onCheckToggle() }
        onToggle != null -> base.clickable { onToggle() }
        else -> base
    }
    Row(
        modifier = mod.padding(start = 0.dp, end = 12.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (checkState != null) {
            CheckIndicator(checkState)
            Spacer(Modifier.width(6.dp))
        } else if (showArrow) {
            Chevron(if (collapsed) ChevronDirection.RIGHT else ChevronDirection.DOWN)
            Spacer(Modifier.width(2.dp))
        }
        Text(text, color = color, fontSize = 13.sp, fontWeight = FontWeight.Medium, lineHeight = 16.sp)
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
                Text(MyMessageBundle.message("session.batch.selectAll"), color = DevEcoTheme.foreground, fontSize = 12.sp)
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
private fun SessionListItem(
    item: SessionItem,
    displayData: SessionDisplayData,
    interaction: SessionInteraction,
    colors: SessionCardColors,
    actions: SessionCardActions,
    extraCallbacks: SessionExtraCallbacks,
    batch: BatchSelectState,
) {
    val id = item.info.sessionId.value
    val running = id in displayData.runningIds
    val isNew = id in displayData.newSessionIds
    val isNormal = id !in displayData.abnormalIds
    val isUnread = id in displayData.unreadIds
    SessionCard(
        state = SessionCardState(
            item = item, isRunning = running, isNew = isNew, isNormal = isNormal, isUnread = isUnread,
            startedAt = displayData.startedAtMap[id], activity = displayData.activityMap[id],
            hovered = (interaction.hoveredId == id && interaction.menuOpenId == null) || interaction.menuOpenId == id,
            selected = interaction.selectedSessionId == id,
            lastDuration = displayData.lastDurationMap[id],
            selectMode = batch.active,
            checked = id in batch.checkedIds,
        ),
        colors = colors,
        actions = actions,
        onHoverChange = { v ->
            if (interaction.menuOpenId == null) {
                interaction.onHoveredIdChange(if (v) id else if (interaction.hoveredId == id) null else interaction.hoveredId)
            }
        },
        onContextMenu = {
            interaction.onMenuOpenIdChange(id)
            showNativeSessionContextMenu(
                isRunning = running, favorite = item.favorite,
                isEmpty = isEmptyConversation(item.info.title),
                actions = SessionContextActions(
                    onRename = { extraCallbacks.onRename(item.info) },
                    onStopAndDelete = { extraCallbacks.onStopAndDelete(item.info) },
                    onDelete = { actions.onDelete(item.info) },
                    onArchive = { extraCallbacks.onArchive(item.info) },
                    onToggleFavorite = { extraCallbacks.onToggleFavorite(item.info) },
                    onMultiSelect = { extraCallbacks.onMultiSelect(item.info) },
                ),
                onDismiss = { interaction.onMenuOpenIdChange(null); interaction.onHoveredIdChange(null) },
            )
        },
    )
}

private fun timeGroupLabel(updatedAt: String?): String {
    if (updatedAt.isNullOrBlank()) return MyMessageBundle.message("sessions.time.earlier")
    return try {
        val date = LocalDate.parse(updatedAt.substring(0, 10))
        if (date == LocalDate.now()) MyMessageBundle.message("sessions.time.today") else "${date.year}/${date.monthValue}/${date.dayOfMonth}"
    } catch (e: Exception) {
        MyMessageBundle.message("sessions.time.earlier")
    }
}

@Composable
@OptIn(UnstableApi::class)
private fun SessionListRow(
    item: SessionItem,
    displayData: SessionDisplayData,
    interaction: SessionInteraction,
    colors: SessionCardColors,
    actions: SessionCardActions,
    extraCallbacks: SessionExtraCallbacks,
    batch: BatchSelectState,
) {
    val id = item.info.sessionId.value
    key(id) {
        SessionListItem(item, displayData, interaction, colors, actions, extraCallbacks, batch)
    }
}
