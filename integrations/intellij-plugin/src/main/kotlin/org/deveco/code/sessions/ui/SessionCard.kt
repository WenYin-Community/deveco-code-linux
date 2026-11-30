package org.deveco.code.sessions.ui

import com.agentclientprotocol.annotations.UnstableApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import org.deveco.code.DevEcoIcon
import org.deveco.code.util.hoverable
import org.jetbrains.jewel.ui.icon.PathIconKey
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.agentclientprotocol.model.SessionInfo
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.ui.OrbitingLoadingIndicator
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text

internal enum class SessionCardStatus { NEW, RUNNING, NORMAL_UNREAD, NORMAL_READ, ABNORMAL_UNREAD, ABNORMAL_READ }

internal data class SessionCardColors(
    val hover: Color,
    val muted: Color,
    val accent: Color,
)

internal data class SessionCardActions(
    val onOpen: (SessionInfo) -> Unit,
    val onStop: (SessionInfo) -> Unit,
    val onDelete: (SessionInfo) -> Unit,
    val onToggleCheck: (SessionInfo) -> Unit = {},
)

internal data class SessionCardState(
    val item: SessionItem,
    val isRunning: Boolean,
    val isNew: Boolean,
    val isNormal: Boolean,
    val isUnread: Boolean,
    val startedAt: Long?,
    val activity: String?,
    val hovered: Boolean,
    val selected: Boolean,
    val lastDuration: Long?,
    val selectMode: Boolean = false,
    val checked: Boolean = false,
)

internal enum class CheckState { UNCHECKED, CHECKED, INDETERMINATE }

// Custom checkbox glyph: the plugin has no Jewel Checkbox usage to mirror and
// the design language here is flat 16dp icon cells, so draw the three states
// directly (empty ring / accent fill + checkmark / accent dash).
@Composable
internal fun CheckIndicator(state: CheckState, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(3.dp)
    val accent = DevEcoTheme.accent
    val border = DevEcoTheme.muted.copy(alpha = 0.7f)
    Box(
        modifier = modifier.size(16.dp).clip(shape)
            .background(if (state == CheckState.UNCHECKED) Color.Transparent else accent)
            .border(1.dp, if (state == CheckState.UNCHECKED) border else accent, shape),
        contentAlignment = Alignment.Center,
    ) {
        when (state) {
            CheckState.CHECKED -> Icon(
                key = PathIconKey("/icons/checkmark.svg", DevEcoTheme::class.java),
                contentDescription = null,
                modifier = Modifier.size(12.dp),
            )
            CheckState.INDETERMINATE -> Box(
                Modifier.size(11.dp, 2.dp).clip(RoundedCornerShape(1.dp)).background(Color.White),
            )
            CheckState.UNCHECKED -> Unit
        }
    }
}

@Composable
@OptIn(ExperimentalComposeUiApi::class, UnstableApi::class)
internal fun SessionCard(
    state: SessionCardState,
    colors: SessionCardColors,
    actions: SessionCardActions,
    onHoverChange: (Boolean) -> Unit,
    onContextMenu: () -> Unit,
) {
    val item = state.item
    val isRunning = state.isRunning
    val accent = colors.accent
    val muted = colors.muted
    val currentOnContextMenu by rememberUpdatedState(onContextMenu)
    val bg = when {
        state.hovered && state.selected -> DevEcoTheme.selectedHoveredSessionBg
        state.selected -> DevEcoTheme.selectedSessionBg
        state.hovered -> DevEcoTheme.hoveredSessionBg
        else -> Color.Transparent
    }
    Row(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(bg)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) {
                if (state.selectMode) actions.onToggleCheck(item.info)
                else actions.onOpen(item.info)
            }
            .hoverable(onHoverChange)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // In select mode the checkbox takes the icon slot: the status icon
            // is hidden so the row reads as a pick list, not a live session.
            if (state.selectMode) {
                CheckIndicator(if (state.checked) CheckState.CHECKED else CheckState.UNCHECKED)
            } else {
                StatusIndicator(
                    status = when {
                        isRunning -> SessionCardStatus.RUNNING
                        state.isNew && state.lastDuration == null -> SessionCardStatus.NEW
                        state.isNormal && state.isUnread -> SessionCardStatus.NORMAL_UNREAD
                        state.isNormal -> SessionCardStatus.NORMAL_READ
                        state.isUnread -> SessionCardStatus.ABNORMAL_UNREAD
                        else -> SessionCardStatus.ABNORMAL_READ
                    },
                    accent = accent,
                    muted = muted,
                )
            }
            Spacer(Modifier.width(10.dp))
            Text(
                displayTitle(item.info.title),
                modifier = Modifier.weight(1f),
                fontWeight = FontWeight.Medium,
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        // Batch selection replaces the per-card hover actions: click means
        // "toggle check" in select mode, so stop/delete/more must not compete.
        CardActionArea(
            isNew = state.isNew,
            running = isRunning,
            hovered = state.hovered && !state.selectMode,
            onStop = { actions.onStop(item.info) },
            onDelete = { actions.onDelete(item.info) },
            onMore = currentOnContextMenu,
        )
    }
}

@Composable
private fun CardActionArea(
    isNew: Boolean,
    running: Boolean,
    hovered: Boolean,
    onStop: () -> Unit,
    onDelete: () -> Unit,
    onMore: () -> Unit,
) {
    if (hovered) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (running) StopButton(onStop) else DeleteButton(onDelete)
            if (!isNew) {
                Spacer(Modifier.width(4.dp))
                MoreButton(onMore)
            }
        }
    }
}

@Composable
private fun StopButton(onStop: () -> Unit) {
    val interactionSource = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier.size(16.dp)
            .clickable(interactionSource = interactionSource, indication = null) { onStop() },
        contentAlignment = Alignment.Center,
    ) {
        DevEcoIcon(name = "session-stop")
    }
}

@Composable
private fun DeleteButton(onDelete: () -> Unit) {
    val interactionSource = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier.size(16.dp)
            .clickable(interactionSource = interactionSource, indication = null) { onDelete() },
        contentAlignment = Alignment.Center,
    ) {
        DevEcoIcon(name = "session-delete")
    }
}

@Composable
private fun MoreButton(onMore: () -> Unit) {
    val interactionSource = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier.size(16.dp)
            .clickable(interactionSource = interactionSource, indication = null) { onMore() },
        contentAlignment = Alignment.Center,
    ) {
        DevEcoIcon(name = "session-more")
    }
}

@Composable
private fun StatusIndicator(status: SessionCardStatus, accent: Color, muted: Color) {
    val size = 16.dp
    if (status == SessionCardStatus.RUNNING) {
        OrbitingLoadingIndicator(
            modifier = Modifier.size(size),
            ringColor = DevEcoTheme.loadingIndicatorColor,
            ballColor = DevEcoTheme.loadingIndicatorColor,
        )
        return
    }
    val iconName = when (status) {
        SessionCardStatus.NEW -> "session-new"
        SessionCardStatus.NORMAL_UNREAD -> "session-normal-unread"
        SessionCardStatus.NORMAL_READ -> "session-normal-read"
        SessionCardStatus.ABNORMAL_UNREAD -> "session-abnormal-unread"
        SessionCardStatus.ABNORMAL_READ -> "session-abnormal-read"
        SessionCardStatus.RUNNING -> "session-running"
    }
    DevEcoIcon(
        name = iconName,
        modifier = Modifier.size(size),
    )
}

private fun displayTitle(title: String?): String {
    if (title.isNullOrBlank() || isEmptyConversation(title)) return MyMessageBundle.message("session.new.title")
    val looksLikeDate = title.length >= 10 &&
        (title[4] == '-' || title[4] == '/') && (title[7] == '-' || title[7] == '/')
    val allDigits = title.length >= 10 && title.all { it.isDigit() }
    return if (looksLikeDate || allDigits) MyMessageBundle.message("session.new.title") else title
}
