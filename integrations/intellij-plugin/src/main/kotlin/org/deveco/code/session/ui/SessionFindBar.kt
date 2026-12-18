package org.deveco.code.session.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.deveco.code.DevEcoTheme
import org.deveco.code.MyMessageBundle
import org.deveco.code.util.clickable
import org.deveco.code.util.handCursor
import org.deveco.code.util.hoverable
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.component.Tooltip
import org.jetbrains.jewel.ui.icon.IconKey
import org.jetbrains.jewel.ui.icons.AllIconsKeys
import org.jetbrains.jewel.bridge.toComposeColor

/** Height of the bar; matches the header row so it never grows the header. */
private val FIND_BAR_HEIGHT = 28.dp
private val FIND_BAR_WIDTH = 260.dp
private val FIND_BAR_RADIUS = 8.dp

/**
 * The in-conversation find bar: one non-modal row pinned in the conversation
 * header, left of the panel entry buttons. It never moves and never covers the
 * transcript — the hits are highlighted in place instead of listed.
 *
 * Left to right: magnifier, the input (placeholder "搜索对话内容"), the n/N
 * counter, then exactly three buttons — previous hit, next hit, close.
 */
@Composable
internal fun SessionFindBar(
    query: String,
    hasMatches: Boolean,
    activeIndex: Int,
    matchCount: Int,
    focusTick: Int,
    onQueryChange: (String) -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val focusRequester = remember { FocusRequester() }
    var input by remember { mutableStateOf(TextFieldValue(query, TextRange(query.length))) }
    LaunchedEffect(focusTick) {
        focusRequester.requestFocus()
        // Reopening with a previous query selects all of it, so typing replaces it.
        input = input.copy(text = query, selection = TextRange(0, query.length))
    }
    // Keep the field in sync when the query is cleared from outside (close, restore).
    LaunchedEffect(query) {
        if (query != input.text) input = TextFieldValue(query, TextRange(query.length))
    }
    val shape = RoundedCornerShape(FIND_BAR_RADIUS)
    Row(
        modifier
            .width(FIND_BAR_WIDTH)
            .height(FIND_BAR_HEIGHT)
            .clip(shape)
            .background(DevEcoTheme.searchInputBackground)
            .border(1.dp, DevEcoTheme.searchHeaderBorder.toComposeColor(), shape)
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (event.key) {
                    Key.Escape -> {
                        onClose()
                        true
                    }

                    Key.Enter, Key.NumPadEnter -> {
                        if (event.isShiftPressed) onPrevious() else onNext()
                        true
                    }

                    Key.DirectionUp -> {
                        onPrevious()
                        true
                    }

                    Key.DirectionDown -> {
                        onNext()
                        true
                    }

                    else -> false
                }
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            key = AllIconsKeys.Actions.Search,
            contentDescription = null,
            modifier = Modifier.padding(start = 8.dp).size(13.dp),
            tint = DevEcoTheme.muted,
        )
        Spacer(Modifier.width(6.dp))
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (input.text.isEmpty()) {
                Text(
                    MyMessageBundle.message("session.find.hint"),
                    color = DevEcoTheme.muted,
                    fontSize = 13.sp,
                    maxLines = 1,
                )
            }
            BasicTextField(
                value = input,
                onValueChange = { value ->
                    input = value
                    onQueryChange(value.text.take(200))
                },
                singleLine = true,
                textStyle = TextStyle(color = DevEcoTheme.foreground, fontSize = 13.sp),
                cursorBrush = SolidColor(DevEcoTheme.accent),
                modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
            )
        }
        // An empty query has nothing to count, so the counter is not rendered at all.
        if (query.isNotBlank()) {
            FindBarCount(activeIndex = activeIndex, matchCount = matchCount)
            Spacer(Modifier.width(4.dp))
        }
        FindBarButton(
            icon = AllIconsKeys.General.ChevronUp,
            description = MyMessageBundle.message("session.find.previous"),
            enabled = hasMatches,
            onClick = onPrevious,
        )
        FindBarButton(
            icon = AllIconsKeys.General.ChevronDown,
            description = MyMessageBundle.message("session.find.next"),
            enabled = hasMatches,
            onClick = onNext,
        )
        FindBarButton(
            icon = AllIconsKeys.Actions.Close,
            description = MyMessageBundle.message("session.find.close"),
            enabled = true,
            onClick = onClose,
        )
        Spacer(Modifier.width(4.dp))
    }
}

/** The n/N counter: the current occurrence out of every hit, announced politely when it changes. */
@Composable
private fun FindBarCount(activeIndex: Int, matchCount: Int) {
    val label = if (matchCount == 0) {
        MyMessageBundle.message("session.find.count.empty")
    } else {
        MyMessageBundle.message("session.find.count", activeIndex + 1, matchCount)
    }
    Text(
        text = label,
        color = DevEcoTheme.muted,
        fontSize = 12.sp,
        maxLines = 1,
        modifier = Modifier.semantics {
            liveRegion = LiveRegionMode.Polite
            contentDescription = if (matchCount == 0) {
                MyMessageBundle.message("session.find.empty")
            } else {
                MyMessageBundle.message("session.find.resultAria", activeIndex + 1, matchCount)
            }
        },
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FindBarButton(
    icon: IconKey,
    description: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    var hovered by remember { mutableStateOf(false) }
    val tint = when {
        !enabled -> DevEcoTheme.muted.copy(alpha = 0.4f)
        hovered -> DevEcoTheme.foreground
        else -> DevEcoTheme.muted
    }
    Tooltip(tooltip = { Text(description, fontSize = 12.sp) }) {
        Box(
            Modifier
                .size(24.dp)
                .clip(RoundedCornerShape(4.dp))
                .then(
                    if (hovered && enabled) {
                        Modifier.background(DevEcoTheme.hoveredSessionBg)
                    } else {
                        Modifier
                    },
                )
                .hoverable { hovered = it }
                .handCursor(enabled)
                .clickable(enabled = enabled, onClick = onClick)
                .semantics {
                    role = Role.Button
                    contentDescription = description
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                key = icon,
                contentDescription = description,
                modifier = Modifier.size(13.dp),
                tint = tint,
            )
        }
    }
}
