package org.deveco.code.session.ui.selection

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import kotlin.math.min

internal class HostConversationSelectionController(
    private val listState: LazyListState,
    private val autoScrolling: MutableState<Int>,
    dragThresholdPx: Float,
    private val dispatchOuterWheelScroll: (Float) -> Float = { delta -> listState.dispatchRawDelta(delta) },
    private val clipboard: PlainTextClipboard = IntelliJPlainTextClipboard(),
) : AutoScrollHost,
    SelectionPipelineAccess {
    private val state = SelectionSessionState(dragThresholdPx = dragThresholdPx)
    private val version = mutableIntStateOf(0)
    private val registrations = SelectionRegistrations()
    private val codeTextMemo = CodeTextMemo()
    private val intervalResolver = SelectionIntervalResolver { block -> codeTextMemo.index(block.key, block.text) }
    private val pipeline = SelectionPipeline(this, intervalResolver, ::snapshotHitTest)
    private val dragFocus = pipeline::resolveDragFocus
    private val autoScrollCoordinator = DragAutoScrollCoordinator(this)
    private val geometryCache = GeometrySnapshotCache()
    private var geometryRevision = 0L
    private var hostCoordinates: LayoutCoordinates? = null
    private var hostBounds = SelectionRect(0f, 0f, 0f, 0f)
    private var lastPointer: SelectionPoint? = null
    private var resetIntervalOnDragMove = false
    private var wheelRemapFrames = 0
    val imageTexts = mutableStateMapOf<String, String>()
    val blockMathFailed = mutableStateMapOf<String, Boolean>()
    val inlineMathFailed = mutableStateMapOf<String, Boolean>()
    val renderedTexts = mutableStateMapOf<String, String>()
    private val geometrySource = object : GeometrySource {
        override val hostViewport: SelectionRect get() = hostBounds
        override val outerList: OuterListGeometryInput?
            get() {
                val coordinates = registrations.outerList()?.takeIf { it.isAttached } ?: return null
                return OuterListGeometryInput(
                    coordinates = coordinates,
                    offsetPx = listState.firstVisibleItemScrollOffset.toFloat(),
                    viewportSizePx = coordinates.size.height.toFloat(),
                    canScrollUp = listState.canScrollBackward,
                    canScrollDown = listState.canScrollForward,
                )
            }
        override val wheelRegion: SelectionRect?
            get() = registrations.wheelRegion()?.takeIf { it.isAttached }?.let { boundsInViewport(it) }
        override fun blocks(): List<BlockGeometryInput> =
            registrations.blockEntries().mapNotNull { (key, registration) ->
                val block = state.document.block(key) ?: return@mapNotNull null
                val layout = registration.textLayout()
                val probe = registration.probe ?: layout?.let(::LayoutTextGeometryProbe)
                val lineHeight = layout?.takeIf { it.lineCount > 0 }?.let { it.getLineBottom(0) - it.getLineTop(0) }
                    ?.takeIf { it > 0f } ?: DEFAULT_LINE_HEIGHT_PX
                BlockGeometryInput(
                    block = block,
                    coordinates = registration.coordinates,
                    probe = probe,
                    layout = layout,
                    lineHeightPx = lineHeight,
                    viewportKey = registration.viewportKey,
                )
            }
        override fun containers(): List<ContainerGeometryInput> =
            registrations.scrollPorts().map { port ->
                ContainerGeometryInput(
                    key = port.key,
                    kind = port.kind,
                    selectionViewportKey = port.selectionViewportKey,
                    coordinates = port.coordinates,
                    verticalScrollState = port.verticalScrollState,
                    horizontalScrollState = port.horizontalScrollState,
                    contentInset = port.contentInset(),
                    wrap = port.wrap(),
                    registrationOrder = port.registrationOrder,
                )
            }
        override fun occlusionRects(): List<SelectionRect> = registrations.exclusionRects(hostBounds)
        override fun boundsInHost(coordinates: LayoutCoordinates): SelectionRect? = boundsInViewport(coordinates)
        override fun textIndex(block: SelectionBlock): CodeTextIndex = this@HostConversationSelectionController.index(block)
    }

    val dragPending: Boolean get() = state.dragPending
    val dragInProgress: Boolean get() = version.intValue.let { state.dragInProgress }
    val idleMovedBeyondThreshold: Boolean get() = state.idleMovedBeyondThreshold
    val hasSelection: Boolean get() = version.intValue.let { state.hasSelection }
    val selectionActive: Boolean get() = version.intValue.let { state.selectionActive }

    fun onHostCoordinates(coordinates: LayoutCoordinates) {
        hostCoordinates = coordinates
        hostBounds = SelectionRect(0f, 0f, coordinates.size.width.toFloat(), coordinates.size.height.toFloat())
    }
    fun onHostSizeChanged(width: Int, height: Int) {
        val changed = (hostBounds.width != 0f || hostBounds.height != 0f) &&
            (hostBounds.width != width.toFloat() || hostBounds.height != height.toFloat())
        hostBounds = SelectionRect(0f, 0f, width.toFloat(), height.toFloat())
        if (changed && (state.dragInProgress || state.dragPending)) notifyLayoutChanging()
    }
    fun updateDocument(document: SelectionDocument) {
        state.updateDocument(document)
        geometryRevision += 1
        val liveBlockKeys = registrations.blockEntries().mapTo(HashSet()) { it.first }
        codeTextMemo.retain { key -> key in liveBlockKeys && document.block(key) != null }
        intervalResolver.retain { key -> document.block(key) != null }
        renderedTexts.keys.retainAll { document.block(it) != null }
        refreshContributions(false)
        touch()
    }
    fun dispose() {
        stopAutoScroll()
        pipeline.clear()
        codeTextMemo.clear()
        registrations.clear()
        renderedTexts.clear()
        geometryCache.clear()
    }
    override fun geometrySnapshot(): GeometrySnapshot =
        geometryCache.snapshot(geometrySource, state.document, geometryRevision, hostCoordinates)
    fun candidateAnchorAt(point: SelectionPoint): SelectionEndpoint? {
        val snapshot = geometrySnapshot()
        return snapshotHitTest(snapshot).candidateAnchor(state.document, snapshot.visibleBlocks, point, snapshot.hostViewport)
    }
    fun classifyPressAt(point: SelectionPoint): SelectionPress {
        val snapshot = geometrySnapshot()
        return snapshotHitTest(snapshot).classifyPress(state.document, snapshot.visibleBlocks, snapshot.occlusionRects, point, snapshot.hostViewport)
    }
    fun neutralAnchorAt(point: SelectionPoint): SelectionEndpoint? {
        val snapshot = geometrySnapshot()
        return snapshotHitTest(snapshot).nearestAnchor(state.document, snapshot.visibleBlocks, point, snapshot.hostViewport)
    }
    fun onPointerDown(
        point: SelectionPoint,
        anchor: SelectionEndpoint?,
        inViewport: Boolean,
        neutral: Boolean = false,
    ): Boolean {
        lastPointer = point
        resetIntervalOnDragMove = true
        return state.pointerDown(point, anchor, inViewport, neutral).also { touch() }
    }
    fun onPointerMove(point: SelectionPoint): DragMove {
        lastPointer = point
        return state.pointerMove(point, ::dragFocusAt, { candidateAnchorAt(it) != null }, ::neutralAnchorAt)
            .also(::afterMove)
    }
    fun onPointerUp(point: SelectionPoint): DragUp {
        lastPointer = point
        val up = state.pointerUp(point, ::dragFocusAt)
        if (up is DragUp.Click && up.clearSelection) pipeline.clear()
        return up.also(::finishDrag)
    }
    fun onPointerCancel(): DragUp = state.cancelDrag().also(::finishDrag)
    fun onWindowFocusLost() {
        if (state.dragInProgress || state.dragPending) onPointerCancel()
    }
    fun onWheelDuringDrag(point: SelectionPoint, deltaY: Float): Boolean {
        if (!state.dragInProgress) return false
        autoScrollCoordinator.onWheel(System.nanoTime() / 1_000_000L)
        wheelRemapFrames = 2
        // Consume and route explicitly instead of falling through to the press hit chain.
        when (val resolution = pipeline.resolveWheel(point, deltaY)) {
            is DragWheelResolution.Inner ->
                registrations.scrollPortByKey(resolution.viewportKey)?.verticalScrollState?.dispatchRawDelta(resolution.deltaPx)
            is DragWheelResolution.Outer -> if (resolution.deltaPx != 0f) dispatchOuterWheelScroll(resolution.deltaPx)
        }
        return true
    }
    suspend fun onAutoScrollFrame(frameTimeNanos: Long, density: Density) {
        val pointer = lastPointer?.takeIf { state.dragInProgress }
        if (pointer == null) wheelRemapFrames = 0
        if (pointer != null && wheelRemapFrames > 0) {
            wheelRemapFrames -= 1
            if (wheelRemapFrames == 0) afterMove(state.pointerMove(pointer, dragFocus))
        }
        val at = pointer ?: SelectionPoint(0f, 0f)
        autoScrollCoordinator.onFrame(frameTimeNanos, at, density.density, pointer != null)
    }
    override suspend fun scrollInnerBy(viewportKey: String, deltaPx: Float): Float =
        registrations.scrollPortByKey(viewportKey)?.verticalScrollState?.scrollBy(deltaPx) ?: 0f
    override suspend fun scrollOuterBy(deltaPx: Float): Float = listState.scrollBy(deltaPx)
    override fun acquireAutoScrolling() = autoScrolling.value.let { autoScrolling.value = it + 1 }
    override fun releaseAutoScrolling() = autoScrolling.value.let { autoScrolling.value = (it - 1).coerceAtLeast(0) }
    override fun onAutoScrolled(
        source: ScrollSource,
        direction: ScrollDirection,
        key: String?,
        pointer: SelectionPoint,
    ) {
        if (!state.dragInProgress) return
        if (source == ScrollSource.OUTER_LIST) return afterMove(state.pointerMove(pointer, dragFocus))
        val focus = key?.let { pipeline.pinnedBoundaryFocus(it, direction, pointer) } ?: return
        afterMove(state.pointerMove(pointer) { focus })
    }
    fun selectionRanges(blockKey: String): List<IntRange> {
        val document = version.intValue.let { state.document }
        val normalized = state.selection?.let { document.normalizeRange(it.anchor, it.focus) } ?: return emptyList()
        val fragments = document.selectedFragments(normalized, pipeline.currentContributions)
            .filter { fragment -> fragment.block.key == blockKey }
        if (fragments.isNotEmpty()) return fragments.map { fragment -> fragment.start..fragment.end }
        val block = document.block(blockKey)?.takeIf { it.text.isEmpty() } ?: return emptyList()
        val blockIndex = document.indexOfKey(block.key) ?: return emptyList()
        val startIndex = document.indexOfKey(normalized.anchor.blockKey) ?: return emptyList()
        val endIndex = document.indexOfKey(normalized.focus.blockKey) ?: return emptyList()
        if (blockIndex !in startIndex..endIndex) return emptyList()
        if (startIndex == endIndex && normalized.anchor.offset == normalized.focus.offset) return emptyList()
        return listOf(0..0)
    }
    fun registerBlock(
        blockKey: String, coordinates: LayoutCoordinates, textLayout: () -> TextLayoutResult?,
        viewportKey: String?, probe: TextGeometryProbe? = null,
    ) {
        registrations.registerBlock(blockKey, coordinates, textLayout, viewportKey, probe)
        geometryRevision += 1
    }
    fun unregisterBlock(blockKey: String, coordinates: LayoutCoordinates?) {
        if (!registrations.unregisterBlock(blockKey, coordinates)) return
        geometryRevision += 1
        codeTextMemo.retain { it != blockKey }
    }
    fun registerScrollPort(
        token: Any, kind: SelectionContainerKind, coordinates: LayoutCoordinates,
        verticalScrollState: ScrollState?, horizontalScrollState: ScrollState?,
        contentInset: () -> ViewportContentInset, wrap: () -> Boolean, selectionViewportKey: String?,
    ) {
        registrations.registerScrollPort(
            token, kind, coordinates, verticalScrollState, horizontalScrollState, contentInset, wrap, selectionViewportKey,
        )
        geometryRevision += 1
    }
    fun unregisterScrollPort(token: Any) {
        registrations.unregisterScrollPort(token)
        geometryRevision += 1
    }
    fun registerOuterListViewport(coordinates: LayoutCoordinates) {
        registrations.registerOuterList(coordinates)
        geometryRevision += 1
    }
    fun unregisterOuterListViewport(coordinates: LayoutCoordinates?) {
        registrations.unregisterOuterList(coordinates)
        geometryRevision += 1
    }
    fun registerWheelRegion(coordinates: LayoutCoordinates) {
        registrations.registerWheelRegion(coordinates)
        geometryRevision += 1
    }
    fun unregisterWheelRegion(coordinates: LayoutCoordinates?) {
        registrations.unregisterWheelRegion(coordinates)
        geometryRevision += 1
    }
    fun registerExclusion(exclusionKey: Any, coordinates: LayoutCoordinates) {
        registrations.registerExclusion(exclusionKey, coordinates, ::boundsInViewport)
        geometryRevision += 1
    }
    fun unregisterExclusion(exclusionKey: Any) {
        registrations.unregisterExclusion(exclusionKey)
        geometryRevision += 1
    }
    fun notifyLayoutChanging() {
        geometryRevision += 1
        state.cancelDrag()
        stopAutoScroll()
        touch()
    }
    fun updateImageText(blockKey: String, text: String) = imageTexts.let { it[blockKey] = text }
    fun updateRenderedText(blockKey: String, rendered: String) = renderedTexts.let { it[blockKey] = rendered }
    fun updateBlockMathFailed(blockKey: String, failed: Boolean) {
        if (failed) blockMathFailed[blockKey] = true else blockMathFailed.remove(blockKey)
    }
    fun updateInlineMathFailed(content: String, failed: Boolean) {
        if (failed) inlineMathFailed[content] = true else inlineMathFailed.remove(content)
    }
    fun copySelectionSnapshot(): CopyResult =
        state.copySelectionSnapshot(clipboard, pipeline.currentContributions)
    fun boundsInViewport(coordinates: LayoutCoordinates): SelectionRect? {
        val host = hostCoordinates?.takeIf { it.isAttached && coordinates.isAttached } ?: return null
        return host.localBoundingBoxOf(coordinates, clipBounds = false)
            .let { SelectionRect(it.left, it.top, it.right, it.bottom) }
    }
    private fun dragFocusAt(target: SelectionPoint): SelectionEndpoint? {
        if (state.dragInProgress && resetIntervalOnDragMove) {
            resetIntervalOnDragMove = false
            pipeline.resetForDrag()
            autoScrollCoordinator.stop()
        }
        return pipeline.resolveDragFocus(target)
    }
    private fun finishDrag(up: DragUp) {
        if (up is DragUp.End && up.wasDragging) refreshContributions(false)
        stopAutoScroll()
        touch()
    }
    private fun afterMove(move: DragMove) {
        if (move is DragMove.Updated) refreshContributions(true)
        touch()
    }
    override val document: SelectionDocument get() = state.document
    override val dragAnchor: SelectionEndpoint? get() = state.dragAnchor
    override fun geometry(): GeometrySnapshot = geometrySnapshot()
    override fun index(block: SelectionBlock): CodeTextIndex = codeTextMemo.index(block.key, block.text)
    override fun snap(blockKey: String, text: String, offset: Int, biasAfter: Boolean): Int =
        codeTextMemo.snap(blockKey, text, offset, biasAfter)
    private fun refreshContributions(flag: Boolean) = if (pipeline.refresh(state.selection, flag)) touch() else Unit
    private fun snapshotHitTest(snapshot: GeometrySnapshot): SelectionHitTest =
        SelectionHitTest(BlockOffsetResolver { block, point, _, _ -> mapPointToText(snapshot, block.key, point)?.copyOffset })
    private fun stopAutoScroll() {
        autoScrollCoordinator.stop().also { wheelRemapFrames = 0 }
    }
    private fun touch() = version.intValue.let { version.intValue = it + 1 }
}

internal enum class ScrollDirection { UP, DOWN }
internal enum class ScrollSource { INNER_VIEWPORT, OUTER_LIST }
internal object SelectionTuning {
    const val DRAG_THRESHOLD_PX: Float = 4f
    const val CODE_HOT_ZONE_DP: Float = 28f
    const val OUTER_HOT_ZONE_DP: Float = 40f
    const val DWELL_MS: Long = 250L
    const val WHEEL_SUPPRESS_MS: Long = 300L
    const val CODE_SCROLL_START_LINES_PER_SECOND: Float = 5f
    const val CODE_SCROLL_MAX_LINES_PER_SECOND: Float = 18f
    const val OUTER_SCROLL_START_PX_PER_SECOND: Float = 500f
    const val OUTER_SCROLL_MAX_PX_PER_SECOND: Float = 1800f
}

internal fun codeHotZoneHeightPx(viewportHeightPx: Float, maxZoneHeightPx: Float): Float =
    min(maxZoneHeightPx, viewportHeightPx / 4f).coerceAtLeast(0f)

internal fun dragWheelDelta(delta: Offset): Float = if (delta.y != 0f) delta.y else delta.x

internal data class ScrollDecision(val source: ScrollSource, val direction: ScrollDirection, val edgeFraction: Float)

internal fun decideAutoScroll(
    pointer: SelectionPoint,
    listViewport: SelectionRect,
    innerVisibleViewport: SelectionRect?,
    innerScrollable: Boolean,
    innerCanScrollUp: Boolean,
    innerCanScrollDown: Boolean,
    listCanScrollUp: Boolean,
    listCanScrollDown: Boolean,
    innerHotZonePx: Float,
    outerHotZonePx: Float,
): ScrollDecision? {
    val clamped = listViewport.clamp(pointer)
    val inner = innerVisibleViewport?.takeIf { it.strictlyContains(pointer) }
    if (inner == null || !innerScrollable) {
        return outerScroll(clamped, listViewport, listCanScrollUp, listCanScrollDown, outerHotZonePx)
    }
    val zone = codeHotZoneHeightPx(inner.height, innerHotZonePx)
    val direction = when {
        zone <= 0f -> return null
        pointer.y <= inner.top + zone -> ScrollDirection.UP
        pointer.y >= inner.bottom - zone -> ScrollDirection.DOWN
        else -> return null
    }
    val canScroll = if (direction == ScrollDirection.UP) innerCanScrollUp else innerCanScrollDown
    if (canScroll) {
        return ScrollDecision(ScrollSource.INNER_VIEWPORT, direction, edgeFraction(inner, direction, pointer.y, zone))
    }
    return outerScroll(clamped, listViewport, listCanScrollUp, listCanScrollDown, outerHotZonePx)
        ?.takeIf { it.direction == direction }
}

private data class Dwell(val dir: ScrollDirection, val start: Long, val src: ScrollSource? = null, val at: Long? = null)

internal class HotZoneDwellPolicy(
    val dwellMs: Long = SelectionTuning.DWELL_MS,
    val wheelSuppressMs: Long = SelectionTuning.WHEEL_SUPPRESS_MS,
) {
    private var state: Dwell? = null
    private var suppressedUntilMs: Long? = null
    val active: Boolean get() = state?.src != null
    val activeSource: ScrollSource? get() = state?.src
    val activeDirection: ScrollDirection? get() = state?.takeIf { it.src != null }?.dir

    fun reset() {
        state = null
        suppressedUntilMs = null
    }

    /** Direction change/null cancels dwell; wheel suppression delays new dwell until it ends. */
    fun onPointer(nowMs: Long, decision: ScrollDecision?) {
        val current = state
        if (decision == null) {
            state = null
            return
        }
        if (current != null && current.src != null) {
            state = if (current.dir == decision.direction) {
                current.copy(src = decision.source)
            } else {
                Dwell(decision.direction, dwellStartAt(nowMs))
            }
            return
        }
        val started = current?.takeIf { it.dir == decision.direction }
            ?: Dwell(decision.direction, dwellStartAt(nowMs)).also { state = it }
        val effectiveStart = maxOf(started.start, suppressedUntilMs ?: started.start)
        if (nowMs - effectiveStart >= dwellMs && (suppressedUntilMs?.let { nowMs >= it } ?: true)) {
            state = started.copy(src = decision.source, at = nowMs)
        }
    }

    fun onWheel(nowMs: Long) {
        suppressedUntilMs = nowMs + wheelSuppressMs
        state = state?.copy(start = dwellStartAt(nowMs), src = null, at = null)
    }

    fun activeElapsedMs(nowMs: Long): Long = state?.at?.let { (nowMs - it).coerceAtLeast(0L) } ?: 0L

    private fun dwellStartAt(nowMs: Long): Long = maxOf(nowMs, suppressedUntilMs ?: nowMs)
}

internal fun scrollSpeedPxPerSecond(initial: Float, maximum: Float, activeElapsedMs: Long, edgeFraction: Float): Float {
    val lower = minOf(initial, maximum)
    val upper = maxOf(initial, maximum)
    val ramp = (activeElapsedMs.coerceAtLeast(0L) / SPEED_RAMP_MS).coerceIn(0f, 1f)
    val edgeFactor = SPEED_INNER_EDGE_FACTOR + (1f - SPEED_INNER_EDGE_FACTOR) * edgeFraction.coerceIn(0f, 1f)
    return (initial + (maximum - initial) * ramp * edgeFactor).coerceIn(lower, upper)
}

private fun outerScroll(p: SelectionPoint, v: SelectionRect, up: Boolean, down: Boolean, zone: Float): ScrollDecision? {
    val threshold = zone.coerceAtLeast(0f)
    if (threshold <= 0f) return null
    val canUp = p.y <= v.top + threshold && up
    val canDown = p.y >= v.bottom - threshold && down
    val direction = when {
        canUp && canDown -> if (p.y - v.top <= v.bottom - p.y) ScrollDirection.UP else ScrollDirection.DOWN
        canUp -> ScrollDirection.UP
        canDown -> ScrollDirection.DOWN
        else -> return null
    }
    return ScrollDecision(ScrollSource.OUTER_LIST, direction, edgeFraction(v, direction, p.y, threshold))
}

private fun edgeFraction(v: SelectionRect, d: ScrollDirection, y: Float, z: Float): Float =
    (if (d == ScrollDirection.UP) (v.top + z - y) / z else (y - (v.bottom - z)) / z).coerceIn(0f, 1f)

private const val SPEED_RAMP_MS = 1500f
private const val SPEED_INNER_EDGE_FACTOR = 0.4f

internal interface AutoScrollHost {
    fun geometrySnapshot(): GeometrySnapshot
    suspend fun scrollInnerBy(viewportKey: String, deltaPx: Float): Float
    suspend fun scrollOuterBy(deltaPx: Float): Float
    fun acquireAutoScrolling()
    fun releaseAutoScrolling()
    fun onAutoScrolled(source: ScrollSource, direction: ScrollDirection, key: String?, pointer: SelectionPoint)
}

internal class DragAutoScrollCoordinator(
    private val host: AutoScrollHost,
    val dwellPolicy: HotZoneDwellPolicy = HotZoneDwellPolicy(),
) {
    var counterHeld: Boolean = false
        private set
    private var lastFrameNanos: Long? = null
    val autoScrollActive: Boolean get() = dwellPolicy.active
    val activeSource: ScrollSource? get() = dwellPolicy.activeSource
    val activeDirection: ScrollDirection? get() = dwellPolicy.activeDirection

    suspend fun onFrame(frameTimeNanos: Long, pointer: SelectionPoint, density: Float, dragInProgress: Boolean) {
        val nowMs = frameTimeNanos / 1_000_000L
        if (!dragInProgress) return stopAt(nowMs)
        val snapshot = host.geometrySnapshot()
        val listViewport = snapshot.outerListViewport
        if (listViewport == null || listViewport.width <= 0f || listViewport.height <= 0f) return stopAt(nowMs)
        val activeInner = activeInnerAutoScroll(snapshot, pointer)
        val innerAxis = activeInner?.vertical
        val decision = decideAutoScroll(
            pointer, listViewport, activeInner?.clipRect, innerAxis?.scrollable == true,
            innerAxis?.canScrollNegative == true, innerAxis?.canScrollPositive == true,
            snapshot.outerScroll?.canScrollUp == true, snapshot.outerScroll?.canScrollDown == true,
            SelectionTuning.CODE_HOT_ZONE_DP * density, SelectionTuning.OUTER_HOT_ZONE_DP * density,
        )
        dwellPolicy.onPointer(nowMs, decision)
        val previousFrame = lastFrameNanos
        lastFrameNanos = frameTimeNanos
        if (!dwellPolicy.active || decision == null) return releaseCounter()
        acquireCounter()
        if (previousFrame == null) return
        val dt = ((frameTimeNanos - previousFrame) / 1_000_000_000f).coerceIn(0f, 0.1f)
        if (dt <= 0f) return
        val elapsedMs = dwellPolicy.activeElapsedMs(nowMs)
        val directionSign = if (decision.direction == ScrollDirection.DOWN) 1f else -1f
        val speed = scrollSpeed(decision, elapsedMs)
        if (decision.source == ScrollSource.INNER_VIEWPORT) {
            val inner = activeInner ?: return
            val delta = speed * containerMemberLineHeight(inner, decision.direction) * dt * directionSign
            if (host.scrollInnerBy(inner.key, delta) != 0f) {
                host.onAutoScrolled(ScrollSource.INNER_VIEWPORT, decision.direction, inner.key, pointer)
            }
        } else if (host.scrollOuterBy(speed * dt * directionSign) != 0f) {
            host.onAutoScrolled(ScrollSource.OUTER_LIST, decision.direction, null, pointer)
        }
    }
    private fun scrollSpeed(decision: ScrollDecision, elapsedMs: Long): Float {
        val outer = decision.source == ScrollSource.OUTER_LIST
        val initial = if (outer) SelectionTuning.OUTER_SCROLL_START_PX_PER_SECOND else SelectionTuning.CODE_SCROLL_START_LINES_PER_SECOND
        val maximum = if (outer) SelectionTuning.OUTER_SCROLL_MAX_PX_PER_SECOND else SelectionTuning.CODE_SCROLL_MAX_LINES_PER_SECOND
        return scrollSpeedPxPerSecond(initial, maximum, elapsedMs, decision.edgeFraction)
    }
    fun onWheel(nowMs: Long) = dwellPolicy.onWheel(nowMs).also { releaseCounter() }
    fun stop() {
        dwellPolicy.reset()
        lastFrameNanos = null
        releaseCounter()
    }
    private fun stopAt(nowMs: Long) {
        dwellPolicy.onPointer(nowMs, null)
        lastFrameNanos = null
        releaseCounter()
    }
    private fun acquireCounter() = if (!counterHeld) host.acquireAutoScrolling().also { counterHeld = true } else Unit
    private fun releaseCounter() = if (counterHeld) host.releaseAutoScrolling().also { counterHeld = false } else Unit
}
