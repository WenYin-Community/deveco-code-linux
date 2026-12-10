package org.deveco.code.sessions.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.MarqueeAnimationMode
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.model.SessionInfo
import org.deveco.code.DevEcoIcon
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.ui.OrbitingLoadingIndicator
import org.deveco.code.util.clickable
import org.deveco.code.util.hoverable
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.component.Tooltip
import org.jetbrains.jewel.ui.icon.PathIconKey
import java.awt.Point
import kotlin.math.roundToInt

internal data class SessionCardActions(
    val onOpen: (SessionInfo) -> Unit,
    val onStop: (SessionInfo) -> Unit,
    val onDelete: (SessionInfo) -> Unit,
    val onTogglePinned: (SessionInfo) -> Unit,
    val onToggleCheck: (SessionInfo) -> Unit = {},
)

internal data class SessionCardStatus(
    val running: Boolean = false,
    val abnormal: Boolean = false,
    val unread: Boolean = false,
)

internal fun sessionCardStatus(running: Boolean, abnormal: Boolean, unread: Boolean): SessionCardStatus = SessionCardStatus(
    running = running,
    abnormal = abnormal,
    unread = unread,
)

internal data class SessionCardState(
    val item: SessionItem,
    val isNew: Boolean,
    val status: SessionCardStatus,
    val hovered: Boolean,
    val selected: Boolean,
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
@OptIn(ExperimentalComposeUiApi::class, ExperimentalFoundationApi::class, UnstableApi::class)
internal fun SessionCard(
    state: SessionCardState,
    accent: Color,
    actions: SessionCardActions,
    onHoverChange: (Boolean) -> Unit,
    onContextMenu: (Point) -> Unit,
    tooltipVisible: Boolean = state.hovered,
) {
    val item = state.item
    val isRunning = state.status.running
    val title = displayTitle(item.info.title)
    var titleOverflowed by remember(title) { mutableStateOf(false) }
    var rowBounds by remember { mutableStateOf<Rect?>(null) }
    var moreAnchor by remember { mutableStateOf(Point(0, 0)) }
    val currentOnContextMenu by rememberUpdatedState(onContextMenu)
    val bg = when {
        state.hovered && state.selected -> DevEcoTheme.selectedHoveredSessionBg
        state.selected -> DevEcoTheme.selectedSessionBg
        state.hovered -> DevEcoTheme.hoveredSessionBg
        else -> Color.Transparent
    }
    val density = LocalDensity.current.density
    SessionHoverTooltip(
        visible = tooltipVisible,
        anchorX = rowBounds?.right?.div(density)?.toInt(),
        rowTop = rowBounds?.top?.div(density)?.toInt(),
        title = title,
        updatedAt = item.info.updatedAt,
    )
    Row(
        modifier = Modifier.fillMaxWidth().height(36.dp)
            .onGloballyPositioned { rowBounds = it.boundsInWindow() }
            .clip(RoundedCornerShape(8.dp)).background(bg)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) {
                if (state.selectMode) {
                    actions.onToggleCheck(item.info)
                } else {
                    actions.onOpen(item.info)
                }
            }
            .hoverable(onHoverChange)
            .padding(start = 8.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f).clipToBounds()) {
            val titleContent: @Composable () -> Unit = {
                Text(
                    title,
                    modifier = Modifier.fillMaxWidth().then(
                        if (state.hovered && titleOverflowed) {
                            Modifier.basicMarquee(
                                iterations = Int.MAX_VALUE,
                                animationMode = MarqueeAnimationMode.Immediately,
                                initialDelayMillis = 350,
                                repeatDelayMillis = 600,
                                velocity = 24.dp,
                            )
                        } else {
                            Modifier
                        },
                    ),
                    fontWeight = if (state.selected) FontWeight.Medium else FontWeight.Normal,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    onTextLayout = {
                        if (!state.hovered) titleOverflowed = it.hasVisualOverflow
                    },
                )
            }
            titleContent()
        }
        Spacer(Modifier.width(8.dp))
        Box(contentAlignment = Alignment.CenterEnd) {
            when {
                state.selectMode -> CheckIndicator(
                    if (state.checked) CheckState.CHECKED else CheckState.UNCHECKED,
                )

                state.hovered -> CardActionArea(
                    isNew = state.isNew,
                    running = isRunning,
                    pinned = item.pinned,
                    selected = state.selected,
                    onStop = { actions.onStop(item.info) },
                    onTogglePinned = { actions.onTogglePinned(item.info) },
                    onMore = { currentOnContextMenu(moreAnchor) },
                    onMorePositioned = { moreAnchor = it },
                )

                else -> TrailingStatus(
                    status = state.status,
                    accent = accent,
                    updatedLabel = sessionUpdatedLabel(item.info.updatedAt),
                )
            }
        }
    }
}

@Composable
private fun CardActionArea(
    isNew: Boolean,
    running: Boolean,
    pinned: Boolean,
    selected: Boolean,
    onStop: () -> Unit,
    onTogglePinned: () -> Unit,
    onMore: () -> Unit,
    onMorePositioned: (Point) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (running) StopButton(onStop) else PinButton(pinned, selected, onTogglePinned)
        if (!isNew) {
            Spacer(Modifier.width(4.dp))
            MoreButton(selected, onMore, onMorePositioned)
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
private fun PinButton(pinned: Boolean, selected: Boolean, onTogglePinned: () -> Unit) {
    HoverIconButton(
        name = "session-pin",
        tooltip = MyMessageBundle.message(if (pinned) "session.menu.unpin" else "session.menu.pin"),
        selected = selected,
        active = pinned,
        onClick = onTogglePinned,
    )
}

@Composable
private fun MoreButton(selected: Boolean, onMore: () -> Unit, onPositioned: (Point) -> Unit) {
    val density = LocalDensity.current.density
    Box(
        Modifier.onGloballyPositioned { coordinates ->
            val bounds = coordinates.boundsInWindow()
            onPositioned(
                Point(
                    (bounds.right / density).roundToInt() + 4,
                    (bounds.bottom / density).roundToInt() + 4,
                ),
            )
        },
    ) {
        HoverIconButton(
            name = "session-more",
            tooltip = MyMessageBundle.message("session.menu.more"),
            selected = selected,
            onClick = onMore,
        )
    }
}

@Composable
@OptIn(ExperimentalFoundationApi::class)
private fun HoverIconButton(
    name: String,
    tooltip: String,
    selected: Boolean = false,
    active: Boolean = false,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    var hovered by remember { mutableStateOf(false) }
    Tooltip(tooltip = { Text(tooltip, fontSize = 12.sp) }) {
        Box(
            modifier = Modifier.size(16.dp)
                .hoverable { hovered = it }
                .clickable(interactionSource = interactionSource, indication = null) { onClick() },
            contentAlignment = Alignment.Center,
        ) {
            DevEcoIcon(
                name = name,
                contentDescription = tooltip,
                tint = when {
                    hovered || selected -> DevEcoTheme.cardFg
                    active -> DevEcoTheme.accent
                    else -> DevEcoTheme.muted
                },
            )
        }
    }
}

@Composable
private fun TrailingStatus(status: SessionCardStatus, accent: Color, updatedLabel: String?) {
    val hasStatus = status.running || status.abnormal || status.unread
    if (!hasStatus) {
        if (updatedLabel != null) {
            Text(
                updatedLabel,
                color = DevEcoTheme.muted,
                fontSize = 11.sp,
                maxLines = 1,
            )
        }
        return
    }
    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (status.running) {
            OrbitingLoadingIndicator(
                modifier = Modifier.size(14.dp),
                ringColor = DevEcoTheme.loadingIndicatorColor,
                ballColor = DevEcoTheme.loadingIndicatorColor,
            )
        }
        if (status.abnormal) {
            DevEcoIcon(
                name = "warn",
                contentDescription = MyMessageBundle.message("session.status.abnormal"),
                modifier = Modifier.size(14.dp),
                tint = DevEcoTheme.warning,
            )
        }
        if (status.unread) {
            Box(
                modifier = Modifier.size(6.dp).clip(CircleShape).background(accent),
            )
        }
    }
}

private fun displayTitle(title: String?): String {
    if (title.isNullOrBlank() || isEmptyConversation(title)) return MyMessageBundle.message("session.new.title")
    val looksLikeDate = title.length >= 10 &&
        (title[4] == '-' || title[4] == '/') && (title[7] == '-' || title[7] == '/')
    val allDigits = title.length >= 10 && title.all { it.isDigit() }
    return if (looksLikeDate || allDigits) MyMessageBundle.message("session.new.title") else title
}
