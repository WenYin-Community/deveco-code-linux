package org.deveco.code.session.ui.composer

import androidx.compose.foundation.ScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.ExperimentalFoundationApi
import org.deveco.code.util.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import kotlin.math.roundToInt
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.SessionController
import org.deveco.code.session.model.QueuedPrompt
import org.deveco.code.session.model.prompt.promptName
import org.deveco.code.session.ui.selection.SelectionContainerKind
import org.deveco.code.session.ui.selection.selectionScrollPort
import org.deveco.code.util.hoverable
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.component.Tooltip
import org.jetbrains.jewel.ui.icons.AllIconsKeys

private val QUEUE_ROW_HEIGHT = 40.dp
private val QUEUE_ROW_PITCH = 41.dp
private val QUEUE_CARD_RADIUS = 20.dp
private val QUEUE_CARD_SHAPE = RoundedCornerShape(
    topStart = QUEUE_CARD_RADIUS,
    topEnd = QUEUE_CARD_RADIUS,
    bottomEnd = 0.dp,
    bottomStart = 0.dp,
)
private const val QUEUE_VISIBLE_ROWS = 3

@Composable
internal fun QueuedPromptsPanel(
    controller: SessionController,
    muted: Color,
    accent: Color,
) {
    val items = controller.queuedPrompts
    if (items.isEmpty()) return
    val turnActive = controller.responding || controller.serverTurn
    val visibleRows = items.size.coerceAtMost(QUEUE_VISIBLE_ROWS)
    val viewportHeight = QUEUE_ROW_HEIGHT * visibleRows + 1.dp * (visibleRows - 1)
    val scrollState = rememberScrollState()

    Box(
        Modifier
            .fillMaxWidth()
            .padding(start = 24.dp, top = 6.dp, end = 24.dp)
            // The composer card is drawn after this panel. Extending the queue
            // background under its rounded top corners makes the two surfaces
            // meet instead of showing a gap between two separate cards.
            .drawBehind {
                drawRect(
                    color = DevEcoTheme.queuedPromptBackground,
                    topLeft = Offset(0f, size.height),
                    size = Size(size.width, QUEUE_CARD_RADIUS.toPx()),
                )
            }
            .clip(QUEUE_CARD_SHAPE)
            .background(DevEcoTheme.queuedPromptBackground)
            .border(
                1.dp,
                DevEcoTheme.queuedPromptBorder,
                QUEUE_CARD_SHAPE,
            ),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(viewportHeight)
                .clipToBounds()
                .selectionScrollPort(SelectionContainerKind.QUEUED_PROMPTS, scrollState),
        ) {
            Column(Modifier.fillMaxWidth().verticalScroll(scrollState)) {
                items.forEachIndexed { index, item ->
                    QueuedPromptRow(
                        item = item,
                        index = index,
                        lastIndex = items.lastIndex,
                        muted = muted,
                        accent = accent,
                        frontCanSteer = turnActive && index == 0,
                        onMove = controller::moveQueuedPrompt,
                        onSendNow = { controller.sendQueuedPromptNow(item.id) },
                        onEdit = { controller.editQueuedPrompt(item.id) },
                        onDelete = { controller.removeQueuedPrompt(item.id) },
                    )
                    if (index < items.lastIndex) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(1.dp)
                                .padding(horizontal = 10.dp)
                                .background(DevEcoTheme.popupBorder.copy(alpha = 0.14f)),
                        )
                    }
                }
            }
            if (scrollState.maxValue > 0) {
                VerticalScrollbar(
                    adapter = rememberScrollbarAdapter(scrollState),
                    modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(end = 2.dp),
                    style = ScrollbarStyle(
                        minimalHeight = 16.dp,
                        thickness = 5.dp,
                        shape = RoundedCornerShape(3.dp),
                        hoverDurationMillis = 300,
                        unhoverColor = muted.copy(alpha = 0.3f),
                        hoverColor = muted.copy(alpha = 0.6f),
                    ),
                )
            }
        }
    }
}

@Composable
private fun QueuedPromptRow(
    item: QueuedPrompt,
    index: Int,
    lastIndex: Int,
    muted: Color,
    accent: Color,
    frontCanSteer: Boolean,
    onMove: (Int, Int) -> Unit,
    onSendNow: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val currentIndex by rememberUpdatedState(index)
    val last by rememberUpdatedState(lastIndex)
    val density = LocalDensity.current
    val rowPitchPx = with(density) { QUEUE_ROW_PITCH.toPx() }
    var hovered by remember(item.id) { mutableStateOf(false) }
    var dragging by remember(item.id) { mutableStateOf(false) }
    var dragOffset by remember(item.id) { mutableFloatStateOf(0f) }
    val title = item.text.lineSequence().firstOrNull()?.trim().orEmpty().ifBlank {
        item.attachments.firstOrNull()?.promptName()
            ?: item.fileReferences.firstOrNull()?.path?.substringAfterLast('/')
            ?: MyMessageBundle.message("session.queue.empty")
    }
    val detail = buildList {
        if (item.attachments.isNotEmpty()) {
            add(MyMessageBundle.message("session.queue.attachments", item.attachments.size))
        }
        if (item.fileReferences.isNotEmpty()) {
            add(MyMessageBundle.message("session.queue.references", item.fileReferences.size))
        }
    }.joinToString(" · ")

    Row(
        Modifier
            .fillMaxWidth()
            .height(QUEUE_ROW_HEIGHT)
            .graphicsLayer { translationY = dragOffset }
            .zIndex(if (dragging) 1f else 0f)
            .background(
                when {
                    dragging -> accent.copy(alpha = 0.08f)
                    hovered -> DevEcoTheme.controlHoverBg.copy(alpha = 0.5f)
                    else -> Color.Transparent
                },
            )
            .hoverable { hovered = it }
            .padding(start = 6.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(24.dp)
                .pointerInput(item.id) {
                    detectDragGestures(
                        onDragStart = {
                            dragging = true
                            dragOffset = 0f
                        },
                        onDragEnd = {
                            val target = (currentIndex + (dragOffset / rowPitchPx).roundToInt())
                                .coerceIn(0, last)
                            dragOffset = 0f
                            dragging = false
                            if (target != currentIndex) onMove(currentIndex, target)
                        },
                        onDragCancel = {
                            dragOffset = 0f
                            dragging = false
                        },
                        onDrag = { change, amount ->
                            change.consume()
                            dragOffset += amount.y
                        },
                    )
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                key = AllIconsKeys.General.Drag,
                contentDescription = MyMessageBundle.message("session.queue.reorder"),
                modifier = Modifier.size(12.dp),
                tint = DevEcoTheme.controlIcon.copy(alpha = 0.7f),
            )
        }
        Text(
            text = title,
            color = DevEcoTheme.foreground,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (detail.isNotEmpty()) {
            Spacer(Modifier.width(8.dp))
            Text(
                text = detail,
                color = muted,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 96.dp),
            )
        }
        Spacer(Modifier.width(4.dp))
        QueueActionButton(
            icon = AllIconsKeys.General.ArrowUp,
            description = MyMessageBundle.message(
                if (frontCanSteer) "session.queue.steer" else "session.queue.sendNow",
            ),
            tint = DevEcoTheme.controlIcon,
            hoverTint = accent,
            onClick = onSendNow,
        )
        QueueActionButton(
            icon = AllIconsKeys.Actions.Edit,
            description = MyMessageBundle.message("session.queue.edit"),
            tint = DevEcoTheme.controlIcon,
            hoverTint = accent,
            onClick = onEdit,
        )
        QueueActionButton(
            icon = AllIconsKeys.General.Delete,
            description = MyMessageBundle.message("session.queue.delete"),
            tint = DevEcoTheme.controlIcon,
            hoverTint = DevEcoTheme.red,
            onClick = onDelete,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun QueueActionButton(
    icon: org.jetbrains.jewel.ui.icon.IconKey,
    description: String,
    tint: Color,
    hoverTint: Color,
    onClick: () -> Unit,
) {
    var hovered by remember { mutableStateOf(false) }
    Tooltip(tooltip = { Text(description, fontSize = 12.sp) }) {
        Box(
            Modifier
                .size(28.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(if (hovered) DevEcoTheme.controlHoverBg else Color.Transparent)
                .hoverable { hovered = it }
                .clickable { onClick() },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                key = icon,
                contentDescription = description,
                modifier = Modifier.size(13.dp),
                tint = if (hovered) hoverTint else tint,
            )
        }
    }
}
