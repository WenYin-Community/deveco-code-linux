package org.deveco.code.session.ui

import androidx.compose.foundation.ScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import org.deveco.code.util.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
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
import com.intellij.ui.JBColor
import java.awt.Cursor
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.session.model.SessionFindResult
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.ui.messages.HighlightedText
import org.deveco.code.session.ui.messages.MessageTimeFormatter
import org.deveco.code.util.hoverable
import org.jetbrains.jewel.bridge.toComposeColor
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.icons.AllIconsKeys

@Composable
internal fun SessionFindPanel(
    query: String,
    results: List<SessionFindResult>,
    selectedIndex: Int,
    onQueryChange: (String) -> Unit,
    onSelectedIndexChange: (Int) -> Unit,
    onSelect: (SessionFindResult) -> Unit,
    onClose: () -> Unit,
    selectAllTick: Int,
) {
    val focusRequester = remember { FocusRequester() }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var input by remember { mutableStateOf(TextFieldValue(query, TextRange(query.length))) }
    var dragOffset by remember { mutableStateOf(Offset.Zero) }
    val popupPositionProvider = remember(dragOffset) { SessionFindPopupPositionProvider(dragOffset) }
    val moveCursor = remember { PointerIcon(Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)) }
    LaunchedEffect(Unit, selectAllTick) {
        focusRequester.requestFocus()
        input = input.copy(text = query, selection = TextRange(0, query.length))
    }
    fun changeQuery(value: TextFieldValue) {
        input = value
        onQueryChange(value.text.take(200))
    }
    Popup(
        popupPositionProvider = popupPositionProvider,
        onDismissRequest = onClose,
        properties = PopupProperties(focusable = true, dismissOnBackPress = true, dismissOnClickOutside = true),
    ) {
        BoxWithConstraints {
            val resultMaxHeight = minOf(320.dp, (maxHeight - 68.dp).coerceAtLeast(120.dp))
            Column(
                Modifier
                    .width(minOf(440.dp, maxWidth))
                    .clip(RoundedCornerShape(6.dp))
                    .background(DevEcoTheme.popupBackground)
                    .border(1.dp, DevEcoTheme.popupBorder, RoundedCornerShape(6.dp))
                    .onPreviewKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when (event.key) {
                            Key.Escape -> { onClose(); true }
                            Key.DirectionUp, Key.DirectionDown -> {
                                if (results.isEmpty()) return@onPreviewKeyEvent true
                                val delta = if (event.key == Key.DirectionUp) -1 else 1
                                val next = (selectedIndex + delta).coerceIn(results.indices)
                                onSelectedIndexChange(next)
                                scope.launch { listState.animateScrollToItem(next) }
                                true
                            }
                            Key.Enter, Key.NumPadEnter -> {
                                results.getOrNull(selectedIndex)?.let(onSelect)
                                true
                            }
                            else -> false
                        }
                    },
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .height(32.dp)
                        .background(DevEcoTheme.hoveredSessionBg)
                        .padding(start = 12.dp, end = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        Modifier.weight(1f)
                            .fillMaxHeight()
                            .pointerHoverIcon(moveCursor, overrideDescendants = true)
                            .pointerInput(Unit) {
                                detectDragGestures { change, dragAmount ->
                                    change.consume()
                                    dragOffset += dragAmount
                                }
                            },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            MyMessageBundle.message("session.find.title"),
                            color = DevEcoTheme.muted,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                    Box(
                        Modifier.size(24.dp).clip(RoundedCornerShape(4.dp)).clickable(onClick = onClose).hoverable { }
                            .semantics { role = Role.Button; contentDescription = MyMessageBundle.message("session.find.close") },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(AllIconsKeys.Actions.Close, MyMessageBundle.message("session.find.close"), Modifier.size(14.dp), tint = DevEcoTheme.muted)
                    }
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(DevEcoTheme.popupBorder))
                Row(
                    Modifier.fillMaxWidth().height(36.dp).padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(AllIconsKeys.Actions.Search, null, Modifier.size(13.dp), tint = DevEcoTheme.muted)
                    Spacer(Modifier.width(6.dp))
                    BasicTextField(
                        value = input,
                        onValueChange = ::changeQuery,
                        singleLine = true,
                        textStyle = TextStyle(color = DevEcoTheme.foreground, fontSize = 13.sp),
                        cursorBrush = SolidColor(DevEcoTheme.accent),
                        modifier = Modifier.weight(1f).focusRequester(focusRequester),
                        decorationBox = { innerTextField ->
                            Box {
                                if (query.isEmpty()) Text(MyMessageBundle.message("session.find.hint"), color = DevEcoTheme.muted, fontSize = 13.sp)
                                innerTextField()
                            }
                        },
                    )
                    if (query.isNotBlank()) {
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (results.isEmpty()) MyMessageBundle.message("session.find.count.empty")
                            else MyMessageBundle.message("session.find.count", (selectedIndex + 1).coerceIn(1, results.size), results.size),
                            color = if (results.isEmpty()) DevEcoTheme.danger else DevEcoTheme.muted,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
                if (query.isNotBlank()) {
                    Box(Modifier.fillMaxWidth().height(1.dp).background(DevEcoTheme.popupBorder))
                    Box(Modifier.heightIn(max = resultMaxHeight)) {
                        if (results.isEmpty()) {
                            Text(
                                MyMessageBundle.message("session.find.empty"),
                                color = DevEcoTheme.muted,
                                fontSize = 12.sp,
                                modifier = Modifier.fillMaxWidth().padding(16.dp),
                            )
                        } else {
                            LazyColumn(state = listState) {
                                itemsIndexed(results, key = { _, result -> result.itemId }) { index, result ->
                                    FindResultRow(
                                        result = result,
                                        selected = index == selectedIndex,
                                        index = index,
                                        count = results.size,
                                        onHover = { onSelectedIndexChange(index) },
                                        onClick = { onSelect(result) },
                                    )
                                }
                            }
                            if (listState.canScrollForward || listState.canScrollBackward) {
                                VerticalScrollbar(
                                    adapter = rememberScrollbarAdapter(listState),
                                    modifier = Modifier.align(Alignment.CenterEnd).padding(end = 2.dp),
                                    style = ScrollbarStyle(
                                        minimalHeight = 16.dp,
                                        thickness = 6.dp,
                                        shape = RoundedCornerShape(3.dp),
                                        hoverDurationMillis = 300,
                                        unhoverColor = JBColor(0x33000000, 0x33FFFFFF).toComposeColor(),
                                        hoverColor = JBColor(0x66000000, 0x66FFFFFF).toComposeColor(),
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Keeps the find panel at the top-center of its parent until the user drags
 * its title bar, then clamps the dragged position to the window so it cannot
 * be lost off-screen or pushed out of bounds when its content grows.
 */
private class SessionFindPopupPositionProvider(private val dragOffset: Offset) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val maxX = (windowSize.width - popupContentSize.width).coerceAtLeast(0)
        val maxY = (windowSize.height - popupContentSize.height).coerceAtLeast(0)
        val baseX = anchorBounds.left + (anchorBounds.width - popupContentSize.width) / 2
        return IntOffset(
            (baseX + dragOffset.x.roundToInt()).coerceIn(0, maxX),
            (anchorBounds.top + dragOffset.y.roundToInt()).coerceIn(0, maxY),
        )
    }
}

@Composable
private fun FindResultRow(
    result: SessionFindResult,
    selected: Boolean,
    index: Int,
    count: Int,
    onHover: () -> Unit,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    LaunchedEffect(hovered) { if (hovered) onHover() }
    val background = when {
        selected -> DevEcoTheme.selectedSessionBg
        hovered -> DevEcoTheme.hoveredSessionBg
        else -> DevEcoTheme.popupBackground
    }
    Row(
        Modifier.fillMaxWidth()
            .background(background)
            .hoverable(interaction)
            .clickable(onClick = onClick)
            .semantics {
                role = Role.Button
                contentDescription = MyMessageBundle.message("session.find.resultAria", index + 1, count) +
                    " ${result.title}，${result.hitCount}"
            }
            .padding(end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(2.dp).height(40.dp).background(if (selected) DevEcoTheme.accent else background))
        Icon(
            if (result.item is ConversationItem.User) AllIconsKeys.General.User else AllIconsKeys.Actions.Search,
            null,
            Modifier.padding(horizontal = 8.dp).size(14.dp),
            tint = DevEcoTheme.muted,
        )
        Column(Modifier.weight(1f).padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(result.title, color = DevEcoTheme.foreground, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            HighlightedText(result.snippet, result.highlightRanges)
        }
        Spacer(Modifier.width(8.dp))
        Text(MessageTimeFormatter.formatCompact(result.timestamp), color = DevEcoTheme.muted, fontSize = 11.sp, maxLines = 1)
    }
}
