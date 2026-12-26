package org.deveco.code.session.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.v2.ScrollbarAdapter
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import org.deveco.code.DevEcoTheme
import org.deveco.code.session.ui.selection.selectionExclusion
import org.deveco.code.util.hoverable

private const val SCROLLBAR_HIDE_DELAY_MS = 300L

private data class ScrollbarVisibilityState(
    val canScroll: Boolean,
    val active: Boolean,
    val hovered: Boolean,
)

@Composable
internal fun SessionVerticalScrollbar(
    adapter: ScrollbarAdapter,
    canScroll: () -> Boolean,
    isScrolling: () -> Boolean,
    isInteracting: () -> Boolean = { false },
    modifier: Modifier = Modifier,
) {
    val currentCanScroll by rememberUpdatedState(canScroll)
    val currentIsScrolling by rememberUpdatedState(isScrolling)
    val currentIsInteracting by rememberUpdatedState(isInteracting)
    var visible by remember { mutableStateOf(false) }
    var hovered by remember { mutableStateOf(false) }

    LaunchedEffect(adapter) {
        snapshotFlow {
            ScrollbarVisibilityState(
                canScroll = currentCanScroll(),
                active = currentIsScrolling() || currentIsInteracting(),
                hovered = hovered,
            )
        }.collectLatest { state ->
            if (!state.canScroll) {
                visible = false
            } else if (state.active || state.hovered) {
                visible = true
            } else {
                delay(SCROLLBAR_HIDE_DELAY_MS)
                visible = false
            }
        }
    }

    val alpha by animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = tween(durationMillis = 200),
        label = "scrollbar-alpha",
    )

    VerticalScrollbar(
        adapter = adapter,
        modifier = modifier
            .selectionExclusion()
            .hoverable { hovered = it }
            .graphicsLayer { this.alpha = alpha },
        style = ScrollbarStyle(
            minimalHeight = 16.dp,
            thickness = 6.dp,
            shape = RoundedCornerShape(3.dp),
            hoverDurationMillis = 300,
            unhoverColor = DevEcoTheme.scrollbarThumb,
            hoverColor = DevEcoTheme.scrollbarThumbHover,
        ),
    )
}
