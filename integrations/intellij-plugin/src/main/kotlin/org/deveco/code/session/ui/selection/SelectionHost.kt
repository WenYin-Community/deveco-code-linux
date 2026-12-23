// Compose keeps LocalScrollConfig/ScrollConfig internal; reuse the platform wheel math for exact margin/content parity.
@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")

package org.deveco.code.session.ui.selection

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.LocalScrollConfig
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.ScrollConfig
import androidx.compose.foundation.gestures.ScrollableDefaults
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isTertiaryPressed
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.deveco.code.session.model.command.CommandChoice
import org.deveco.code.session.model.conversation.ConversationRow
internal val LocalConversationSelection = staticCompositionLocalOf<ConversationSelectionController?> { null }
internal val LocalHostConversationSelection = staticCompositionLocalOf<HostConversationSelectionController?> { null }
internal val LocalSelectionDragActive = compositionLocalOf { false }
internal val LocalSelectionHighlightColor = compositionLocalOf { Color(0xFFA6D2FF) }
internal interface ConversationSelectionController {
    val dragPending: Boolean
    val dragInProgress: Boolean
    val idleMovedBeyondThreshold: Boolean
    val hasSelection: Boolean
    val selectionActive: Boolean
    fun selectionRanges(blockKey: String): List<IntRange>

    fun registerBlock(
        blockKey: String, coordinates: LayoutCoordinates, textLayout: () -> TextLayoutResult?, viewportKey: String? = null,
        probe: TextGeometryProbe? = null,
    )
    fun unregisterBlock(blockKey: String, coordinates: LayoutCoordinates? = null)
    fun registerScrollPort(
        token: Any, kind: SelectionContainerKind, coordinates: LayoutCoordinates,
        verticalScrollState: ScrollState?, horizontalScrollState: ScrollState?,
        contentInset: () -> ViewportContentInset, wrap: () -> Boolean, selectionViewportKey: String? = null,
    )
    fun unregisterScrollPort(token: Any)
    fun registerOuterListViewport(coordinates: LayoutCoordinates)
    fun unregisterOuterListViewport(coordinates: LayoutCoordinates? = null)
    fun registerWheelRegion(coordinates: LayoutCoordinates)
    fun unregisterWheelRegion(coordinates: LayoutCoordinates? = null)
    fun geometrySnapshot(): GeometrySnapshot
    fun registerExclusion(exclusionKey: Any, coordinates: LayoutCoordinates)
    fun unregisterExclusion(exclusionKey: Any)
    fun notifyLayoutChanging()
    fun updateImageText(blockKey: String, text: String)
    fun updateRenderedText(blockKey: String, rendered: String)
    fun updateBlockMathFailed(blockKey: String, failed: Boolean)
    fun updateInlineMathFailed(content: String, failed: Boolean)
    fun copySelectionSnapshot(): CopyResult
    fun boundsInViewport(coordinates: LayoutCoordinates): SelectionRect?
}
@Composable
internal fun ConversationSelectionRegion(
    sessionKey: Any, listState: LazyListState, autoScrolling: MutableState<Int>,
    modifier: Modifier = Modifier, content: @Composable () -> Unit,
) {
    val viewConfiguration = LocalViewConfiguration.current
    val platformScrollConfig = LocalScrollConfig.current
    val scrollConfig = remember(platformScrollConfig, listState) {
        ListViewportScrollConfig(platformScrollConfig) { listState.layoutInfo.viewportSize }
    }
    val controller = remember(sessionKey, listState) {
        HostConversationSelectionController(sessionKey, listState, autoScrolling, viewConfiguration.touchSlop)
    }
    DisposableEffect(controller) { onDispose { controller.dispose() } }
    CompositionLocalProvider(
        LocalConversationSelection provides controller,
        LocalHostConversationSelection provides controller,
        LocalScrollConfig provides scrollConfig,
    ) {
        Box(
            modifier = modifier
                .conversationWheelRouter(controller)
                // Match LazyColumn's ScrollableArea direction (vertical, reverseLayout = false).
                .scrollable(
                    state = listState,
                    orientation = Orientation.Vertical,
                    reverseDirection = ScrollableDefaults.reverseDirection(LocalLayoutDirection.current, Orientation.Vertical, false),
                ),
            contentAlignment = Alignment.TopCenter,
        ) {
            CompositionLocalProvider(LocalScrollConfig provides platformScrollConfig) {
                content()
            }
        }
    }
}
@Composable
internal fun Modifier.conversationWheelRouter(controller: HostConversationSelectionController): Modifier {
    val holder = remember(controller) { arrayOfNulls<LayoutCoordinates>(1) }
    DisposableEffect(controller) { onDispose { controller.unregisterWheelRegion(holder[0]).also { holder[0] = null } } }
    return this
        .onGloballyPositioned { coordinates ->
            holder[0] = coordinates
            controller.registerWheelRegion(coordinates)
        }
        .pointerInput(controller) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.type != PointerEventType.Scroll || !controller.dragInProgress) continue
                    val change = event.changes.firstOrNull()
                    val point = change?.let { hostPoint(controller, holder[0], it.position) } ?: SelectionPoint(Float.NaN, Float.NaN)
                    controller.onWheelDuringDrag(point, change?.scrollDelta?.y ?: 0f)
                    event.changes.forEach { it.consume() }
                }
            }
        }
}
/** Substitutes the LazyColumn viewport so margin wheel deltas match its native scrollable pixel distance. */
internal class ListViewportScrollConfig(
    private val delegate: ScrollConfig,
    private val listViewportSize: () -> IntSize,
) : ScrollConfig by delegate {
    override fun Density.calculateMouseWheelScroll(event: PointerEvent, bounds: IntSize): Offset {
        val listViewport = listViewportSize()
        val effectiveViewport = if (listViewport.width > 0 && listViewport.height > 0) listViewport else bounds
        return delegateWheelScroll(delegate, this, event, effectiveViewport)
    }
}
private fun delegateWheelScroll(config: ScrollConfig, density: Density, event: PointerEvent, bounds: IntSize): Offset =
    with(config) { density.calculateMouseWheelScroll(event, bounds) }
private fun hostPoint(controller: HostConversationSelectionController, region: LayoutCoordinates?, position: Offset): SelectionPoint? {
    if (region == null || !region.isAttached) return null
    val bounds = controller.boundsInViewport(region) ?: return null
    return SelectionPoint(position.x + bounds.left, position.y + bounds.top)
}
@Composable
internal fun ConversationSelectionHost(
    sessionKey: Any, listState: LazyListState, rows: List<ConversationRow>,
    expandedTools: Map<String, Boolean>, expandedThoughts: Map<String, Boolean>,
    defaultExpandedProcesses: Set<String>, detailsExpanded: Map<String, Boolean>,
    commands: List<CommandChoice>, subtaskCommandNames: Set<String>,
    cardInputs: SelectionCardInputs = SelectionCardInputs(), autoScrolling: MutableState<Int>,
    onSelectionActiveChanged: (Boolean) -> Unit, content: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val currentDensity by rememberUpdatedState(density)
    val viewConfiguration = LocalViewConfiguration.current
    val focusRequester = remember { FocusRequester() }
    val coroutineScope = rememberCoroutineScope()
    var viewportFocused by remember { mutableStateOf(false) }
    val providedController = LocalHostConversationSelection.current
    val ownsController = providedController == null
    val controller = remember(providedController, sessionKey, listState) {
        providedController ?: HostConversationSelectionController(sessionKey, listState, autoScrolling, viewConfiguration.touchSlop)
    }
    val documentCache = remember(sessionKey) { SelectionDocumentCache() }
    val expandedToolsSnapshot = expandedTools.toMap()
    val expandedThoughtsSnapshot = expandedThoughts.toMap()
    val detailsSnapshot = detailsExpanded.toMap()
    val options = remember(
        controller, expandedToolsSnapshot, expandedThoughtsSnapshot, defaultExpandedProcesses,
        detailsSnapshot, commands, subtaskCommandNames,
    ) {
        SelectionBuildOptions(
            detailsExpanded = detailsSnapshot, expandedTools = expandedToolsSnapshot,
            expandedThoughts = expandedThoughtsSnapshot, defaultExpandedProcesses = defaultExpandedProcesses,
            commands = commands, imageText = { blockKey, _ -> controller.imageTexts[blockKey].orEmpty() },
            blockMathFailed = { blockKey, _ -> controller.blockMathFailed[blockKey] == true },
            inlineMathFailed = { content -> controller.inlineMathFailed[content] == true },
            subtaskCommandNames = subtaskCommandNames,
        )
    }
    // Tracks in-place Thought.text/ToolItem.native reads during the build so streaming
    // mutates the document without a rows rebuild.
    val document by remember(
        documentCache, rows, expandedToolsSnapshot, expandedThoughtsSnapshot,
        defaultExpandedProcesses, detailsSnapshot, commands, subtaskCommandNames, cardInputs,
    ) {
        derivedStateOf {
            buildSelectionDocument(
                rows = rows,
                options = options.copy(
                    cardInputs = cardInputs,
                    renderedText = { blockKey -> controller.renderedTexts[blockKey] },
                ),
                cache = documentCache,
            )
        }
    }

    LaunchedEffect(controller, document) {
        controller.updateDocument(document)
    }
    LaunchedEffect(controller) {
        snapshotFlow { controller.selectionActive }.collect { onSelectionActiveChanged(it) }
    }
    LaunchedEffect(controller, density) { if (controller.dragInProgress || controller.dragPending) controller.notifyLayoutChanging() }
    LaunchedEffect(
        controller, expandedToolsSnapshot, expandedThoughtsSnapshot,
        defaultExpandedProcesses, detailsSnapshot, cardInputs.turnChangesExpanded,
    ) {
        if (controller.dragInProgress || controller.dragPending) controller.notifyLayoutChanging()
    }
    DisposableEffect(controller, ownsController) { onDispose { if (ownsController) controller.dispose() } }
    val windowInfo = LocalWindowInfo.current
    LaunchedEffect(controller, windowInfo) {
        snapshotFlow { windowInfo.isWindowFocused }.collect { if (!it) controller.onWindowFocusLost() }
    }
    LaunchedEffect(controller) {
        snapshotFlow { controller.dragInProgress }.collectLatest { dragging ->
            if (!dragging) return@collectLatest
            while (true) controller.onAutoScrollFrame(withFrameNanos { it }, currentDensity)
        }
    }
    val highlightColor = LocalSelectionHighlightColor.current
    val dragActive = controller.dragInProgress
    CompositionLocalProvider(
        LocalConversationSelection provides controller, LocalSelectionDragActive provides dragActive,
        LocalSelectionHighlightColor provides highlightColor,
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .onGloballyPositioned { coordinates -> controller.onHostCoordinates(coordinates) }
                .onSizeChanged { size -> controller.onHostSizeChanged(size.width, size.height) }
                .focusRequester(focusRequester)
                .onFocusChanged { state -> viewportFocused = state.isFocused }
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    if (!viewportFocused || event.key != Key.C) return@onPreviewKeyEvent false
                    if (!event.isCtrlPressed && !event.isMetaPressed) return@onPreviewKeyEvent false
                    controller.copySelectionSnapshot() != CopyResult.IgnoredEmpty
                }
                .focusable()
                .then(
                    if (dragActive) Modifier.pointerHoverIcon(PointerIcon.Text, overrideDescendants = true) else Modifier,
                )
                .pointerInput(controller) {
                    try {
                        awaitPointerEventScope {
                            var activePointerId: PointerId? = null
                            var requestedDragFocus = false
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                when (event.type) {
                                    PointerEventType.Press -> {
                                        val secondary = event.buttons.isSecondaryPressed || event.buttons.isTertiaryPressed
                                        if (controller.dragInProgress && secondary) {
                                            event.changes.forEach { change -> change.consume() }
                                            continue
                                        }
                                        if (!event.buttons.isPrimaryPressed) continue
                                        if (activePointerId != null) {
                                            if (controller.dragInProgress) event.changes.forEach { it.consume() }
                                            continue
                                        }
                                        val change = event.changes.firstOrNull { it.pressed } ?: continue
                                        activePointerId = change.id
                                        requestedDragFocus = false
                                        val point = SelectionPoint(change.position.x, change.position.y)
                                        val press = controller.classifyPressAt(point)
                                        controller.onPointerDown(
                                            point, press.anchor, press.kind != SelectionPressKind.OUTSIDE,
                                            press.kind == SelectionPressKind.NEUTRAL,
                                        )
                                        if (press.anchor != null) runCatching { focusRequester.requestFocus() }
                                    }

                                    PointerEventType.Move -> {
                                        val pointerId = activePointerId
                                        val change = (if (pointerId != null) {
                                            event.changes.firstOrNull { it.id == pointerId }
                                                ?: event.changes.firstOrNull { it.pressed }
                                        } else if (controller.dragInProgress) {
                                            event.changes.firstOrNull { it.pressed } ?: event.changes.firstOrNull()
                                        } else {
                                            null
                                        }) ?: continue
                                        controller.onPointerMove(SelectionPoint(change.position.x, change.position.y))
                                        if (controller.dragInProgress) event.changes.forEach { it.consume() }
                                        if (controller.dragInProgress && !requestedDragFocus) {
                                            requestedDragFocus = true
                                            runCatching { focusRequester.requestFocus() }
                                        }
                                    }

                                    PointerEventType.Release -> {
                                        val pointerId = activePointerId ?: continue
                                        val change = event.changes.firstOrNull { it.id == pointerId }
                                            ?: event.changes.firstOrNull()
                                            ?: continue
                                        val point = SelectionPoint(change.position.x, change.position.y)
                                        val wasDragging = controller.dragInProgress
                                        val cancelIdleRowClick = controller.idleMovedBeyondThreshold
                                        controller.onPointerUp(point)
                                        if (wasDragging || cancelIdleRowClick) event.changes.forEach { it.consume() }
                                        if (wasDragging) {
                                            coroutineScope.launch { runCatching { focusRequester.requestFocus() } }
                                        }
                                        activePointerId = null
                                        requestedDragFocus = false
                                    }

                                    PointerEventType.Scroll -> if (controller.dragInProgress && event.changes.none { it.isConsumed }) {
                                        event.changes.firstOrNull()?.let { change ->
                                            val point = SelectionPoint(change.position.x, change.position.y)
                                            if (controller.onWheelDuringDrag(point, change.scrollDelta.y)) event.changes.forEach { it.consume() }
                                        }
                                    }

                                    else -> Unit
                                }
                            }
                        }
                    } finally {
                        if (controller.dragInProgress || controller.dragPending) controller.onPointerCancel()
                    }
                },
        ) {
            content()
        }
    }
}
@Composable
internal fun Modifier.selectionTextBlock(
    blockKey: String?, layout: State<TextLayoutResult?>, viewportKey: String? = null,
): Modifier {
    if (blockKey == null) return this
    val controller = LocalConversationSelection.current ?: return this
    val highlightColor = LocalSelectionHighlightColor.current
    val rangesState = remember(controller, blockKey) { derivedStateOf { controller.selectionRanges(blockKey) } }
    return this
        .blockRegistration(controller, blockKey, { layout.value }, viewportKey)
        .drawBehind {
            val ranges = rangesState.value
            if (ranges.isEmpty()) return@drawBehind
            val textLayout = layout.value ?: return@drawBehind
            val barWidth = 4.dp.toPx()
            val highlight = blockHighlight(controller.geometrySnapshot(), blockKey, ranges, textLayout.layoutInput.text.length, barWidth) ?: return@drawBehind
            if (highlight.spans.isEmpty()) return@drawBehind
            clipRect(highlight.clip.left, highlight.clip.top, highlight.clip.right, highlight.clip.bottom) {
                highlight.spans.forEach { span ->
                    drawHighlightSpan(textLayout, span.start, span.end, span.emptyLine, highlightColor, barWidth)
                }
            }
        }
}
@Composable
private fun Modifier.blockRegistration(
    controller: ConversationSelectionController, blockKey: String, textLayout: () -> TextLayoutResult?,
    viewportKey: String? = null,
): Modifier {
    val holder = remember { arrayOfNulls<LayoutCoordinates>(1) }
    DisposableEffect(controller, blockKey) {
        onDispose {
            controller.unregisterBlock(blockKey, holder[0])
            holder[0] = null
        }
    }
    return onGloballyPositioned { coordinates ->
        holder[0] = coordinates
        controller.registerBlock(blockKey, coordinates, textLayout, viewportKey)
    }
}
@Composable
internal fun Modifier.selectionIdentityBlock(
    blockKey: String?, layout: State<TextLayoutResult?>, text: String, viewportKey: String? = null,
): Modifier {
    if (blockKey == null || text.isBlank()) return this
    return selectionTextBlock(blockKey, layout, viewportKey = viewportKey)
}
@Composable
internal fun Modifier.selectionMiddleEllipsisBlock(
    blockKey: String?, layout: State<TextLayoutResult?>, rendered: String, full: String,
): Modifier {
    if (blockKey == null || full.isBlank()) return this
    val controller = LocalConversationSelection.current ?: return this
    LaunchedEffect(controller, blockKey, rendered) { controller.updateRenderedText(blockKey, rendered) }
    return selectionTextBlock(blockKey, layout)
}
@Composable
internal fun Modifier.selectionAtomBlock(blockKey: String?): Modifier {
    if (blockKey == null) return this
    val controller = LocalConversationSelection.current ?: return this
    val highlightColor = LocalSelectionHighlightColor.current
    val selectedState = remember(controller, blockKey) { derivedStateOf { controller.selectionRanges(blockKey).isNotEmpty() } }
    return this
        .blockRegistration(controller, blockKey, { null })
        .drawBehind {
            if (!selectedState.value) return@drawBehind
            val radius = 6.dp.toPx()
            drawRoundRect(highlightColor, Offset.Zero, size, CornerRadius(radius, radius))
        }
}
@Composable
internal fun Modifier.selectionScrollPort(
    kind: SelectionContainerKind,
    scrollState: ScrollState,
    horizontalScrollState: ScrollState? = null,
    contentInset: ViewportContentInset = ViewportContentInset.Zero,
    wrap: Boolean = true,
): Modifier = selectionViewport(null, scrollState, horizontalScrollState, kind, { contentInset }, { wrap })
@Composable
internal fun Modifier.selectionViewport(
    viewportKey: String?, scrollState: ScrollState, horizontalScrollState: ScrollState?, kind: SelectionContainerKind,
    contentInset: () -> ViewportContentInset, wrap: () -> Boolean,
): Modifier {
    val controller = LocalConversationSelection.current ?: return this
    val token = remember(controller, kind, viewportKey, scrollState, horizontalScrollState) { Any() }
    val insetState = rememberUpdatedState(contentInset)
    val wrapState = rememberUpdatedState(wrap)
    val holder = remember(controller) { arrayOfNulls<LayoutCoordinates>(1) }
    val register = { coordinates: LayoutCoordinates ->
        controller.registerScrollPort(
            token, kind, coordinates, scrollState, horizontalScrollState,
            { insetState.value() }, { wrapState.value() }, viewportKey,
        )
    }
    DisposableEffect(controller, token) {
        holder[0]?.let(register)
        onDispose { controller.unregisterScrollPort(token) }
    }
    return this.onGloballyPositioned { coordinates ->
        holder[0] = coordinates
        register(coordinates)
    }
}
@Composable
internal fun Modifier.selectionOuterListViewport(): Modifier {
    val controller = LocalConversationSelection.current ?: return this
    val holder = remember(controller) { arrayOfNulls<LayoutCoordinates>(1) }
    DisposableEffect(controller) {
        onDispose {
            controller.unregisterOuterListViewport(holder[0])
            holder[0] = null
        }
    }
    return this.onGloballyPositioned { coordinates ->
        holder[0] = coordinates
        controller.registerOuterListViewport(coordinates)
    }
}
@Composable
internal fun Modifier.selectionExclusion(): Modifier {
    val controller = LocalConversationSelection.current ?: return this
    val exclusionKey = remember { Any() }
    DisposableEffect(controller, exclusionKey) {
        onDispose { controller.unregisterExclusion(exclusionKey) }
    }
    return this.onGloballyPositioned { coordinates -> controller.registerExclusion(exclusionKey, coordinates) }
}
