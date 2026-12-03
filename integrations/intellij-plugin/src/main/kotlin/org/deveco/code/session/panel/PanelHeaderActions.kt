package org.deveco.code.session.panel

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.deveco.code.DevEcoIcons
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.ui.messages.ActionButton
import org.jetbrains.jewel.ui.component.Icon

/** Side chat belongs to a panel tab, not to the conversation's header. */
@Composable
internal fun PanelHeaderActions(
    state: PanelState,
    onOpenChanges: () -> Unit,
    onOpenSubagents: () -> Unit,
    onTogglePanel: () -> Unit,
) {
    val activeType = state.activeTab?.type?.takeIf { state.opened }
    Row(
        Modifier
            .fillMaxWidth()
            .height(PANEL_TAB_STRIP_HEIGHT)
            .padding(end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f))
        HeaderButton(
            icon = "panel-changes",
            tooltip = MyMessageBundle.message("panel.entry.changes.tooltip"),
            active = activeType == PanelTabType.CHANGES,
            onClick = onOpenChanges,
        )
        HeaderButton(
            icon = "panel-subagent",
            tooltip = MyMessageBundle.message("panel.entry.subagents.tooltip"),
            active = activeType == PanelTabType.SUBAGENTS,
            onClick = onOpenSubagents,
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
            )
        }
    }
}

@Composable
private fun HeaderButton(icon: String, tooltip: String, active: Boolean, onClick: () -> Unit) {
    // Same button primitive as the conversation's message actions, so the
    // hover treatment and the native tooltip come from one place (§6 P1).
    ActionButton(
        onClick = onClick,
        tint = if (active) DevEcoTheme.accent else DevEcoTheme.foreground,
        hoverTint = DevEcoTheme.linkAccent,
        hoverBackground = if (active) DevEcoTheme.selectedBg else null,
        tooltipText = tooltip,
    ) { color ->
        Icon(
            key = DevEcoIcons.iconKey(icon),
            contentDescription = tooltip,
            modifier = Modifier.size(DevEcoTheme.actionIconSize.dp),
            tint = color,
        )
    }
}
