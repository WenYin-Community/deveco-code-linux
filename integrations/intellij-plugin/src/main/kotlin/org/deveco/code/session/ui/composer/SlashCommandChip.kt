package org.deveco.code.session.ui.composer

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.deveco.code.DevEcoIcon
import org.deveco.code.DevEcoTheme
import org.deveco.code.session.ui.findHighlightedText
import org.deveco.code.session.ui.findHitReveal
import org.deveco.code.session.ui.selection.selectionAtomBlock
import org.jetbrains.jewel.ui.component.Text

/**
 * The compact slash-command token shown both inside the composer and in the
 * transcript, so a sent command reads the same as the one the user selected.
 */
@Composable
internal fun SlashCommandChip(command: ComposerSlashCommand, findRunKey: String? = null, blockKey: String? = null) {
    Row(
        modifier = Modifier
            .height(20.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(DevEcoTheme.accent.copy(alpha = 0.10f))
            .selectionAtomBlock(blockKey)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DevEcoIcon(
            name = command.icon,
            tint = DevEcoTheme.accent,
            modifier = Modifier.size(14.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = if (findRunKey != null) {
                findHighlightedText(command.label, findRunKey)
            } else {
                AnnotatedString(command.label)
            },
            color = DevEcoTheme.accent,
            fontSize = 13.sp,
            lineHeight = 19.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .widthIn(max = 220.dp)
                .then(if (findRunKey != null) Modifier.findHitReveal(findRunKey) else Modifier),
        )
    }
}
