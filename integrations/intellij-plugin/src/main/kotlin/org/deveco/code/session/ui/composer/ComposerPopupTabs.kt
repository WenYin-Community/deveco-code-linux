package org.deveco.code.session.ui.composer

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import org.deveco.code.util.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.jetbrains.jewel.ui.component.Text

@Composable
internal fun ComposerPopupTabs(
    labels: List<String>,
    selectedIndex: Int,
    height: Dp,
    muted: Color,
    accent: Color,
    onSelect: (Int) -> Unit,
) {
    // Root-space centers plus this container's root origin, combined during
    // composition: measuring inside the scrolling Row would bake in its padding
    // and drop the scroll offset, and any callback ordering stays harmless.
    val centers = remember(labels) { mutableStateListOf(*Array(labels.size) { 0f }) }
    var originX by remember { mutableFloatStateOf(0f) }
    val density = LocalDensity.current
    val indicatorWidth = 12.dp
    val targetCenter = (centers.getOrNull(selectedIndex) ?: 0f) - originX
    val animatedCenter by animateFloatAsState(
        targetValue = targetCenter,
        animationSpec = tween(durationMillis = 180),
        label = "composer-popup-tab-indicator",
    )
    val animatedX = with(density) {
        (animatedCenter.toDp() - indicatorWidth / 2f).coerceAtLeast(0.dp)
    }

    Box(
        Modifier
            .fillMaxWidth()
            .height(height)
            .onGloballyPositioned { originX = it.positionInRoot().x },
    ) {
        Row(
            Modifier
                .fillMaxSize()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            labels.forEachIndexed { index, label ->
                val selected = index == selectedIndex
                Column(
                    Modifier
                        .onGloballyPositioned { coordinates ->
                            centers[index] = coordinates.positionInRoot().x + coordinates.size.width / 2f
                        }
                        .clip(RoundedCornerShape(5.dp))
                        .clickable { onSelect(index) }
                        .padding(horizontal = 9.dp, vertical = 3.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        label,
                        color = if (selected) accent else muted,
                        fontSize = 12.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                    )
                    Spacer(Modifier.height(4.dp))
                }
            }
        }
        if (labels.isNotEmpty() && selectedIndex in labels.indices) {
            Box(
                Modifier
                    .align(Alignment.BottomStart)
                    .offset(x = animatedX)
                    .width(indicatorWidth)
                    .height(2.dp)
                    .clip(CircleShape)
                    .background(accent),
            )
        }
    }
}
