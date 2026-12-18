package org.deveco.code.session.ui.messages

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import com.intellij.openapi.diagnostic.Logger
import java.util.concurrent.atomic.AtomicLong
import org.deveco.code.session.ui.SessionVerticalScrollbar

internal val ToolOutputMaxHeight = 200.dp

private val log = Logger.getInstance("org.deveco.code.session.ui.messages.ToolOutputViewport")
private const val WHEEL_GESTURE_IDLE_MS = 50L
private val nextWheelGestureId = AtomicLong()

private class ToolOutputScrollOwnership(
    private val scrollState: ScrollState,
    private val debugId: String,
) : NestedScrollConnection {
    private var lastWheelEventAt: Long? = null
    private var lastWheelDirection = 0
    private var gestureId = -1L
    private var innerOwnsGesture = false
    private var loggedAction: String? = null

    fun shouldConsumeWheel(event: PointerEvent): Boolean {
        val change = event.changes.firstOrNull() ?: return false
        val deltaY = change.scrollDelta.y
        if (deltaY == 0f) return false

        val now = change.uptimeMillis
        val gapMs = lastWheelEventAt?.let { now - it }
        val direction = if (deltaY < 0f) -1 else 1
        val directionChanged = lastWheelDirection != 0 && direction != lastWheelDirection
        val newGesture = gapMs == null || gapMs > WHEEL_GESTURE_IDLE_MS
        val canScroll = canScrollInDirection(scrollState, deltaY)

        if (newGesture) {
            gestureId = nextWheelGestureId.incrementAndGet()
            innerOwnsGesture = canScroll || scrollState.isScrollInProgress
            loggedAction = null
        } else if (canScroll) {
            innerOwnsGesture = true
        }
        lastWheelEventAt = now
        lastWheelDirection = direction

        val consume = innerOwnsGesture && !canScroll
        val action =
            when {
                !innerOwnsGesture -> "handoff"
                consume -> "edge-block"
                else -> "inner-scroll"
            }
        if (action != loggedAction) {
            loggedAction = action
            if (log.isDebugEnabled) {
                log.debug(
                    "tool-output wheel id=$debugId gesture=$gestureId action=$action " +
                        "gapMs=${gapMs ?: -1} thresholdMs=$WHEEL_GESTURE_IDLE_MS " +
                        "direction=$direction directionChanged=$directionChanged " +
                        "offset=${scrollState.value} max=${scrollState.maxValue} " +
                        "canScroll=$canScroll scrolling=${scrollState.isScrollInProgress} " +
                        "ownsInner=$innerOwnsGesture",
                )
            }
        }
        return consume
    }

    override fun onPostScroll(
        consumed: Offset,
        available: Offset,
        source: NestedScrollSource,
    ): Offset =
        if (innerOwnsGesture) available else Offset.Zero

    override suspend fun onPostFling(
        consumed: Velocity,
        available: Velocity,
    ): Velocity =
        if (innerOwnsGesture) available else Velocity.Zero
}

private fun canScrollInDirection(scrollState: ScrollState, deltaY: Float): Boolean =
    if (deltaY > 0f) {
        scrollState.value < scrollState.maxValue
    } else {
        scrollState.value > 0
    }

private fun Modifier.containToolOutputScroll(ownership: ToolOutputScrollOwnership): Modifier =
    nestedScroll(ownership).pointerInput(ownership) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.type == PointerEventType.Scroll && ownership.shouldConsumeWheel(event)) {
                    event.changes.forEach { it.consume() }
                }
            }
        }
    }

@Composable
internal fun ToolOutputViewport(
    modifier: Modifier = Modifier,
    maxHeight: Dp = ToolOutputMaxHeight,
    autoScrollToEnd: Boolean = false,
    contentPadding: PaddingValues = PaddingValues(),
    content: @Composable ColumnScope.() -> Unit,
) {
    val scrollState = rememberScrollState()
    val canScroll = scrollState.maxValue > 0
    val ownership = remember(scrollState) {
        ToolOutputScrollOwnership(
            scrollState = scrollState,
            debugId = "tool-output-${System.identityHashCode(scrollState)}",
        )
    }

    LaunchedEffect(autoScrollToEnd, scrollState.maxValue) {
        if (autoScrollToEnd && scrollState.maxValue > 0) {
            scrollState.scrollTo(scrollState.maxValue)
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(max = maxHeight),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .containToolOutputScroll(ownership)
                .verticalScroll(scrollState)
                .padding(contentPadding)
                .padding(end = if (canScroll) 8.dp else 0.dp),
            content = content,
        )
        if (canScroll) {
            SessionVerticalScrollbar(
                adapter = rememberScrollbarAdapter(scrollState),
                canScroll = { scrollState.maxValue > 0 },
                isScrolling = { scrollState.isScrollInProgress },
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .fillMaxHeight()
                    .padding(end = 2.dp),
            )
        }
    }
}
