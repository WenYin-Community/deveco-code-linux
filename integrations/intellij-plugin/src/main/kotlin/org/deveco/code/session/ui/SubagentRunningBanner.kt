package org.deveco.code.session.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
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
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.deveco.code.DevEcoIcons
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.icons.AllIconsKeys

private val BANNER_HEIGHT = 44.dp
private val BANNER_RADIUS = 8.dp

/**
 * Composer-top notice while subagents run: person icon, live count and a
 * trailing chevron; the whole bar jumps to the subagent dock's list state.
 */
@Composable
internal fun SubagentRunningBanner(runningCount: Int, onClick: () -> Unit) {
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    Row(
        Modifier
            .fillMaxWidth()
            // Same horizontal inset as the composer container so both edges align.
            .padding(horizontal = DevEcoTheme.messageHorizontalPadding.dp)
            .height(BANNER_HEIGHT)
            .clip(RoundedCornerShape(BANNER_RADIUS))
            .background(DevEcoTheme.userBubbleBg)
            .then(
                if (hovered) Modifier.background(DevEcoTheme.muted.copy(alpha = 0.08f)) else Modifier,
            )
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .padding(start = 16.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            key = DevEcoIcons.iconKey("subagent-banner"),
            contentDescription = null,
            modifier = Modifier.size(16.dp),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            if (runningCount == 1) {
                MyMessageBundle.message("subagents.banner.running.one")
            } else {
                MyMessageBundle.message("subagents.banner.running", runningCount)
            },
            color = DevEcoTheme.foreground,
            fontSize = 13.sp,
            lineHeight = 16.sp,
            maxLines = 1,
            modifier = Modifier.weight(1f),
        )
        Icon(
            key = AllIconsKeys.General.ChevronRight,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = DevEcoTheme.muted,
        )
    }
}
