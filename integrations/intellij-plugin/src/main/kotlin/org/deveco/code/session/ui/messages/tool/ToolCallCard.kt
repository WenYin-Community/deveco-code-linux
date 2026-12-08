package org.deveco.code.session.ui.messages.tool

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.Color
import org.deveco.code.MyMessageBundle

@Composable
internal fun ToolCallCard(
    expanded: Boolean,
    onToggle: () -> Unit,
    header: @Composable (Modifier) -> Unit,
    hasContent: Boolean,
    content: @Composable () -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .pointerHoverIcon(PointerIcon.Default, overrideDescendants = true)
                .clickable(onClick = onToggle),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(14.dp), contentAlignment = Alignment.Center) {
                ToolCallExpander(
                    expanded = expanded,
                    contentDescription = MyMessageBundle.message(
                        if (expanded) "tool.collapse" else "tool.expand",
                    ),
                    modifier = Modifier.size(12.dp),
                )
            }
            Spacer(Modifier.width(7.dp))
            header(Modifier.weight(1f))
        }

        if (expanded && hasContent) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .drawBehind {
                        val lineX = 7.dp.toPx()
                        drawLine(
                            color = Color(0xFF6F737A),
                            start = Offset(lineX, 0f),
                            end = Offset(lineX, size.height),
                            strokeWidth = 1f,
                        )
                    },
            ) {
                Spacer(Modifier.height(4.dp))
                content()
            }
        }
    }
}
