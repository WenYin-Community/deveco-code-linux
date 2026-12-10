package org.deveco.code.sessions.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.jetbrains.jewel.ui.component.Text

@Composable
internal fun SessionTooltip(title: String, updatedAt: String?) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Text(
            title,
            color = DevEcoTheme.cardFg,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        TooltipInfoRow {
            DeviceGlyph(DevEcoTheme.muted)
            Spacer(Modifier.width(6.dp))
            Text(
                MyMessageBundle.message("session.tooltip.localComputer"),
                color = DevEcoTheme.muted,
                fontSize = 12.sp,
            )
        }
        val timestamp = sessionUpdatedTimestamp(updatedAt)
        if (timestamp != null) {
            TooltipInfoRow {
                CalendarGlyph(DevEcoTheme.muted)
                Spacer(Modifier.width(6.dp))
                Text(
                    MyMessageBundle.message("session.tooltip.updatedAt", timestamp),
                    color = DevEcoTheme.muted,
                    fontSize = 12.sp,
                )
            }
        }
    }
}

@Composable
private fun TooltipInfoRow(content: @Composable () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        content()
    }
}

@Composable
private fun DeviceGlyph(color: Color) {
    Canvas(Modifier.size(14.dp)) {
        val stroke = 1.2.dp.toPx()
        val screen = Size(size.width - 3.dp.toPx(), size.height - 5.dp.toPx())
        drawRoundRect(
            color = color,
            topLeft = Offset(1.5.dp.toPx(), 1.5.dp.toPx()),
            size = screen,
            cornerRadius = CornerRadius(2.dp.toPx()),
            style = Stroke(stroke),
        )
        drawLine(
            color = color,
            start = Offset(4.dp.toPx(), size.height - 1.5.dp.toPx()),
            end = Offset(size.width - 4.dp.toPx(), size.height - 1.5.dp.toPx()),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
    }
}

@Composable
private fun CalendarGlyph(color: Color) {
    Canvas(Modifier.size(14.dp)) {
        val stroke = 1.2.dp.toPx()
        val left = 1.5.dp.toPx()
        val top = 2.5.dp.toPx()
        val width = size.width - 3.dp.toPx()
        val height = size.height - 4.dp.toPx()
        drawRoundRect(
            color = color,
            topLeft = Offset(left, top),
            size = Size(width, height),
            cornerRadius = CornerRadius(2.dp.toPx()),
            style = Stroke(stroke),
        )
        drawLine(
            color = color,
            start = Offset(left, top + 3.5.dp.toPx()),
            end = Offset(left + width, top + 3.5.dp.toPx()),
            strokeWidth = stroke,
        )
        drawLine(
            color = color,
            start = Offset(4.5.dp.toPx(), 1.dp.toPx()),
            end = Offset(4.5.dp.toPx(), 3.5.dp.toPx()),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = color,
            start = Offset(size.width - 4.5.dp.toPx(), 1.dp.toPx()),
            end = Offset(size.width - 4.5.dp.toPx(), 3.5.dp.toPx()),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
    }
}
