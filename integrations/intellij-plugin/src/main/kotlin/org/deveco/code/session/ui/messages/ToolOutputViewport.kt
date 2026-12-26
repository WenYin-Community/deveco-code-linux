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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import com.intellij.openapi.diagnostic.Logger
import java.util.concurrent.atomic.AtomicLong
import org.deveco.code.session.ui.SessionVerticalScrollbar
import org.deveco.code.session.ui.selection.LocalConversationSelection
import org.deveco.code.session.ui.selection.SelectionContainerKind
import org.deveco.code.session.ui.selection.ToolOutputWheelAction
import org.deveco.code.session.ui.selection.ToolOutputWheelPolicy
import org.deveco.code.session.ui.selection.ViewportContentInset
import org.deveco.code.session.ui.selection.selectionViewport

internal val ToolOutputMaxHeight = 200.dp

private val log = Logger.getInstance("org.deveco.code.session.ui.messages.ToolOutputViewport")
private const val WHEEL_GESTURE_IDLE_MS = 50L
private val nextWheelGestureId = AtomicLong()

private class ToolOutputScrollOwnership(
    private val scrollState: ScrollState,
    private val debugId: String,
) : NestedScrollConnection {
    private val policy = ToolOutputWheelPolicy(idleMs = WHEEL_GESTURE_IDLE_MS)
    private var lastWheelEventAt: Long? = null
    private var lastWheelDirection = 0
    private var gestureId = -1L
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
        val action = policy.decide(deltaY, canScroll, scrollState.isScrollInProgress, now)
        if (newGesture) {
            gestureId = nextWheelGestureId.incrementAndGet()
            loggedAction = null
        }
        lastWheelEventAt = now
        lastWheelDirection = direction
        val actionName = when (action) {
            ToolOutputWheelAction.HANDOFF -> "handoff"
            ToolOutputWheelAction.INNER_SCROLL -> "inner-scroll"
            ToolOutputWheelAction.EDGE_BLOCK -> "edge-block"
        }
        val consume = action == ToolOutputWheelAction.EDGE_BLOCK
        if (actionName != loggedAction) {
            loggedAction = actionName
            if (log.isDebugEnabled) {
                log.debug(
                    "tool-output wheel id=$debugId gesture=$gestureId action=$actionName " +
                        "gapMs=${gapMs ?: -1} thresholdMs=$WHEEL_GESTURE_IDLE_MS " +
                        "direction=$direction directionChanged=$directionChanged " +
                        "offset=${scrollState.value} max=${scrollState.maxValue} " +
                        "canScroll=$canScroll scrolling=${scrollState.isScrollInProgress} " +
                        "ownsInner=${policy.ownsGesture}",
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
        if (policy.ownsGesture) available else Offset.Zero

    override suspend fun onPostFling(
        consumed: Velocity,
        available: Velocity,
    ): Velocity =
        if (policy.ownsGesture) available else Velocity.Zero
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
    viewportKey: String? = null,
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
    // Follow-tail must not yank the content under an active selection; it resumes on clear.
    val selectionActive = LocalConversationSelection.current?.selectionActive == true
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val contentInset = with(density) {
        val scrollbarAllowance = if (canScroll) 8.dp.toPx() else 0f
        ViewportContentInset(
            left = contentPadding.calculateLeftPadding(layoutDirection).toPx(),
            top = contentPadding.calculateTopPadding().toPx(),
            right = contentPadding.calculateRightPadding(layoutDirection).toPx() + scrollbarAllowance,
            bottom = contentPadding.calculateBottomPadding().toPx(),
        )
    }

    LaunchedEffect(autoScrollToEnd, scrollState.maxValue, selectionActive) {
        if (autoScrollToEnd && !selectionActive && scrollState.maxValue > 0) {
            scrollState.scrollTo(scrollState.maxValue)
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(max = maxHeight)
            .selectionViewport(viewportKey, scrollState, null, SelectionContainerKind.TOOL_OUTPUT, { contentInset }, { true }),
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
