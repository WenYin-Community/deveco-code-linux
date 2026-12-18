package org.deveco.code.session.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.ConversationRow
import org.deveco.code.session.model.conversation.MessageGroup
import org.deveco.code.session.ui.messages.ActionButton
import org.deveco.code.util.handCursor
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.icons.AllIconsKeys

private const val MAX_VISIBLE_PROMPTS = 40
private const val PREVIEW_EXIT_DELAY_MS = 100L
private const val WHEEL_SETTLE_DELAY_MS = 100L
private val RIGHT_CONTROL_INSET = 16.dp

private object PromptPianoMetrics {
    val rowHeight = 12.dp
    val keyHeight = 2.dp
    val triggerWidth = 24.dp
    val activeWidth = 40.dp
    val popupGap = 8.dp
}

internal val PROMPT_RAIL_WIDTH = PromptPianoMetrics.activeWidth + RIGHT_CONTROL_INSET

internal data class PromptRailItem(
    val messageId: String,
    val groupIndex: Int,
    val ordinal: Int,
    val title: String,
    val reply: String,
    val bookmarked: Boolean,
)

internal data class PromptRailWindow(
    val first: Int,
    val count: Int,
) {
    val topFade: Boolean get() = first > 0
    fun bottomFade(total: Int): Boolean = first + count < total
}

internal fun promptRailWindow(total: Int, heightPx: Int, rowHeightPx: Int, requestedFirst: Int): PromptRailWindow {
    if (total <= 0 || heightPx <= 0 || rowHeightPx <= 0) return PromptRailWindow(0, 0)
    val count = minOf(MAX_VISIBLE_PROMPTS, heightPx / rowHeightPx, total)
    if (count == 0) return PromptRailWindow(0, 0)
    return PromptRailWindow(requestedFirst.coerceIn(0, total - count), count)
}

internal fun promptRailIsAtTail(window: PromptRailWindow, total: Int): Boolean =
    window.count > 0 && window.first + window.count >= total

internal fun promptRailRowAt(pointerY: Float, heightPx: Int, rowHeightPx: Int, count: Int): Int? {
    if (count <= 0 || rowHeightPx <= 0) return null
    val stackTop = (heightPx - count * rowHeightPx) / 2f
    if (pointerY < stackTop || pointerY >= stackTop + count * rowHeightPx) return null
    return ((pointerY - stackTop) / rowHeightPx).toInt().coerceIn(0, count - 1)
}

internal fun promptPianoWidthDp(row: Int, targetRow: Int?): Int = when (targetRow?.let { abs(row - it) }) {
    0 -> 22
    1 -> 18
    2 -> 14
    3 -> 11
    else -> 8
}

internal fun promptRailItems(groups: List<MessageGroup>, bookmarks: Set<String>): List<PromptRailItem> = groups
    .mapIndexedNotNull { index, group ->
        val prompt = group.parent
        if (prompt !is ConversationItem.User || prompt.internalOnly) return@mapIndexedNotNull null
        val (title, _) = promptPreviewText(prompt.text)
        PromptRailItem(prompt.id, index, 0, title, promptRailReply(groups, index), prompt.id in bookmarks)
    }
    .mapIndexed { ordinal, item -> item.copy(ordinal = ordinal) }

/**
 * Current prompt for the rail. At the bottom of the transcript the last prompt
 * stays current even when a short final turn cannot scroll its user row to the
 * top; otherwise use the last user row at or above the viewport top.
 */
internal fun currentPromptIdAt(
    groups: List<MessageGroup>,
    firstVisibleIndex: Int,
    atBottom: Boolean,
): String? {
    if (groups.isEmpty()) return null
    val index = firstVisibleIndex.coerceIn(0, groups.lastIndex)
    val visiblePrompt = groups.take(index + 1)
        .lastOrNull { (it.parent as? ConversationItem.User)?.internalOnly == false }
        ?.parent?.id
    if (!atBottom) return visiblePrompt
    return groups.asReversed()
        .firstOrNull { (it.parent as? ConversationItem.User)?.internalOnly == false }
        ?.parent?.id
        ?: visiblePrompt
}

internal fun currentPromptIdAtRows(
    rows: List<ConversationRow>,
    firstVisibleIndex: Int,
    atBottom: Boolean,
): String? {
    if (rows.isEmpty()) return null
    val index = firstVisibleIndex.coerceIn(0, rows.lastIndex)
    val visiblePrompt = rows.take(index + 1)
        .flatMap { it.groups }
        .lastOrNull { (it.group.parent as? ConversationItem.User)?.internalOnly == false }
        ?.group?.parent?.id
    if (!atBottom) return visiblePrompt
    return rows.asReversed()
        .flatMap { it.groups.asReversed() }
        .firstOrNull { (it.group.parent as? ConversationItem.User)?.internalOnly == false }
        ?.group?.parent?.id
        ?: visiblePrompt
}

/** First visible assistant response after [promptIndex], normalized for the hover preview. */
internal fun promptRailReply(groups: List<MessageGroup>, promptIndex: Int): String {
    for (index in (promptIndex + 1) until groups.size) {
        val item = groups[index].parent
        if (item is ConversationItem.User && !item.internalOnly) break
        if (item is ConversationItem.Assistant.Text && item.text.isNotBlank()) {
            return item.text.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .joinToString(" ")
                .replace(WHITESPACE, " ")
                .trim()
        }
    }
    return ""
}

internal fun promptRailFade(row: Int, count: Int, topFade: Boolean, bottomFade: Boolean): Float = when {
    topFade && row == 0 -> 0f
    topFade && row == 1 -> 0.25f
    topFade && row == 2 -> 0.55f
    topFade && row == 3 -> 0.8f
    bottomFade && row == count - 1 -> 0f
    bottomFade && row == count - 2 -> 0.25f
    bottomFade && row == count - 3 -> 0.55f
    bottomFade && row == count - 4 -> 0.8f
    else -> 1f
}

internal fun promptPreviewText(text: String): Pair<String, String> {
    val lines = text.lines()
    val titleIndex = lines.indexOfFirst { it.isNotBlank() }
    if (titleIndex < 0) return "" to ""
    return lines[titleIndex].trim() to lines.drop(titleIndex + 1)
        .joinToString(" ") { it.trim() }
        .replace(WHITESPACE, " ")
        .trim()
}

private val WHITESPACE = Regex("\\s+")

@Composable
internal fun PromptPianoRail(
    groups: List<MessageGroup>,
    currentPromptId: String?,
    bookmarks: Set<String>,
    onJump: (PromptRailItem) -> Unit,
    onToggleBookmark: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val rowHeightPx = with(density) { PromptPianoMetrics.rowHeight.roundToPx() }
    val focusManager = LocalFocusManager.current
    val items = promptRailItems(groups, bookmarks)
    if (items.isEmpty()) return
    val itemIds = items.map { it.messageId }
    val latestItems = rememberUpdatedState(items)
    val latestCurrentPromptId = rememberUpdatedState(currentPromptId)
    val latestOnJump = rememberUpdatedState(onJump)

    var heightPx by remember { mutableIntStateOf(0) }
    var firstVisible by remember { mutableIntStateOf(Int.MAX_VALUE) }
    var lastItemCount by remember { mutableIntStateOf(items.size) }
    var wasAtTail by remember { mutableStateOf(true) }
    var pointerTargetId by remember { mutableStateOf<String?>(null) }
    var focusTargetId by remember { mutableStateOf<String?>(null) }
    var focused by remember { mutableStateOf(false) }
    var railHovered by remember { mutableStateOf(false) }
    var previewHovered by remember { mutableStateOf(false) }
    var active by remember { mutableStateOf(false) }
    var pointerY by remember { mutableFloatStateOf(0f) }
    var scrolling by remember { mutableStateOf(false) }
    var frozenPreview by remember { mutableStateOf<PromptRailItem?>(null) }
    var previewExit by remember { mutableStateOf<Job?>(null) }
    var wheelSettle by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    val window = promptRailWindow(items.size, heightPx, rowHeightPx, firstVisible)
    val atTail = promptRailIsAtTail(window, items.size)
    val visibleItems = items.subList(window.first, window.first + window.count)
    val displayId = if (scrolling) frozenPreview?.messageId else pointerTargetId ?: focusTargetId
    val displayItem = items.find { it.messageId == displayId }
    val displayRow = visibleItems.indexOfFirst { it.messageId == displayId }.takeIf { it >= 0 }
    val previewRow = displayRow ?: if (scrolling && displayItem != null && window.count > 0) {
        (displayItem.ordinal - window.first).coerceIn(0, window.count - 1)
    } else {
        null
    }

    fun cancelExit() {
        previewExit?.cancel()
        previewExit = null
    }

    fun updatePointerTarget(y: Float) {
        val row = promptRailRowAt(y, heightPx, rowHeightPx, window.count)
        pointerTargetId = row?.let { visibleItems[it].messageId }
    }

    val pointerMoveState = rememberUpdatedState<(Float) -> Unit> { y ->
        pointerY = y
        if (!scrolling) updatePointerTarget(y)
    }
    val scrollState = rememberUpdatedState<(Int) -> Boolean> { delta ->
        val wasFollowingTail = atTail
        val nextFirst = (window.first + delta).coerceIn(0, items.size - window.count)
        if (nextFirst == window.first) {
            false
        } else {
            frozenPreview = items.find { it.messageId == displayId }
            firstVisible = if (wasFollowingTail && delta > 0) Int.MAX_VALUE else nextFirst
            wasAtTail = if (firstVisible == Int.MAX_VALUE) {
                true
            } else {
                promptRailIsAtTail(PromptRailWindow(nextFirst, window.count), items.size)
            }
            scrolling = true
            wheelSettle?.cancel()
            wheelSettle = scope.launch {
                delay(WHEEL_SETTLE_DELAY_MS)
                scrolling = false
                frozenPreview = null
                updatePointerTarget(pointerY)
            }
            true
        }
    }

    fun moveFocus(delta: Int) {
        val currentIndex = items.indexOfFirst { it.messageId == (pointerTargetId ?: focusTargetId) }
        val targetIndex = (if (currentIndex < 0) window.first else currentIndex) + delta
        val target = items.getOrNull(targetIndex.coerceIn(items.indices)) ?: return
        focusTargetId = target.messageId
        firstVisible = targetIndex.coerceIn(0, items.size - window.count)
        cancelExit()
    }

    LaunchedEffect(railHovered, previewHovered, focused) {
        if (railHovered || previewHovered || focused) {
            cancelExit()
            active = true
        } else {
            previewExit?.cancel()
            previewExit = scope.launch {
                delay(PREVIEW_EXIT_DELAY_MS)
                active = false
                pointerTargetId = null
                focusTargetId = null
                frozenPreview = null
                scrolling = false
            }
        }
    }
    LaunchedEffect(itemIds) {
        val validIds = itemIds.toHashSet()
        if (pointerTargetId !in validIds) pointerTargetId = null
        if (focusTargetId !in validIds) focusTargetId = null
        if (frozenPreview?.messageId !in validIds) frozenPreview = null
    }
    LaunchedEffect(items.size, window.first, window.count) {
        val grew = items.size > lastItemCount
        if (grew && wasAtTail) {
            firstVisible = Int.MAX_VALUE
        }
        lastItemCount = items.size
        wasAtTail = when {
            grew && wasAtTail -> true
            window.count == 0 -> wasAtTail
            else -> promptRailIsAtTail(window, items.size)
        }
    }
    LaunchedEffect(Unit) {
        snapshotFlow { focused to focusTargetId }.collectLatest { (isFocused, focusId) ->
            if (!isFocused || focusId != null) return@collectLatest
            val itemsNow = latestItems.value
            val currentWindow = promptRailWindow(itemsNow.size, heightPx, rowHeightPx, firstVisible)
            if (currentWindow.count == 0) return@collectLatest
            val currentIndex = itemsNow.indexOfFirst { it.messageId == latestCurrentPromptId.value }
            val targetIndex = if (currentIndex >= 0) currentIndex else currentWindow.first
            focusTargetId = itemsNow[targetIndex].messageId
            if (currentIndex >= 0) firstVisible = currentIndex.coerceIn(0, itemsNow.size - currentWindow.count)
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            previewExit?.cancel()
            wheelSettle?.cancel()
        }
    }

    Box(
        modifier
            .then(if (window.count > 0) Modifier.fillMaxHeight() else Modifier)
            .width(PROMPT_RAIL_WIDTH)
            .padding(end = RIGHT_CONTROL_INSET),
    ) {
        Box(
            Modifier
                .align(Alignment.CenterEnd)
                .width(if (active) PromptPianoMetrics.activeWidth else PromptPianoMetrics.triggerWidth)
                .fillMaxHeight()
                .onSizeChanged { heightPx = it.height }
                .onPromptRailHover(
                    onEnter = {
                        railHovered = true
                        cancelExit()
                    },
                    onMove = {
                        pointerMoveState.value(it)
                    },
                    onExit = { railHovered = false },
                )
                .onPromptRailScroll { delta -> scrollState.value(delta) }
                .focusable()
                .handCursor()
                .onFocusChanged { focused = it.isFocused }
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (event.key) {
                        Key.DirectionUp -> moveFocus(-1)
                        Key.DirectionDown -> moveFocus(1)
                        Key.Enter, Key.NumPadEnter, Key.Spacebar -> {
                            items.find { it.messageId == displayId }?.let(onJump)
                        }
                        Key.Escape -> {
                            focusTargetId = null
                            pointerTargetId = null
                            frozenPreview = null
                            focusManager.clearFocus()
                        }
                        Key.F10 -> if (event.isShiftPressed) {
                            displayItem?.let { onToggleBookmark(it.messageId) }
                        } else return@onPreviewKeyEvent false
                        Key.Menu -> displayItem?.let { onToggleBookmark(it.messageId) }
                        else -> return@onPreviewKeyEvent false
                    }
                    true
                }
                .pointerInput(itemIds, window.first, window.count) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            if (event.type != PointerEventType.Press) continue
                            val row = promptRailRowAt(
                                event.changes.first().position.y,
                                size.height,
                                rowHeightPx,
                                window.count,
                            ) ?: continue
                            val item = visibleItems[row].messageId
                                .let { id -> latestItems.value.firstOrNull { it.messageId == id } }
                                ?: continue
                            if (event.buttons.isSecondaryPressed) {
                                event.changes.forEach { it.consume() }
                                onToggleBookmark(item.messageId)
                            } else if (event.buttons.isPrimaryPressed) {
                                event.changes.forEach { it.consume() }
                                latestOnJump.value(item)
                            }
                        }
                    }
                }
                .semantics {
                    role = Role.Button
                    contentDescription = displayItem?.let {
                        val title = it.title.ifBlank { MyMessageBundle.message("session.nav.prompt.empty") }
                        MyMessageBundle.message("session.nav.prompt.position", it.ordinal + 1, items.size, title)
                    } ?: MyMessageBundle.message("session.nav.prompt.rail")
                    customActions = listOf(
                        CustomAccessibilityAction(
                            label = MyMessageBundle.message("session.nav.bookmark.toggle"),
                            action = {
                                val target = displayItem ?: return@CustomAccessibilityAction false
                                onToggleBookmark(target.messageId)
                                true
                            },
                        ),
                    )
                },
        ) {
            key(window.first, window.count) {
                Layout(
                    modifier = Modifier.fillMaxSize(),
                    content = {
                        visibleItems.forEachIndexed { row, item ->
                            val target = displayItem?.let { visibleItems.indexOfFirst { visible -> visible.messageId == it.messageId } }
                                ?.takeIf { it >= 0 }
                            val color = when {
                                item.messageId == currentPromptId -> DevEcoTheme.accent
                                item.messageId == displayId -> DevEcoTheme.foreground
                                item.bookmarked -> DevEcoTheme.promptBookmark
                                else -> DevEcoTheme.muted.copy(alpha = 0.6f)
                            }
                            Box(
                                Modifier
                                    .width(promptPianoWidthDp(row, target).dp)
                                    .height(PromptPianoMetrics.keyHeight)
                                    .clip(RoundedCornerShape(1.dp))
                                    .background(color),
                            )
                        }
                    },
                ) { measurables, constraints ->
                    val pitch = PromptPianoMetrics.rowHeight.roundToPx()
                    val stackHeight = window.count * pitch
                    val top = ((constraints.maxHeight - stackHeight) / 2).coerceAtLeast(0)
                    val placeables = measurables.map { it.measure(constraints.copy(minWidth = 0, minHeight = 0, maxHeight = pitch)) }
                    layout(constraints.maxWidth, constraints.maxHeight) {
                        placeables.forEachIndexed { index, placeable ->
                            val fraction = promptRailFade(index, window.count, window.topFade, window.bottomFade(items.size))
                            placeable.placeRelativeWithLayer(
                                constraints.maxWidth - placeable.width,
                                top + index * pitch + (pitch - placeable.height) / 2,
                            ) { alpha = fraction }
                        }
                    }
                }
            }
        }

        if (displayItem != null && active && previewRow != null) {
            val previewItem = if (scrolling) frozenPreview ?: displayItem else displayItem
            val popupGap = with(density) { PromptPianoMetrics.popupGap.roundToPx() }
            val provider = remember(heightPx, rowHeightPx, previewRow, window.count, popupGap) {
                PromptPreviewPositionProvider(heightPx, rowHeightPx, previewRow, window.count, popupGap)
            }
            Popup(
                popupPositionProvider = provider,
                onDismissRequest = {
                    pointerTargetId = null
                    focusTargetId = null
                    frozenPreview = null
                    focusManager.clearFocus()
                },
                properties = PopupProperties(focusable = false, dismissOnClickOutside = false),
            ) {
                val source = remember { MutableInteractionSource() }
                val hovered by source.collectIsHoveredAsState()
                LaunchedEffect(hovered) { previewHovered = hovered }
                val shape = RoundedCornerShape(10.dp)
                Box(
                    Modifier
                        .hoverable(source)
                        .widthIn(min = 280.dp, max = 340.dp)
                        .clip(shape)
                        .background(DevEcoTheme.popupBackground)
                        .border(1.dp, DevEcoTheme.popupBorder.copy(alpha = 0.7f), shape)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                ) {
                    Column(Modifier.fillMaxWidth()) {
                        Text(
                            previewItem.title.ifBlank { MyMessageBundle.message("session.nav.prompt.empty") },
                            modifier = Modifier.padding(end = 28.dp),
                            color = DevEcoTheme.foreground,
                            fontSize = 13.sp,
                            lineHeight = 18.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (previewItem.reply.isNotBlank()) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                previewItem.reply,
                                color = DevEcoTheme.mutedGray,
                                fontSize = 12.sp,
                                lineHeight = 18.sp,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    val bookmarked = previewItem.messageId in bookmarks
                    Box(Modifier.align(Alignment.TopEnd)) {
                        ActionButton(
                            onClick = { onToggleBookmark(previewItem.messageId) },
                            tint = if (bookmarked) DevEcoTheme.promptBookmark else DevEcoTheme.muted,
                            hoverTint = DevEcoTheme.promptBookmark,
                            tooltipText = MyMessageBundle.message(
                                if (bookmarked) "session.nav.bookmark.remove.tooltip" else "session.nav.bookmark.add.tooltip",
                            ),
                        ) { color ->
                            Icon(
                                key = if (bookmarked) AllIconsKeys.Nodes.Favorite else AllIconsKeys.Nodes.NotFavoriteOnHover,
                                contentDescription = MyMessageBundle.message("session.nav.bookmark.toggle"),
                                modifier = Modifier.height(14.dp).width(14.dp),
                                tint = color,
                            )
                        }
                    }
                }
            }
        }
    }
}

private class PromptPreviewPositionProvider(
    private val heightPx: Int,
    private val rowHeightPx: Int,
    private val row: Int,
    private val count: Int,
    private val popupGap: Int,
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val stackTop = (heightPx - count * rowHeightPx) / 2
        val centerY = stackTop + row * rowHeightPx + rowHeightPx / 2
        val x = anchorBounds.left - popupContentSize.width - popupGap
        val y = anchorBounds.top + centerY - popupContentSize.height / 2
        return IntOffset(
            x.coerceAtLeast(0),
            y.coerceIn(0, (windowSize.height - popupContentSize.height).coerceAtLeast(0)),
        )
    }
}

private fun Modifier.onPromptRailHover(
    onEnter: () -> Unit,
    onMove: (Float) -> Unit,
    onExit: () -> Unit,
): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            when (event.type) {
                PointerEventType.Enter -> onEnter()
                PointerEventType.Move -> onMove(event.changes.first().position.y)
                PointerEventType.Exit -> onExit()
            }
        }
    }
}

private fun Modifier.onPromptRailScroll(onScroll: (Int) -> Boolean): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        var remainder = 0f
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            if (event.type != PointerEventType.Scroll) continue
            remainder += event.changes.sumOf { it.scrollDelta.y.toDouble() }.toFloat()
            val steps = remainder.toInt()
            if (steps == 0) continue
            if (onScroll(steps)) {
                event.changes.forEach { it.consume() }
                remainder -= steps
            } else {
                remainder = 0f
            }
        }
    }
}
