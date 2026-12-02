package org.deveco.code.session.ui.messages

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import org.deveco.code.DevEcoTheme
import org.jetbrains.jewel.ui.component.Text

@Composable
internal fun HighlightedText(
    text: String,
    ranges: List<IntRange>,
    modifier: Modifier = Modifier,
    maxLines: Int = 1,
) {
    val highlighted = buildAnnotatedString {
        append(text)
        ranges.forEach { range ->
            addStyle(
                SpanStyle(background = DevEcoTheme.linkAccent.copy(alpha = 0.24f)),
                range.first,
                range.last + 1,
            )
        }
    }
    Text(
        text = highlighted,
        color = DevEcoTheme.muted,
        fontSize = 11.sp,
        fontFamily = FontFamily.Monospace,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}
