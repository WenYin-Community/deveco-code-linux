package org.deveco.code.session.ui.messages.tool

import org.deveco.code.util.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.ui.drawTreeLine
import org.deveco.code.util.hoverable

@Composable
internal fun ToolCallCard(
    icon: ToolCallIcon,
    expanded: Boolean,
    onToggle: () -> Unit,
    header: @Composable (Modifier) -> Unit,
    hasContent: Boolean,
    content: @Composable () -> Unit,
) {
    var hovered by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .hoverable { hovered = it }
                .clickable(onClick = onToggle),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(14.dp), contentAlignment = Alignment.Center) {
                if (hovered) {
                    ToolCallExpander(
                        expanded = expanded,
                        contentDescription = MyMessageBundle.message(
                            if (expanded) "tool.collapse" else "tool.expand",
                        ),
                        modifier = Modifier.size(12.dp),
                    )
                } else {
                    ToolCallTypeIcon(icon)
                }
            }
            Spacer(Modifier.width(7.dp))
            header(Modifier.weight(1f))
        }

        if (expanded && hasContent) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .drawTreeLine(),
            ) {
                Spacer(Modifier.height(4.dp))
                content()
            }
        }
    }
}
