package org.deveco.code.sessions.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Column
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.deveco.code.DevEcoIcon
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.util.clickable
import org.deveco.code.util.hoverable
import org.jetbrains.jewel.ui.component.Text

enum class ConfigTab(
    private val displayKey: String,
    val iconName: String,
    val settingsId: String,
) {
    Models("sidebar.tab.models", "model", "ai.coding.models"),
    Mcp("sidebar.tab.mcp", "mcp", "ai.coding.mcp"),
    Skill("sidebar.tab.skill", "skill", "ai.coding.skill"),
    ;

    val displayName: String get() = MyMessageBundle.message(displayKey)
}

@Composable
@OptIn(ExperimentalComposeUiApi::class)
fun SidebarNewConversation(
    newConversationEnabled: Boolean,
    onNewConversation: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 12.dp),
    ) {
        SidebarNavRow(
            label = MyMessageBundle.message("toolwindow.deveco.new.title"),
            enabled = newConversationEnabled,
            onClick = onNewConversation,
        ) {
            DevEcoIcon(
                name = "new-chat",
                modifier = Modifier.size(16.dp),
                tint = if (newConversationEnabled) Color.Unspecified else DevEcoTheme.muted,
            )
        }
    }
}

@Composable
@OptIn(ExperimentalComposeUiApi::class)
fun SidebarNav(
    onOpenTab: (ConfigTab) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp),
    ) {
        ConfigTab.entries.forEach { tab ->
            SidebarNavRow(
                label = tab.displayName,
                onClick = { onOpenTab(tab) },
            ) {
                DevEcoIcon(name = tab.iconName, modifier = Modifier.size(16.dp))
            }
        }
    }
}

@Composable
@OptIn(ExperimentalComposeUiApi::class)
private fun SidebarNavRow(
    label: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
    leading: @Composable () -> Unit,
) {
    var hovered by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier.fillMaxWidth().height(34.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (hovered && enabled) DevEcoTheme.hoveredSessionBg else Color.Transparent)
            .clickable(
                enabled = enabled,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { onClick() }
            .hoverable { hovered = it }
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        leading()
        Spacer(Modifier.width(8.dp))
        Text(
            label,
            color = if (enabled) DevEcoTheme.cardFg else DevEcoTheme.muted,
            fontSize = 13.sp,
            fontWeight = FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.weight(1f))
    }
}
