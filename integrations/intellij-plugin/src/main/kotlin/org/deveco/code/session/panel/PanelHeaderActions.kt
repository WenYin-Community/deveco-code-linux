package org.deveco.code.session.panel

import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.deveco.code.DevEcoIcons
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.util.handCursor
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.component.Tooltip

/** Side chat belongs to a panel tab, not to the conversation's header. */
@Composable
internal fun PanelHeaderActions(
    state: PanelState,
    onOpenChanges: () -> Unit,
    onOpenSubagents: () -> Unit,
    onTogglePanel: () -> Unit,
    findBar: (@Composable () -> Unit)? = null,
) {
    val focusManager = LocalFocusManager.current
    val rowCoordinates = remember { mutableStateOf<LayoutCoordinates?>(null) }
    val findCoordinates = remember { mutableStateOf<LayoutCoordinates?>(null) }
    val changesCoordinates = remember { mutableStateOf<LayoutCoordinates?>(null) }
    val subagentsCoordinates = remember { mutableStateOf<LayoutCoordinates?>(null) }
    val toggleCoordinates = remember { mutableStateOf<LayoutCoordinates?>(null) }
    val currentOnOpenChanges by rememberUpdatedState(onOpenChanges)
    val currentOnOpenSubagents by rememberUpdatedState(onOpenSubagents)
    val currentOnTogglePanel by rememberUpdatedState(onTogglePanel)
    val panelOpened by rememberUpdatedState(state.opened)
    val activeAction = activePanelHeaderAction(state)
    Row(
        Modifier
            .fillMaxWidth()
            .height(PANEL_TAB_STRIP_HEIGHT)
            .padding(end = 8.dp)
            .onGloballyPositioned { rowCoordinates.value = it }
            .pointerInput(Unit) {
                detectTapGestures { position ->
                    val row = rowCoordinates.value ?: return@detectTapGestures
                    val windowPosition = row.localToWindow(position)
                    // A tap inside the find bar belongs to its input and
                    // buttons: never clear focus there, or typing would stop
                    // the moment the caret is placed.
                    // The find bar can disappear while its last coordinates stay
                    // remembered; querying a detached node would throw from the
                    // Compose layout-coordinate API.
                    val attachedFindCoordinates = findCoordinates.value?.takeIf { it.isAttached }
                    if (attachedFindCoordinates?.boundsInWindow()?.contains(windowPosition) == true) {
                        return@detectTapGestures
                    }
                    focusManager.clearFocus()
                    when (
                        panelHeaderActionAt(
                            position = windowPosition,
                            changes = changesCoordinates.value?.boundsInWindow() ?: Rect.Zero,
                            subagents = subagentsCoordinates.value?.boundsInWindow() ?: Rect.Zero,
                            toggle = if (panelOpened) {
                                Rect.Zero
                            } else {
                                toggleCoordinates.value?.boundsInWindow() ?: Rect.Zero
                            },
                        )
                    ) {
                        PanelHeaderAction.CHANGES -> currentOnOpenChanges()
                        PanelHeaderAction.SUBAGENTS -> currentOnOpenSubagents()
                        PanelHeaderAction.TOGGLE -> currentOnTogglePanel()
                        null -> Unit
                    }
                }
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f))
        if (findBar != null) {
            Box(Modifier.onGloballyPositioned { findCoordinates.value = it }) {
                findBar()
            }
            Spacer(Modifier.width(4.dp))
        }
        HeaderButton(
            icon = "panel-changes",
            tooltip = MyMessageBundle.message("panel.entry.changes.tooltip"),
            active = activeAction == PanelHeaderAction.CHANGES,
            onClick = onOpenChanges,
            onCoordinatesChange = { changesCoordinates.value = it },
        )
        HeaderButton(
            icon = "panel-subagent",
            tooltip = MyMessageBundle.message("panel.entry.subagents.tooltip"),
            active = activeAction == PanelHeaderAction.SUBAGENTS,
            onClick = onOpenSubagents,
            onCoordinatesChange = { subagentsCoordinates.value = it },
        )
        // While the panel is open its tab strip owns the collapse control so it
        // stays pinned to the panel's right edge. The header only needs the
        // entry point while the panel is collapsed.
        if (!state.opened) {
            HeaderButton(
                icon = "panel-toggle",
                tooltip = MyMessageBundle.message("panel.entry.toggle.tooltip"),
                active = false,
                onClick = onTogglePanel,
                onCoordinatesChange = { toggleCoordinates.value = it },
            )
        }
    }
}

internal enum class PanelHeaderAction {
    CHANGES,
    SUBAGENTS,
    TOGGLE,
}

internal fun activePanelHeaderAction(state: PanelState): PanelHeaderAction? {
    if (!state.opened) return null
    return when (state.activeTab?.type) {
        PanelTabType.CHANGES -> PanelHeaderAction.CHANGES
        PanelTabType.SUBAGENTS -> PanelHeaderAction.SUBAGENTS
        else -> null
    }
}

internal fun panelHeaderActionAt(position: Offset, changes: Rect, subagents: Rect, toggle: Rect): PanelHeaderAction? =
    when {
        changes.contains(position) -> PanelHeaderAction.CHANGES
        subagents.contains(position) -> PanelHeaderAction.SUBAGENTS
        toggle.contains(position) -> PanelHeaderAction.TOGGLE
        else -> null
    }

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HeaderButton(
    icon: String,
    tooltip: String,
    active: Boolean,
    onClick: () -> Unit,
    onCoordinatesChange: (LayoutCoordinates) -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val currentOnClick by rememberUpdatedState(onClick)
    val shape = RoundedCornerShape(DevEcoTheme.actionButtonRadius.dp)
    val background = when {
        hovered && active -> DevEcoTheme.selectedBg
        hovered -> DevEcoTheme.linkAccent.copy(alpha = 0.12f)
        else -> Color.Transparent
    }
    val color = when {
        hovered -> DevEcoTheme.linkAccent
        active -> DevEcoTheme.accent
        else -> DevEcoTheme.foreground
    }
    val button = @Composable {
        Box(
            Modifier
                .size(PANEL_ACTION_BUTTON_SIZE)
                .clip(shape)
                .background(background)
                .handCursor()
                .onGloballyPositioned(onCoordinatesChange)
                .hoverable(interaction)
                .focusable(interactionSource = interaction)
                .onKeyEvent { event ->
                    if (
                        event.type == KeyEventType.KeyDown &&
                        (event.key == Key.Enter || event.key == Key.Spacebar)
                    ) {
                        currentOnClick()
                        true
                    } else {
                        false
                    }
                }
                .semantics {
                    role = Role.Button
                    contentDescription = tooltip
                    onClick(label = tooltip) {
                        currentOnClick()
                        true
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                key = DevEcoIcons.iconKey(icon),
                contentDescription = tooltip,
                modifier = Modifier.size(PANEL_ACTION_ICON_SIZE),
                tint = color,
            )
        }
    }
    Tooltip(tooltip = { Text(tooltip, fontSize = 12.sp) }) { button() }
}
