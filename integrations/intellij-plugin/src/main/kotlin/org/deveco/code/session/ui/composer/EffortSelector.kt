package org.deveco.code.session.ui.composer

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt
import org.deveco.code.DevEcoIcon
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.SessionController
import org.deveco.code.session.model.EffortChoice
import org.deveco.code.session.ui.messages.DropdownIconKey
import org.deveco.code.util.handCursor
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text

@Composable
internal fun EffortPickerContent(
    controller: SessionController,
    muted: Color,
    onModelClick: () -> Unit,
    onDismiss: () -> Unit,
) {
    val efforts = controller.efforts
    if (efforts.isEmpty()) return
    val selectedId = controller.selectedEffort?.id
    val selectedIndex = efforts.indexOfFirst { it.id == selectedId }.takeIf { it >= 0 } ?: 0
    val defaultIndex = efforts.indexOfFirst { it.id == controller.defaultEffortId }.takeIf { it >= 0 } ?: 0
    val (modelName, providerName) = controller.selectedModel?.let(::modelLabelParts)
        ?: (MyMessageBundle.message("composer.model.auto") to "")
    var previewIndex by remember(efforts) { mutableIntStateOf(selectedIndex) }
    LaunchedEffect(selectedIndex) { previewIndex = selectedIndex }
    val focusRequester = remember { FocusRequester() }
    val resetInteractionSource = remember { MutableInteractionSource() }
    val modelInteractionSource = remember { MutableInteractionSource() }
    val modelHovered by modelInteractionSource.collectIsHoveredAsState()

    LaunchedEffect(Unit) {
        withFrameNanos { }
        focusRequester.requestFocus()
    }

    val handleKeyEvent = { event: KeyEvent ->
        if (event.type != KeyEventType.KeyDown ||
            event.isCtrlPressed || event.isMetaPressed || event.isAltPressed || event.isShiftPressed
        ) {
            false
        } else {
            when (event.key) {
                Key.DirectionLeft -> {
                    previewIndex = (previewIndex - 1).coerceAtLeast(0)
                    true
                }
                Key.DirectionRight -> {
                    previewIndex = (previewIndex + 1).coerceAtMost(efforts.lastIndex)
                    true
                }
                Key.Enter, Key.NumPadEnter -> {
                    efforts.getOrNull(previewIndex)?.let { controller.selectEffort(it.id) }
                    true
                }
                Key.Escape -> {
                    onDismiss()
                    true
                }
                else -> false
            }
        }
    }

    Column(
        Modifier.fillMaxWidth()
            .padding(vertical = 2.dp)
            .focusRequester(focusRequester)
            .onPreviewKeyEvent(handleKeyEvent)
            .focusable(),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 1.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                MyMessageBundle.message("composer.effort.title"),
                color = DevEcoTheme.foreground,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            Box(
                Modifier.size(20.dp)
                    .clip(RoundedCornerShape(5.dp))
                    .clickable(
                        interactionSource = resetInteractionSource,
                        indication = null,
                        enabled = previewIndex != defaultIndex,
                    ) {
                        previewIndex = defaultIndex
                        controller.selectEffort(efforts[defaultIndex].id)
                    }
                    .handCursor(enabled = previewIndex != defaultIndex),
                contentAlignment = Alignment.Center,
            ) {
                DevEcoIcon(
                    name = "refresh",
                    contentDescription = MyMessageBundle.message("composer.effort.reset"),
                    modifier = Modifier.size(14.dp),
                    tint = if (previewIndex == defaultIndex) {
                        muted.copy(alpha = 0.35f)
                    } else {
                        DevEcoTheme.muted
                    },
                )
            }
        }
        Spacer(Modifier.height(3.dp))
        Row(
            Modifier.fillMaxWidth()
                .padding(horizontal = 8.dp)
                .height(26.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(
                    if (modelHovered) DevEcoTheme.subtleOverlay.copy(alpha = 0.5f)
                    else Color.Transparent
                )
                .clickable(interactionSource = modelInteractionSource, indication = null) { onModelClick() }
                .handCursor()
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                key = ModelIconKey,
                contentDescription = null,
                modifier = Modifier.size(12.dp),
                tint = DevEcoTheme.controlIcon,
            )
            Spacer(Modifier.width(5.dp))
            Text(
                if (providerName.isBlank() || providerName == modelName) modelName
                else "$modelName · $providerName",
                color = muted,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                efforts[previewIndex].name,
                color = DevEcoTheme.accent,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
            Spacer(Modifier.width(4.dp))
            Icon(
                key = DropdownIconKey,
                contentDescription = MyMessageBundle.message("session.model.selector"),
                modifier = Modifier.size(10.dp).rotate(-90f),
                tint = muted,
            )
        }
        Spacer(Modifier.height(4.dp))
        EffortSlider(
            efforts = efforts,
            selectedIndex = previewIndex,
            onChange = { previewIndex = it },
            onCommit = { index ->
                efforts.getOrNull(index)?.let { controller.selectEffort(it.id) }
            },
            modifier = Modifier.padding(horizontal = 8.dp),
        )
        Spacer(Modifier.height(1.dp))
        EffortTierLabels(
            efforts = efforts,
            selectedIndex = previewIndex,
            muted = muted,
            modifier = Modifier.padding(horizontal = 8.dp),
        )
    }
}

@Composable
private fun EffortSlider(
    efforts: List<EffortChoice>,
    selectedIndex: Int,
    onChange: (Int) -> Unit,
    onCommit: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    var widthPx by remember { mutableIntStateOf(0) }
    val thumbRadius = with(density) { 9.dp.toPx() }
    val trackHeight = with(density) { 8.dp.toPx() }
    val targetFraction = if (efforts.size <= 1) 0f else selectedIndex.toFloat() / efforts.lastIndex
    var dragging by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableFloatStateOf(targetFraction) }
    val fraction by animateFloatAsState(
        targetValue = if (dragging) dragFraction else targetFraction,
        animationSpec = if (dragging) snap()
        else tween(durationMillis = 160, easing = FastOutSlowInEasing),
    )

    Box(
        modifier.fillMaxWidth()
            .height(28.dp)
            .onSizeChanged { widthPx = it.width }
            .pointerInput(efforts.size, widthPx) {
                if (widthPx <= 0 || efforts.size <= 1) return@pointerInput
                fun fractionAt(x: Float): Float {
                    val usable = (widthPx - thumbRadius * 2).coerceAtLeast(1f)
                    return ((x - thumbRadius) / usable).coerceIn(0f, 1f)
                }
                fun indexAt(x: Float): Int {
                    return (fractionAt(x) * efforts.lastIndex).roundToInt()
                }
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    var index = indexAt(down.position.x)
                    var dragged = false
                    drag(down.id) { change ->
                        if (!dragged) {
                            dragged = true
                            dragging = true
                        }
                        dragFraction = fractionAt(change.position.x)
                        val nextIndex = indexAt(change.position.x)
                        if (nextIndex != index) {
                            index = nextIndex
                            onChange(index)
                        }
                        change.consume()
                    }
                    if (!dragged) onChange(index)
                    dragging = false
                    onCommit(index)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxWidth().height(28.dp)) {
            val centerY = size.height / 2f
            val startX = thumbRadius
            val endX = size.width - thumbRadius
            val trackWidth = (endX - startX).coerceAtLeast(0f)
            val radius = CornerRadius(trackHeight / 2f)
            val inactive = DevEcoTheme.popupBorder.copy(alpha = 0.28f)

            drawRoundRect(
                color = inactive,
                topLeft = Offset(startX, centerY - trackHeight / 2f),
                size = Size(trackWidth, trackHeight),
                cornerRadius = radius,
            )
            drawRoundRect(
                color = DevEcoTheme.accent,
                topLeft = Offset(startX, centerY - trackHeight / 2f),
                size = Size(trackWidth * fraction, trackHeight),
                cornerRadius = radius,
            )

            if (efforts.size > 1) {
                for (i in efforts.indices) {
                    val x = startX + trackWidth * (i.toFloat() / efforts.lastIndex)
                    drawCircle(
                        color = if (i <= selectedIndex) Color.White.copy(alpha = 0.85f)
                        else DevEcoTheme.popupBorder.copy(alpha = 0.55f),
                        radius = 1.5.dp.toPx(),
                        center = Offset(x, centerY),
                    )
                }
            }

            val thumbX = startX + trackWidth * fraction
            drawCircle(
                color = DevEcoTheme.accent.copy(alpha = 0.18f),
                radius = thumbRadius + 1.5.dp.toPx(),
                center = Offset(thumbX, centerY),
            )
            drawCircle(
                color = Color.White,
                radius = thumbRadius,
                center = Offset(thumbX, centerY),
            )
            drawCircle(
                color = DevEcoTheme.popupBorder.copy(alpha = 0.18f),
                radius = thumbRadius,
                center = Offset(thumbX, centerY),
                style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.dp.toPx()),
            )
        }
    }
}

@Composable
private fun EffortTierLabels(
    efforts: List<EffortChoice>,
    selectedIndex: Int,
    muted: Color,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier.fillMaxWidth().height(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (efforts.size <= 4) {
            efforts.forEachIndexed { index, effort ->
                Text(
                    effort.name,
                    color = if (index == selectedIndex) DevEcoTheme.foreground else muted.copy(alpha = 0.7f),
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.weight(1f),
                )
            }
        } else {
            Text(
                efforts.first().name,
                color = if (selectedIndex == 0) DevEcoTheme.foreground else muted.copy(alpha = 0.7f),
                fontSize = 10.sp,
                maxLines = 1,
            )
            Text(
                "${selectedIndex + 1} / ${efforts.size}",
                color = muted,
                fontSize = 10.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.weight(1f),
            )
            Text(
                efforts.last().name,
                color = if (selectedIndex == efforts.lastIndex) DevEcoTheme.foreground else muted.copy(alpha = 0.7f),
                fontSize = 10.sp,
                maxLines = 1,
            )
        }
    }
}
