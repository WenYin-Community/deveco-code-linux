package org.deveco.code.session.ui.selection

internal sealed interface DragWheelResolution {
    data class Inner(val viewportKey: String, val deltaPx: Float) : DragWheelResolution
    data class Outer(val deltaPx: Float) : DragWheelResolution
}

private fun ContainerGeometry.positiveClip(): SelectionRect? = clipRect?.takeIf { it.width > 0f && it.height > 0f }

private fun ContainerGeometry.isInnerViewport(): Boolean =
    (kind == SelectionContainerKind.TOOL_OUTPUT || kind == SelectionContainerKind.CODE_BLOCK) && positiveClip() != null

private fun ContainerGeometry.clipArea(): Float = positiveClip()?.let { it.width * it.height } ?: Float.MAX_VALUE

private val containerAreaOrderComparator: Comparator<ContainerGeometry> =
    compareBy<ContainerGeometry> { it.clipArea() }.thenBy { it.registrationOrder }

private fun visibleMembersOf(
    snapshot: GeometrySnapshot,
    container: ContainerGeometry,
): List<Pair<ContainerMember, BlockGeometry>> = container.members.mapNotNull { member ->
    if (!member.visible) return@mapNotNull null
    val geometry = snapshot.block(member.blockKey) ?: return@mapNotNull null
    val visible = geometry.visibleRect?.takeIf { it.width > 0f && it.height > 0f } ?: return@mapNotNull null
    member to geometry
}

internal fun resolveDragWheel(snapshot: GeometrySnapshot, point: SelectionPoint, deltaY: Float): DragWheelResolution {
    if (deltaY == 0f || !deltaY.isFinite()) return DragWheelResolution.Outer(0f)
    val occluded = snapshot.occlusionRects.any { it.containsPoint(point) }
    val target = if (occluded) {
        null
    } else {
        snapshot.containers
            .filter { container ->
                container.isInnerViewport() &&
                    container.positiveClip()?.strictlyContains(point) == true &&
                    container.vertical?.let { it.scrollable && it.canScroll(deltaY) } == true
            }
            .minWithOrNull(containerAreaOrderComparator)
    }
    if (target != null) {
        val member = target.members.firstOrNull { it.visible } ?: target.members.firstOrNull()
        return DragWheelResolution.Inner(target.key, codeWheelScrollPixels(deltaY, member?.lineHeightPx ?: 0f))
    }
    return DragWheelResolution.Outer(codeWheelScrollPixels(deltaY, 0f))
}

internal fun firstVisibleContentEndpoint(snapshot: GeometrySnapshot): SelectionEndpoint? =
    snapshot.visibleBlocks.firstOrNull()?.block?.let { block ->
        SelectionEndpoint(block.messageId, block.key, 0, atomic = block.kind == SelectionBlockKind.ATOM)
    }

internal fun lastVisibleContentEndpoint(snapshot: GeometrySnapshot): SelectionEndpoint? =
    snapshot.visibleBlocks.lastOrNull()?.block?.let { block ->
        val atomic = block.kind == SelectionBlockKind.ATOM
        SelectionEndpoint(block.messageId, block.key, if (atomic) 0 else block.text.length, atomic = atomic)
    }

internal fun resolveDragFocusEndpoint(
    snapshot: GeometrySnapshot,
    document: SelectionDocument,
    point: SelectionPoint,
    dragAnchor: SelectionEndpoint?,
    hitTest: SelectionHitTest,
    index: (SelectionBlock) -> CodeTextIndex,
    snap: (blockKey: String, text: String, offset: Int, biasAfter: Boolean) -> Int,
): SelectionEndpoint? {
    val outer = snapshot.outerListViewport ?: return null
    if (point.y < outer.top) return firstVisibleContentEndpoint(snapshot)
    val composerHit = snapshot.containers.any { container ->
        container.kind == SelectionContainerKind.COMPOSER && container.positiveClip()?.containsPoint(point) == true
    }
    if (point.y > outer.bottom || point.y > snapshot.hostViewport.bottom ||
        composerHit
    ) {
        return lastVisibleContentEndpoint(snapshot)
    }
    val clampedY = point.y.coerceIn(outer.top, outer.bottom)
    val candidate = snapshot.containers
        .filter { it.isInnerViewport() }
        .map { container -> container to visibleMembersOf(snapshot, container) }
        .filter { entry -> entry.second.isNotEmpty() }
        .filter { entry ->
            val clip = entry.first.positiveClip()
            clip != null && clampedY >= clip.top && clampedY <= clip.bottom
        }
        .minWithOrNull(
            compareByDescending<Pair<ContainerGeometry, List<Pair<ContainerMember, BlockGeometry>>>> { entry ->
                val clip = entry.first.positiveClip()
                clip != null && point.x >= clip.left && point.x <= clip.right
            }
                .thenBy { entry -> entry.first.clipArea() }
                .thenBy { entry -> entry.first.registrationOrder },
        )
    if (candidate != null) return resolveContainerFocus(snapshot, candidate.second, point, clampedY, index, snap)
    return hitTest.dragFocus(document, snapshot.visibleBlocks, SelectionPoint(point.x, clampedY), outer, dragAnchor)
}

private fun resolveContainerFocus(
    snapshot: GeometrySnapshot,
    members: List<Pair<ContainerMember, BlockGeometry>>,
    point: SelectionPoint,
    y: Float,
    index: (SelectionBlock) -> CodeTextIndex,
    snap: (blockKey: String, text: String, offset: Int, biasAfter: Boolean) -> Int,
): SelectionEndpoint? {
    val containing = members.firstOrNull { entry ->
        val visible = entry.second.visibleRect ?: return@firstOrNull false
        y >= visible.top && y <= visible.bottom
    }
    if (containing != null) return memberFocusEndpoint(snapshot, containing.second, point.x, y, index, snap)
    val chosen = members.withIndex().minWithOrNull(
        compareBy<IndexedValue<Pair<ContainerMember, BlockGeometry>>> { entry ->
            val visible = entry.value.second.visibleRect ?: return@compareBy Float.MAX_VALUE
            when {
                y < visible.top -> visible.top - y
                y > visible.bottom -> y - visible.bottom
                else -> 0f
            }
        }.thenByDescending { it.index },
    )?.value ?: return null
    val geometry = chosen.second
    val visible = geometry.visibleRect ?: return null
    val copyBounds = visibleCopyBounds(geometry.block, geometry.textIndex, chosen.first.viewport)
    when {
        y < visible.top -> return boundaryEndpoint(geometry.block, copyBounds.start)
        y > visible.bottom -> return boundaryEndpoint(geometry.block, copyBounds.end)
    }
    return memberFocusEndpoint(snapshot, geometry, point.x, y, index, snap)
}

private fun memberFocusEndpoint(
    snapshot: GeometrySnapshot,
    geometry: BlockGeometry,
    pointX: Float,
    y: Float,
    index: (SelectionBlock) -> CodeTextIndex,
    snap: (blockKey: String, text: String, offset: Int, biasAfter: Boolean) -> Int,
): SelectionEndpoint? {
    val block = geometry.block
    if (block.kind == SelectionBlockKind.ATOM) return boundaryEndpoint(block, 0)
    val visible = geometry.visibleRect ?: return null
    val visibleBlock = snapshot.visibleBlock(block.key)
    val startOffset = visibleBlock?.visibleStartOffset ?: 0
    val endOffset = visibleBlock?.visibleEndOffset ?: block.text.length
    val offset = when {
        pointX < visible.left -> boundaryLineOffset(geometry, y, start = true, index(block), startOffset, endOffset)
            ?: return null

        pointX > visible.right -> boundaryLineOffset(geometry, y, start = false, index(block), startOffset, endOffset)
            ?: return null

        else -> (mapPointToText(snapshot, block.key, SelectionPoint(pointX, y)) ?: return null).copyOffset
    }
    val snapped = if (block.granularity ==
        SelectionGranularity.ROW
    ) {
        offset.coerceIn(0, block.text.length)
    } else {
        snap(block.key, block.text, offset, true)
    }
    return SelectionEndpoint(block.messageId, block.key, snapped, atomic = false)
}

private fun boundaryLineOffset(
    geometry: BlockGeometry,
    y: Float,
    start: Boolean,
    index: CodeTextIndex,
    visibleStartOffset: Int,
    visibleEndOffset: Int,
): Int? {
    val probe = geometry.probe ?: return null
    val transform = geometry.contentTransform ?: return null
    val rawY = y - transform.layoutBounds.top
    val line = when {
        rawY <= 0f -> index.lineOf(visibleStartOffset)

        rawY >= maxOf(0f, transform.textHeightPx) -> index.lineOf(visibleEndOffset)

        else -> {
            val localY = transform.hostToText(SelectionPoint(transform.layoutBounds.left, y)).y
            val localX = if (start) 0f else transform.textWidthPx.coerceAtLeast(0f)
            val rendered = probe.renderedOffsetAt(
                SelectionPoint(localX, localY),
            ).coerceIn(0, geometry.textMap.renderedLength)
            val copy = geometry.textMap.copyOffsetForRenderedOffset(rendered).coerceIn(0, geometry.copyLength)
            index.lineOf(copy)
        }
    }
    return if (start) index.lineStart(line) else index.rowEnd(line)
}

internal enum class ToolOutputWheelAction { HANDOFF, INNER_SCROLL, EDGE_BLOCK }

internal class ToolOutputWheelPolicy(private val idleMs: Long = 50L) {
    var ownsGesture: Boolean = false
        private set
    private var lastWheelEventAt: Long? = null

    fun decide(deltaY: Float, canScroll: Boolean, scrolling: Boolean, uptimeMs: Long): ToolOutputWheelAction {
        if (deltaY == 0f) return ToolOutputWheelAction.HANDOFF
        val gapMs = lastWheelEventAt?.let { uptimeMs - it }
        if (gapMs == null || gapMs > idleMs) {
            ownsGesture = canScroll || scrolling
        } else if (canScroll) {
            ownsGesture = true
        }
        lastWheelEventAt = uptimeMs
        return when {
            !ownsGesture -> ToolOutputWheelAction.HANDOFF
            canScroll -> ToolOutputWheelAction.INNER_SCROLL
            else -> ToolOutputWheelAction.EDGE_BLOCK
        }
    }
}

internal fun activeInnerAutoScroll(snapshot: GeometrySnapshot, pointer: SelectionPoint): ContainerGeometry? =
    snapshot.containers
        .filter { container ->
            container.isInnerViewport() &&
                container.positiveClip()?.strictlyContains(pointer) == true &&
                snapshot.occlusionRects.none { it.containsPoint(pointer) }
        }
        .minByOrNull { it.registrationOrder }

internal fun pinnedBoundaryFocus(
    snapshot: GeometrySnapshot,
    containerKey: String,
    direction: ScrollDirection,
    pointer: SelectionPoint,
    index: (SelectionBlock) -> CodeTextIndex,
    snap: (blockKey: String, text: String, offset: Int, biasAfter: Boolean) -> Int,
): SelectionEndpoint? {
    val container = snapshot.container(containerKey) ?: return null
    val members = visibleMembersOf(snapshot, container).filter { entry ->
        entry.first.viewport.lastVisibleLine >=
            entry.first.viewport.firstVisibleLine
    }
    val chosen = when (direction) {
        ScrollDirection.UP -> members.firstOrNull()
        ScrollDirection.DOWN -> members.lastOrNull()
    } ?: return null
    val geometry = chosen.second
    val edgeY = geometry.visibleRect?.let { visible ->
        (
            if (direction ==
                ScrollDirection.UP
            ) {
                visible.top + 0.5f
            } else {
                visible.bottom - 0.5f
            }
            ).coerceIn(visible.top, visible.bottom)
    } ?: 0f
    return memberFocusEndpoint(snapshot, geometry, pointer.x, edgeY, index, snap)
}

internal fun containerMemberLineHeight(container: ContainerGeometry, direction: ScrollDirection): Float {
    val member = when (direction) {
        ScrollDirection.DOWN -> container.members.lastOrNull()
        ScrollDirection.UP -> container.members.firstOrNull()
    }
    return member?.lineHeightPx?.takeIf { it.isFinite() && it > 0f } ?: DEFAULT_LINE_HEIGHT_PX
}

internal interface SelectionPipelineAccess {
    val document: SelectionDocument
    val dragAnchor: SelectionEndpoint?
    fun geometry(): GeometrySnapshot
    fun index(block: SelectionBlock): CodeTextIndex
    fun snap(blockKey: String, text: String, offset: Int, biasAfter: Boolean): Int
}

internal class SelectionPipeline(
    private val access: SelectionPipelineAccess,
    private val intervalResolver: SelectionIntervalResolver,
    private val hitTestFactory: (GeometrySnapshot) -> SelectionHitTest,
) {
    private var contributions: Map<String, List<IntRange>> = emptyMap()
    val currentContributions: Map<String, List<IntRange>> get() = contributions

    fun resolveDragFocus(point: SelectionPoint): SelectionEndpoint? {
        val snapshot = access.geometry()
        return resolveDragFocusEndpoint(
            snapshot,
            access.document,
            point,
            access.dragAnchor,
            hitTestFactory(snapshot),
            access::index,
            access::snap,
        )
    }

    fun resolveWheel(point: SelectionPoint, deltaY: Float): DragWheelResolution =
        resolveDragWheel(access.geometry(), point, deltaY)

    fun pinnedBoundaryFocus(
        containerKey: String,
        direction: ScrollDirection,
        pointer: SelectionPoint,
    ): SelectionEndpoint? =
        pinnedBoundaryFocus(access.geometry(), containerKey, direction, pointer, access::index, access::snap)

    fun refresh(selection: SelectionRange?, interaction: Boolean = false): Boolean {
        val next = intervalResolver.resolve(access.document, selection, interaction)
        if (next == contributions) return false
        contributions = next
        return true
    }

    fun resetForDrag() {
        intervalResolver.clear()
        contributions = emptyMap()
    }

    fun clear() = resetForDrag()
}
