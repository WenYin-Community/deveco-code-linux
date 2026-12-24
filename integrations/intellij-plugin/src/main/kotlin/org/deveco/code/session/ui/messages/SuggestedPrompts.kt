package org.deveco.code.session.ui.messages

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.deveco.code.DevEcoTheme
import org.deveco.code.util.clickable
import org.jetbrains.jewel.ui.component.Text

private val SUGGESTION_SHAPE = RoundedCornerShape(4.dp)

@Composable
internal fun SuggestedPrompts(
    prompts: List<String>,
    onSelect: (String) -> Unit,
    onHoverChange: (String?) -> Unit,
) {
    val opacity = remember(prompts) { Animatable(0f) }
    LaunchedEffect(opacity) {
        opacity.animateTo(1f, tween(durationMillis = 150))
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = DevEcoTheme.messageHorizontalPadding.dp, vertical = 8.dp)
            .graphicsLayer { alpha = opacity.value },
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // Shared hover state so moving between capsules reports the final target:
        // each capsule updates it on hover entry/exit, and a single observer
        // notifies the composer, avoiding stale null/prompt ordering across items.
        var hoveredPrompt by remember(prompts) { mutableStateOf<String?>(null) }
        DisposableEffect(prompts) {
            onDispose { onHoverChange(null) }
        }
        LaunchedEffect(hoveredPrompt) {
            onHoverChange(hoveredPrompt)
        }
        prompts.forEach { prompt ->
            val interactionSource = remember(prompt) { MutableInteractionSource() }
            val hovered by interactionSource.collectIsHoveredAsState()
            LaunchedEffect(hovered, prompt) {
                if (hovered) {
                    hoveredPrompt = prompt
                } else if (hoveredPrompt == prompt) {
                    hoveredPrompt = null
                }
            }
            val bg by animateColorAsState(
                targetValue = if (hovered) DevEcoTheme.hover else DevEcoTheme.panel,
                animationSpec = tween(durationMillis = 100),
                label = "suggestion-bg",
            )
            Row(
                modifier = Modifier
                    .widthIn(max = 560.dp)
                    .heightIn(min = 28.dp)
                    .clip(SUGGESTION_SHAPE)
                    .drawBehind { drawRect(bg) }
                    .clickable(
                        interactionSource = interactionSource,
                        indication = null,
                    ) { onSelect(prompt) }
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = prompt,
                    modifier = Modifier.weight(1f, fill = false),
                    color = DevEcoTheme.foreground,
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
