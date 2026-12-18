package org.deveco.code.session.ui

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.deveco.code.DevEcoTheme

internal fun Modifier.drawTreeLine(x: Dp = 7.dp): Modifier = drawBehind {
    val left = x.roundToPx().toFloat()
    drawRect(
        color = DevEcoTheme.treeLine,
        topLeft = Offset(left, 0f),
        size = Size(1f, size.height),
    )
}
