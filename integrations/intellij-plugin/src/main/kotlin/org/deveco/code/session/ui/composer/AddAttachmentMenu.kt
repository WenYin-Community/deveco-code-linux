package org.deveco.code.session.ui.composer

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.deveco.code.DevEcoIcons
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.util.handCursor
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.component.Tooltip

@Composable
@OptIn(ExperimentalFoundationApi::class)
internal fun AddAttachmentButton(
    active: Boolean,
    onOpenMentionPicker: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()

    Tooltip(
        tooltip = { Text(MyMessageBundle.message("composer.attachment.add"), fontSize = 12.sp) },
    ) {
        Box(
            Modifier
                .clip(RoundedCornerShape(6.dp))
                .background(if (hovered || active) DevEcoTheme.controlHoverBg else Color.Transparent)
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    onClick = onOpenMentionPicker,
                )
                .handCursor()
                .padding(4.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                key = DevEcoIcons.iconKey("add"),
                contentDescription = MyMessageBundle.message("composer.attachment.add"),
                modifier = Modifier.size(16.dp),
                tint = DevEcoTheme.foreground,
            )
        }
    }
}
