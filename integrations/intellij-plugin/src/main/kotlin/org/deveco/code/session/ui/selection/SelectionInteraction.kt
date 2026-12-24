package org.deveco.code.session.ui.selection

import androidx.compose.foundation.ScrollState
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.text.TextLayoutResult
internal data class VisibleSelectionBlock(
    val block: SelectionBlock,
    val bounds: SelectionRect,
    val visibleBounds: SelectionRect = bounds,
    val visibleStartOffset: Int = 0,
    val visibleEndOffset: Int = block.text.length,
    val pressBounds: SelectionRect = visibleBounds,
) {
    constructor(block: SelectionBlock, bounds: SelectionRect, visibleBounds: SelectionRect) :
        this(block, bounds, visibleBounds, 0, block.text.length, visibleBounds)
}
internal fun interface BlockOffsetResolver {
    fun offsetAt(
        block: SelectionBlock,
        point: SelectionPoint,
        visibleBounds: SelectionRect,
        bounds: SelectionRect,
    ): Int?
}
internal enum class SelectionPressKind { DIRECT, NEUTRAL, EXCLUDED, OUTSIDE }
internal data class SelectionPress(val kind: SelectionPressKind, val anchor: SelectionEndpoint? = null)
internal class SelectionHitTest(private val offsetAt: BlockOffsetResolver) {
    fun candidateAnchor(
        document: SelectionDocument,
        visible: List<VisibleSelectionBlock>,
        point: SelectionPoint,
        viewport: SelectionRect,
    ): SelectionEndpoint? {
        if (!viewport.containsPoint(point)) return null
        val target = orderedVisible(document, visible, viewport).firstOrNull { block ->
            block.pressBounds.containsPoint(point)
        } ?: return null
        return resolveEndpoint(document, target, point, biasAfter = false, dragAnchor = null)
    }

    fun classifyPress(
        document: SelectionDocument,
        visible: List<VisibleSelectionBlock>,
        exclusions: List<SelectionRect>,
        point: SelectionPoint,
        viewport: SelectionRect,
    ): SelectionPress {
        if (!viewport.containsPoint(point)) return SelectionPress(SelectionPressKind.OUTSIDE)
        if (exclusions.any { rect -> rect.containsPoint(point) }) return SelectionPress(SelectionPressKind.EXCLUDED)
        val anchor = candidateAnchor(document, visible, point, viewport)
        return anchor?.let { SelectionPress(SelectionPressKind.DIRECT, it) }
            ?: SelectionPress(SelectionPressKind.NEUTRAL)
    }

    fun nearestAnchor(
        document: SelectionDocument,
        visible: List<VisibleSelectionBlock>,
        point: SelectionPoint,
        viewport: SelectionRect,
    ): SelectionEndpoint? {
        if (!viewport.containsPoint(point)) return null
        return resolveNearest(
            document,
            orderedVisible(document, visible, viewport),
            point,
            biasAfter = false,
            dragAnchor = null,
        )
    }

    /**
     * Clamps outside-viewport pointers, picks the nearest visible block by vertical, horizontal, and
     * document order, and resolves atoms via [dragAnchor] when supplied (otherwise bias).
     */
    fun dragFocus(
        document: SelectionDocument,
        visible: List<VisibleSelectionBlock>,
        point: SelectionPoint,
        viewport: SelectionRect,
        dragAnchor: SelectionEndpoint? = null,
    ): SelectionEndpoint? = resolveNearest(
        document,
        orderedVisible(document, visible, viewport),
        viewport.clamp(point),
        biasAfter = true,
        dragAnchor = dragAnchor,
    )

    private fun resolveNearest(
        document: SelectionDocument,
        ordered: List<VisibleBlock>,
        point: SelectionPoint,
        biasAfter: Boolean,
        dragAnchor: SelectionEndpoint?,
    ): SelectionEndpoint? {
        val inside = ordered.firstOrNull { block -> block.visibleBounds.containsPoint(point) }
        if (inside != null) return resolveEndpoint(document, inside, point, biasAfter, dragAnchor)
        val nearest = nearestVisible(point, ordered) ?: return null
        if (nearest.block.kind == SelectionBlockKind.ATOM) return boundaryEndpoint(nearest.block, 0)
        return when {
            point.y < nearest.visibleBounds.top -> boundaryEndpoint(nearest.block, nearest.visibleStartOffset)
            point.y > nearest.visibleBounds.bottom -> boundaryEndpoint(nearest.block, nearest.visibleEndOffset)
            else -> resolveEndpoint(document, nearest, nearest.visibleBounds.clamp(point), biasAfter, dragAnchor)
        }
    }

    private fun resolveEndpoint(
        document: SelectionDocument,
        target: VisibleBlock,
        point: SelectionPoint,
        biasAfter: Boolean,
        dragAnchor: SelectionEndpoint?,
    ): SelectionEndpoint? {
        val block = target.block
        if (block.kind == SelectionBlockKind.ATOM) return boundaryEndpoint(block, 0)
        val rawOffset = when {
            point.y < target.visibleBounds.top -> target.visibleStartOffset
            point.y > target.visibleBounds.bottom -> target.visibleEndOffset
            else -> offsetAt.offsetAt(block, point, target.visibleBounds, target.bounds) ?: return null
        }
        val offset = snapSelectionOffset(document, block, target.documentIndex, rawOffset, biasAfter, dragAnchor)
        return SelectionEndpoint(block.messageId, block.key, offset)
    }

    private data class VisibleBlock(
        val block: SelectionBlock,
        val bounds: SelectionRect,
        val visibleBounds: SelectionRect,
        val documentIndex: Int,
        val visibleStartOffset: Int,
        val visibleEndOffset: Int,
        val pressBounds: SelectionRect,
    )

    private fun orderedVisible(
        document: SelectionDocument,
        visible: List<VisibleSelectionBlock>,
        viewport: SelectionRect,
    ): List<VisibleBlock> = visible.mapNotNull { entry ->
        val block = document.block(entry.block.key) ?: return@mapNotNull null
        val index = document.indexOfKey(block.key) ?: return@mapNotNull null
        val bounds = entry.visibleBounds
        if (bounds.width <= 0f || bounds.height <= 0f || !bounds.intersects(viewport)) return@mapNotNull null
        VisibleBlock(
            block,
            entry.bounds,
            bounds,
            index,
            entry.visibleStartOffset,
            entry.visibleEndOffset,
            entry.pressBounds,
        )
    }.sortedBy { block -> block.documentIndex }

    private fun nearestVisible(point: SelectionPoint, ordered: List<VisibleBlock>): VisibleBlock? =
        ordered.minWithOrNull(
            compareBy<VisibleBlock> { axisDistance(point.y, it.visibleBounds.top, it.visibleBounds.bottom) }
                .thenBy { axisDistance(point.x, it.visibleBounds.left, it.visibleBounds.right) }
                .thenBy { it.documentIndex },
        )

    private fun axisDistance(value: Float, start: Float, end: Float): Float = when {
        value < start -> start - value
        value > end -> value - end
        else -> 0f
    }
}

internal enum class SelectionDragPhase { IDLE, PENDING, NEUTRAL, DRAGGING }

internal sealed interface DragMove {
    data object None : DragMove
    data object Pending : DragMove
    data class Updated(val anchor: SelectionEndpoint, val focus: SelectionEndpoint?) : DragMove
}
internal sealed interface DragUp {
    data object None : DragUp
    data class Click(val clearSelection: Boolean) : DragUp
    data class End(val anchor: SelectionEndpoint, val focus: SelectionEndpoint?, val wasDragging: Boolean) : DragUp
}

internal fun exceedsDragThreshold(from: SelectionPoint, to: SelectionPoint, thresholdPx: Float): Boolean {
    val dx = to.x - from.x
    val dy = to.y - from.y
    return dx * dx + dy * dy > thresholdPx * thresholdPx
}

internal class SelectionDragController(dragThresholdPx: Float) {
    private val dragThresholdPx = dragThresholdPx.coerceAtLeast(0f)
    var phase: SelectionDragPhase = SelectionDragPhase.IDLE
        private set
    var anchor: SelectionEndpoint? = null
        private set
    var focus: SelectionEndpoint? = null
        private set
    val dragInProgress: Boolean get() = phase == SelectionDragPhase.DRAGGING
    private var downPoint: SelectionPoint? = null
    private var downInViewport: Boolean = false

    /** True when an excluded/neutral press moved past threshold without starting selection. */
    var idleMovedBeyondThreshold = false
        private set
    fun onDown(
        point: SelectionPoint,
        anchor: SelectionEndpoint?,
        inViewport: Boolean = true,
        neutral: Boolean = false,
    ): Boolean {
        downPoint = point
        downInViewport = inViewport
        idleMovedBeyondThreshold = false
        this.anchor = anchor
        focus = null
        phase = if (anchor != null) {
            SelectionDragPhase.PENDING
        } else if (neutral && inViewport) {
            SelectionDragPhase.NEUTRAL
        } else {
            SelectionDragPhase.IDLE
        }
        return anchor != null
    }

    /** Dragging begins only after movement strictly exceeds [dragThresholdPx]. */
    fun onMove(point: SelectionPoint, focusAt: (SelectionPoint) -> SelectionEndpoint?): DragMove =
        onMove(point, focusAt, onSelectableAt = { false }, anchorAt = { null })
    fun onMove(
        point: SelectionPoint,
        focusAt: (SelectionPoint) -> SelectionEndpoint?,
        onSelectableAt: (SelectionPoint) -> Boolean,
        anchorAt: (SelectionPoint) -> SelectionEndpoint?,
    ): DragMove {
        when (phase) {
            SelectionDragPhase.IDLE -> {
                val down = downPoint
                if (down != null && exceedsDragThreshold(down, point, dragThresholdPx)) idleMovedBeyondThreshold = true
                return DragMove.None
            }

            SelectionDragPhase.PENDING -> {
                val down = downPoint ?: return DragMove.None
                if (!exceedsDragThreshold(down, point, dragThresholdPx)) return DragMove.Pending
                val capturedAnchor = anchor ?: return DragMove.None
                phase = SelectionDragPhase.DRAGGING
                focus = focusAt(point)
                return DragMove.Updated(capturedAnchor, focus)
            }

            SelectionDragPhase.NEUTRAL -> {
                val down = downPoint ?: return DragMove.None
                if (!idleMovedBeyondThreshold) {
                    if (!exceedsDragThreshold(down, point, dragThresholdPx)) return DragMove.Pending
                    idleMovedBeyondThreshold = true
                }
                if (!onSelectableAt(point)) return DragMove.None
                val acquired = anchorAt(down) ?: return DragMove.None
                anchor = acquired
                phase = SelectionDragPhase.DRAGGING
                idleMovedBeyondThreshold = false
                focus = focusAt(point)
                return DragMove.Updated(acquired, focus)
            }

            SelectionDragPhase.DRAGGING -> {
                val capturedAnchor = anchor ?: return DragMove.None
                val resolved = focusAt(point)
                if (resolved != null) focus = resolved
                return DragMove.Updated(capturedAnchor, focus)
            }
        }
    }
    fun onUp(point: SelectionPoint, focusAt: (SelectionPoint) -> SelectionEndpoint?): DragUp {
        if (phase == SelectionDragPhase.DRAGGING) {
            focusAt(point)?.let { focus = it }
            return endResult().also { finishDragIdle() }
        }
        // A non-selectable or neutral press that moved beyond the threshold is a scroll gesture
        // (e.g. the inner code scrollbar), not a click, so it must not clear selection.
        val clearSelection = downInViewport && !idleMovedBeyondThreshold
        if (phase == SelectionDragPhase.PENDING || phase == SelectionDragPhase.NEUTRAL) {
            anchor = null
            focus = null
        }
        finishDragIdle()
        return DragUp.Click(clearSelection)
    }

    /** Ends a drag without click, returning the last anchor/focus; before dragging it returns None. */
    fun onCancel(): DragUp = cancel()
    fun reset() {
        anchor = null
        focus = null
        finishDragIdle()
    }
    private fun cancel(): DragUp {
        val result = when (phase) {
            SelectionDragPhase.DRAGGING -> endResult()

            SelectionDragPhase.PENDING, SelectionDragPhase.NEUTRAL -> {
                anchor = null
                focus = null
                DragUp.None
            }

            SelectionDragPhase.IDLE -> DragUp.None
        }
        finishDragIdle()
        return result
    }
    private fun endResult(): DragUp = anchor?.let { DragUp.End(it, focus, wasDragging = true) } ?: DragUp.None
    private fun finishDragIdle() {
        phase = SelectionDragPhase.IDLE
        clearDown()
    }
    private fun clearDown() {
        downPoint = null
        downInViewport = false
        idleMovedBeyondThreshold = false
    }
}

internal class SelectionSessionState(
    initialDocument: SelectionDocument = SelectionDocument(emptyList()),
    dragThresholdPx: Float = SelectionTuning.DRAG_THRESHOLD_PX,
) {
    var document: SelectionDocument = initialDocument
        private set
    var selection: SelectionRange? = null
        private set
    private val dragController = SelectionDragController(dragThresholdPx)
    val dragPending: Boolean
        get() = dragController.phase == SelectionDragPhase.PENDING ||
            dragController.phase == SelectionDragPhase.NEUTRAL
    val dragInProgress: Boolean get() = dragController.dragInProgress
    val idleMovedBeyondThreshold: Boolean get() = dragController.idleMovedBeyondThreshold
    val hasSelection: Boolean get() = selection != null
    val selectionActive: Boolean get() = dragInProgress || hasSelection
    val dragAnchor: SelectionEndpoint? get() = dragController.anchor

    fun updateDocument(nextDocument: SelectionDocument) {
        if (nextDocument === document) return
        val previousDocument = document
        selection = selection?.let { reconcileSelection(SelectionSnapshot(previousDocument, it), nextDocument) }
        document = nextDocument
    }
    fun setSelection(range: SelectionRange?) {
        selection = range?.let { document.normalizeRange(it.anchor, it.focus) }
    }
    fun clearSelection() {
        selection = null
        dragController.reset()
    }

    fun pointerDown(
        point: SelectionPoint,
        anchor: SelectionEndpoint?,
        inViewport: Boolean = true,
        neutral: Boolean = false,
    ): Boolean = dragController.onDown(point, anchor, inViewport, neutral)
    fun pointerMove(point: SelectionPoint, focusAt: (SelectionPoint) -> SelectionEndpoint?): DragMove =
        pointerMove(point, focusAt, onSelectableAt = { false }, anchorAt = { null })
    fun pointerMove(
        point: SelectionPoint,
        focusAt: (SelectionPoint) -> SelectionEndpoint?,
        onSelectableAt: (SelectionPoint) -> Boolean,
        anchorAt: (SelectionPoint) -> SelectionEndpoint?,
    ): DragMove {
        val move = dragController.onMove(point, focusAt, onSelectableAt, anchorAt)
        if (move is DragMove.Updated) applyDragEndpoints(move.anchor, move.focus)
        return move
    }
    fun pointerUp(point: SelectionPoint, focusAt: (SelectionPoint) -> SelectionEndpoint?): DragUp {
        val up = dragController.onUp(point, focusAt)
        applyDragUp(up)
        return up
    }
    fun cancelDrag(): DragUp {
        val up = dragController.onCancel()
        applyDragUp(up)
        return up
    }

    fun copySelectionSnapshot(
        clipboard: PlainTextClipboard,
        codeContributions: Map<String, List<IntRange>> = emptyMap(),
    ): CopyResult {
        val current = selection ?: return CopyResult.IgnoredEmpty
        return copySelectionToClipboard(document, current, codeContributions, clipboard)
    }
    private fun applyDragUp(up: DragUp) {
        when (up) {
            is DragUp.Click -> if (up.clearSelection) selection = null
            is DragUp.End -> if (up.wasDragging) applyDragEndpoints(up.anchor, up.focus)
            DragUp.None -> Unit
        }
    }
    private fun applyDragEndpoints(anchor: SelectionEndpoint, focus: SelectionEndpoint?) {
        val normalized = focus?.let { endpoint -> document.normalizeRange(anchor, endpoint) } ?: return
        selection = normalized
    }
}

internal class BlockRegistration(
    val coordinates: LayoutCoordinates,
    val textLayout: () -> TextLayoutResult?,
    val viewportKey: String?,
    val probe: TextGeometryProbe? = null,
)

internal class ScrollPortRegistration(
    val token: Any,
    val key: String,
    val kind: SelectionContainerKind,
    val coordinates: LayoutCoordinates,
    val verticalScrollState: ScrollState?,
    val horizontalScrollState: ScrollState?,
    val contentInset: () -> ViewportContentInset,
    val wrap: () -> Boolean,
    val selectionViewportKey: String?,
    val registrationOrder: Int,
)

internal class SelectionRegistrations {
    private val blocks = mutableMapOf<String, BlockRegistration>()
    private val scrollPorts = LinkedHashMap<Any, ScrollPortRegistration>()
    private val exclusionProviders = mutableMapOf<Any, () -> SelectionRect?>()
    private var outerListCoordinates: LayoutCoordinates? = null
    private var wheelRegionCoordinates: LayoutCoordinates? = null
    private var nextPortOrder = 0
    fun registerBlock(
        blockKey: String,
        coordinates: LayoutCoordinates,
        textLayout: () -> TextLayoutResult?,
        viewportKey: String?,
        probe: TextGeometryProbe? = null,
    ) {
        blocks[blockKey] = BlockRegistration(coordinates, textLayout, viewportKey, probe)
    }
    fun unregisterBlock(blockKey: String, coordinates: LayoutCoordinates? = null): Boolean {
        val registration = blocks[blockKey] ?: return false
        if (coordinates != null && registration.coordinates !== coordinates) return false
        blocks.remove(blockKey)
        return true
    }
    fun registerScrollPort(
        token: Any,
        kind: SelectionContainerKind,
        coordinates: LayoutCoordinates,
        verticalScrollState: ScrollState?,
        horizontalScrollState: ScrollState?,
        contentInset: () -> ViewportContentInset,
        wrap: () -> Boolean,
        selectionViewportKey: String? = null,
    ) {
        val existing = scrollPorts[token]
        val order = existing?.registrationOrder ?: nextPortOrder++
        val key = selectionViewportKey ?: token.toString()
        scrollPorts[token] = ScrollPortRegistration(
            token,
            key,
            kind,
            coordinates,
            verticalScrollState,
            horizontalScrollState,
            contentInset,
            wrap,
            selectionViewportKey,
            order,
        )
    }
    fun unregisterScrollPort(token: Any): ScrollPortRegistration? = scrollPorts.remove(token)
    fun registerOuterList(coordinates: LayoutCoordinates) {
        outerListCoordinates = coordinates
    }
    fun unregisterOuterList(coordinates: LayoutCoordinates? = null) {
        if (coordinates == null || outerListCoordinates === coordinates) outerListCoordinates = null
    }
    fun registerWheelRegion(coordinates: LayoutCoordinates) {
        wheelRegionCoordinates = coordinates
    }
    fun unregisterWheelRegion(coordinates: LayoutCoordinates? = null) {
        if (coordinates == null || wheelRegionCoordinates === coordinates) wheelRegionCoordinates = null
    }
    fun outerList(): LayoutCoordinates? = outerListCoordinates
    fun wheelRegion(): LayoutCoordinates? = wheelRegionCoordinates
    fun scrollPorts(): Collection<ScrollPortRegistration> = scrollPorts.values
    fun scrollPort(token: Any): ScrollPortRegistration? = scrollPorts[token]
    fun scrollPortByKey(key: String): ScrollPortRegistration? = scrollPorts.values.firstOrNull { it.key == key }
    fun blockEntries(): List<Pair<String, BlockRegistration>> = blocks.entries.map { it.key to it.value }
    fun registerExclusion(
        exclusionKey: Any,
        coordinates: LayoutCoordinates,
        boundsInViewport: (LayoutCoordinates) -> SelectionRect?,
    ) {
        exclusionProviders[exclusionKey] = { if (coordinates.isAttached) boundsInViewport(coordinates) else null }
    }
    fun unregisterExclusion(exclusionKey: Any) {
        exclusionProviders.remove(exclusionKey)
    }
    fun clear() {
        blocks.clear()
        scrollPorts.clear()
        exclusionProviders.clear()
        outerListCoordinates = null
        wheelRegionCoordinates = null
        nextPortOrder = 0
    }

    fun exclusionRects(viewport: SelectionRect): List<SelectionRect> =
        exclusionProviders.values.mapNotNull { provider -> provider()?.intersect(viewport) }
}
