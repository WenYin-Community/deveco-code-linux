package org.deveco.code.search

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.jetbrains.jewel.ui.component.Text

@Composable
internal fun SearchShortcutFooter() {
    val hintColor = DevEcoTheme.controlIcon
    Column(Modifier.fillMaxWidth()) {
        Box(
            Modifier.fillMaxWidth().height(1.dp)
                .background(DevEcoTheme.popupBorder.copy(alpha = 0.32f)),
        )
        Row(
            Modifier.fillMaxWidth().height(34.dp)
                .background(DevEcoTheme.subtleOverlay.copy(alpha = 0.32f))
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                SearchFooterHint(listOf("↑↓"), MyMessageBundle.message("search.global.footer.select"), hintColor)
                SearchFooterHint(listOf("↵"), MyMessageBundle.message("search.global.footer.open"), hintColor)
                SearchFooterHint(
                    listOf("Tab", "Shift+Tab"),
                    MyMessageBundle.message("search.global.footer.switchCategory"),
                    hintColor,
                )
            }
            Spacer(Modifier.width(10.dp))
            SearchFooterHint(listOf("Esc"), MyMessageBundle.message("search.global.footer.close"), hintColor)
        }
    }
}

@Composable
private fun SearchFooterHint(keys: List<String>, label: String, muted: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        keys.forEachIndexed { index, key ->
            if (index > 0) {
                Text(" / ", color = muted, fontSize = 10.sp)
            }
            Text(
                key,
                color = muted,
                fontSize = 10.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .background(DevEcoTheme.subtleOverlay.copy(alpha = 0.75f))
                    .border(1.dp, DevEcoTheme.popupBorder.copy(alpha = 0.45f), RoundedCornerShape(4.dp))
                    .padding(horizontal = 5.dp, vertical = 2.dp),
            )
        }
        Spacer(Modifier.width(5.dp))
        Text(label, color = muted, fontSize = 11.sp, maxLines = 1)
    }
}
