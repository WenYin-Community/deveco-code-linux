package org.deveco.code.session.ui.selection

import androidx.compose.foundation.ScrollState
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.text.TextLayoutResult

internal const val DEFAULT_LINE_HEIGHT_PX = 20f
internal const val OUTER_LIST_CONTAINER_KEY = "selection:outer-list"
internal enum class SelectionContainerKind { OUTER_LIST, TOOL_OUTPUT, CODE_BLOCK, COMPOSER, QUEUED_PROMPTS, ELICITATION }
internal enum class GeometryAxis { VERTICAL, HORIZONTAL }

internal data class SelectionPoint(val x: Float, val y: Float)

internal data class SelectionRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float
        get() = right - left
    val height: Float
        get() = bottom - top
    fun contains(x: Float, y: Float): Boolean = x >= left && x <= right && y >= top && y <= bottom
    fun containsPoint(p: SelectionPoint): Boolean = contains(p.x, p.y)
    fun intersect(o: SelectionRect): SelectionRect? {
        val overlapLeft = maxOf(left, o.left)
        val overlapTop = maxOf(top, o.top)
        val overlapRight = minOf(right, o.right)
        val overlapBottom = minOf(bottom, o.bottom)
        if (overlapRight <= overlapLeft || overlapBottom <= overlapTop) return null
        return SelectionRect(overlapLeft, overlapTop, overlapRight, overlapBottom)
    }
    fun intersects(o: SelectionRect): Boolean = intersect(o) != null
    fun clamp(point: SelectionPoint): SelectionPoint = clamp(point.x, point.y)
    fun clamp(x: Float, y: Float): SelectionPoint = SelectionPoint(
        x = x.coerceIn(left, right),
        y = y.coerceIn(top, bottom),
    )
}

internal fun SelectionRect.strictlyContains(point: SelectionPoint): Boolean =
    point.x > left && point.x < right && point.y > top && point.y < bottom

internal data class CodeViewport(
    val firstVisibleLine: Int,
    val lastVisibleLine: Int,
    val visibleColumnsByLine: Map<Int, IntRange> = emptyMap(),
)

/** Copy-space visible line window converted through the member map (decorated prefixes). */
internal fun memberVisibleLines(
    firstLineStart: Int,
    lastLineStart: Int,
    lastLineEnd: Int,
    renderedLength: Int,
    textMap: SelectionTextMap,
    index: CodeTextIndex,
): CodeViewport {
    val lastRendered = if (lastLineEnd > lastLineStart) lastLineEnd - 1 else lastLineStart
    val firstLine = index.lineOf(memberCopyOffset(firstLineStart, renderedLength, textMap, index.text.length))
    val lastLine = index.lineOf(memberCopyOffset(lastRendered, renderedLength, textMap, index.text.length))
    return CodeViewport(firstLine, lastLine.coerceAtLeast(firstLine))
}

internal fun memberCopyOffset(
    renderedOffset: Int,
    renderedLength: Int,
    textMap: SelectionTextMap,
    copyLength: Int,
): Int = textMap.copyOffsetForRenderedOffset(renderedOffset.coerceIn(0, renderedLength))
    .coerceIn(0, copyLength)

internal data class VisibleCopyBounds(val start: Int, val end: Int)

internal fun visibleCopyBounds(
    block: SelectionBlock,
    index: CodeTextIndex,
    viewport: CodeViewport?,
): VisibleCopyBounds {
    val length = block.text.length
    if (block.kind == SelectionBlockKind.ATOM || viewport == null || index.lineCount == 0 ||
        viewport.firstVisibleLine > viewport.lastVisibleLine
    ) {
        return VisibleCopyBounds(0, length)
    }
    val first = viewport.firstVisibleLine.coerceIn(0, index.lineCount - 1)
    val last = viewport.lastVisibleLine.coerceIn(first, index.lineCount - 1)
    val start = index.lineStart(first).coerceIn(0, length)
    val end = index.rowEnd(last).coerceIn(start, length)
    return VisibleCopyBounds(start, end)
}

internal fun codeWheelScrollPixels(deltaY: Float, lineHeightPx: Float): Float {
    if (!deltaY.isFinite()) return 0f
    val stepPx = lineHeightPx.takeIf { it.isFinite() && it > 0f } ?: DEFAULT_LINE_HEIGHT_PX
    return deltaY * stepPx
}
internal fun visibleLineInterval(viewport: CodeViewport, line: Int, lineLength: Int): IntRange {
    val columns = viewport.visibleColumnsByLine[line] ?: return 0..lineLength
    val start = columns.first.coerceIn(0, lineLength)
    return start..(columns.last + 1).coerceIn(start, lineLength)
}
private fun visibleColumns(
    firstLine: Int,
    lastLine: Int,
    visibleLeft: Float,
    visibleRight: Float,
    layout: TextLayoutResult,
    index: CodeTextIndex,
    textMap: SelectionTextMap,
): Map<Int, IntRange> {
    if (visibleRight <= visibleLeft) return emptyMap()
    val layoutLength = layout.layoutInput.text.length
    if (layoutLength == 0) return emptyMap()
    val columns = mutableMapOf<Int, IntRange>()
    for (line in firstLine..lastLine) {
        val lineStart = renderedLineStart(index.lineStart(line), index.text.length, layoutLength, textMap)
        val visualLine = layout.getLineForOffset(lineStart)
        val lineLeft = layout.getLineLeft(visualLine)
        val lineRight = layout.getLineRight(visualLine)
        val lineVisibleLeft = maxOf(lineLeft, visibleLeft)
        val lineVisibleRight = minOf(lineRight, visibleRight)
        if (lineVisibleLeft >= lineVisibleRight) continue
        val lineY = (layout.getLineTop(visualLine) + layout.getLineBottom(visualLine)) / 2f
        val startCopy = textMap.copyOffsetForRenderedOffset(
            layout.getOffsetForPosition(Offset(lineVisibleLeft, lineY)),
        ).coerceIn(0, index.text.length)
        val endCopy = textMap.copyOffsetForRenderedOffset(
            layout.getOffsetForPosition(Offset(lineVisibleRight, lineY)),
        ).coerceIn(0, index.text.length)
        val lineStartCopy = index.lineStart(line)
        val startColumn = (startCopy - lineStartCopy).coerceIn(0, index.lineLength(line))
        val endColumn = (endCopy - lineStartCopy).coerceIn(0, index.lineLength(line))
        val lastColumn = (endColumn - 1).coerceAtLeast(startColumn)
        columns[line] = startColumn..lastColumn
    }
    return columns
}

private fun renderedLineStart(copyOffset: Int, copyLength: Int, renderedLength: Int, textMap: SelectionTextMap): Int {
    if (copyOffset < copyLength) {
        val range = (copyOffset until copyLength).firstNotNullOfOrNull { offset -> textMap.renderedRangeForCopyRange(offset, offset + 1) }
        if (range != null) return range.first.coerceIn(0, renderedLength)
    }
    val range = if (copyLength > 0) textMap.renderedRangeForCopyRange(copyLength - 1, copyLength) else null
    return if (copyOffset >= copyLength && range != null) range.last.coerceIn(0, renderedLength) else renderedLength
}

internal data class ViewportContentInset(val left: Float = 0f, val top: Float = 0f, val right: Float = 0f, val bottom: Float = 0f) {
    companion object { val Zero = ViewportContentInset() }
}
internal data class TextContentTransform(
    val layoutBounds: SelectionRect, val textWidthPx: Float, val textHeightPx: Float,
    val verticalScrollPx: Float, val horizontalScrollPx: Float, val wrapped: Boolean, val contentInset: ViewportContentInset,
) {
    fun hostToText(point: SelectionPoint): SelectionPoint = SelectionPoint(
        (point.x - layoutBounds.left).coerceIn(0f, maxOf(0f, textWidthPx)),
        (point.y - layoutBounds.top).coerceIn(0f, maxOf(0f, textHeightPx)),
    )
}
internal interface TextGeometryProbe {
    val widthPx: Float
    val heightPx: Float
    fun renderedOffsetAt(localPoint: SelectionPoint): Int
}
internal class LayoutTextGeometryProbe(val layout: TextLayoutResult) : TextGeometryProbe {
    override val widthPx: Float get() = layout.size.width.toFloat()
    override val heightPx: Float get() = layout.size.height.toFloat()
    override fun renderedOffsetAt(localPoint: SelectionPoint): Int = layout.getOffsetForPosition(Offset(localPoint.x, localPoint.y))
}
internal data class AxisGeometry(
    val axis: GeometryAxis, val scrollable: Boolean, val offsetPx: Float, val maxValuePx: Float,
    val viewportSizePx: Float, val contentSizePx: Float, val canScrollNegative: Boolean, val canScrollPositive: Boolean,
) {
    fun canScroll(deltaPx: Float): Boolean = when {
        deltaPx > 0f -> canScrollPositive
        deltaPx < 0f -> canScrollNegative
        else -> false
    }
}
internal data class OuterScrollGeometry(
    val offsetPx: Float, val viewportSizePx: Float, val canScrollUp: Boolean, val canScrollDown: Boolean,
)
internal data class BlockGeometry(
    val block: SelectionBlock, val layoutBounds: SelectionRect?, val visibleRect: SelectionRect?,
    val contentTransform: TextContentTransform?, val textMap: SelectionTextMap, val copyLength: Int, val probe: TextGeometryProbe?,
    val lineHeightPx: Float, val containerKey: String?, val textIndex: CodeTextIndex = CodeTextIndex(block.text),
) {
    val blockKey: String get() = block.key
}
internal data class ContainerMember(val blockKey: String, val lineHeightPx: Float, val visible: Boolean, val viewport: CodeViewport)
internal data class ContainerGeometry(
    val key: String, val kind: SelectionContainerKind, val selectionViewportKey: String?, val layoutBounds: SelectionRect?,
    val clipRect: SelectionRect?, val contentRect: SelectionRect?, val vertical: AxisGeometry?, val horizontal: AxisGeometry?,
    val wrap: Boolean, val members: List<ContainerMember>, val registrationOrder: Int,
) {
    val scrollable: Boolean get() = vertical?.scrollable == true || horizontal?.scrollable == true
    fun canScroll(axis: GeometryAxis, deltaPx: Float): Boolean = when (axis) {
        GeometryAxis.VERTICAL -> vertical?.canScroll(deltaPx) == true
        GeometryAxis.HORIZONTAL -> horizontal?.canScroll(deltaPx) == true
    }
}
internal data class GeometrySnapshot(
    val hostViewport: SelectionRect, val outerListViewport: SelectionRect?, val outerScroll: OuterScrollGeometry?,
    val occlusionRects: List<SelectionRect>, val blocks: List<BlockGeometry>, val containers: List<ContainerGeometry>,
) {
    private val blocksByKey by lazy { blocks.associateBy { it.blockKey } }
    private val containersByKey by lazy { containers.associateBy { it.key } }
    val visibleBlocks: List<VisibleSelectionBlock> by lazy {
        blocks.mapNotNull { geometry ->
            val layout = geometry.layoutBounds ?: return@mapNotNull null
            val visible = geometry.visibleRect?.takeIf { it.width > 0f && it.height > 0f } ?: return@mapNotNull null
            val container = geometry.containerKey?.let(containersByKey::get)
            val member = container?.members?.firstOrNull { it.blockKey == geometry.blockKey }
            val copyBounds = visibleCopyBounds(geometry.block, geometry.textIndex, member?.viewport)
            VisibleSelectionBlock(
                geometry.block,
                layout,
                visible,
                copyBounds.start,
                copyBounds.end,
                memberPressBounds(geometry, visible, container),
            )
        }
    }
    private val visibleBlocksByKey by lazy { visibleBlocks.associateBy { it.block.key } }
    fun visibleBlock(blockKey: String): VisibleSelectionBlock? = visibleBlocksByKey[blockKey]
    fun block(blockKey: String): BlockGeometry? = blocksByKey[blockKey]
    fun container(key: String): ContainerGeometry? = containersByKey[key]
    fun outerContainer(): ContainerGeometry? = containersByKey[OUTER_LIST_CONTAINER_KEY] ?: containers.firstOrNull { it.kind == SelectionContainerKind.OUTER_LIST }
    fun memberBlocks(containerKey: String): List<SelectionBlock> =
        container(containerKey)?.members?.mapNotNull { member -> blocksByKey[member.blockKey]?.block }.orEmpty()
}
internal data class TextPosition(val copyOffset: Int, val renderedOffset: Int)
internal fun mapPointToText(snapshot: GeometrySnapshot, blockKey: String, point: SelectionPoint): TextPosition? {
    val geometry = snapshot.block(blockKey) ?: return null
    val visible = geometry.visibleRect ?: return null
    if (visible.width <= 0f || visible.height <= 0f || !visible.containsPoint(point)) return null
    val probe = geometry.probe ?: return null
    val transform = geometry.contentTransform ?: return null
    val renderedLength = geometry.textMap.renderedLength.coerceAtLeast(0)
    val visibleBlock = snapshot.visibleBlock(blockKey)
    val rawY = point.y - transform.layoutBounds.top
    if (rawY <= 0f) {
        val start = visibleBlock?.visibleStartOffset?.coerceIn(0, geometry.copyLength) ?: 0
        return TextPosition(start, renderedOffsetForCopyOffset(geometry.textMap, start, renderedLength))
    }
    if (rawY >= maxOf(0f, transform.textHeightPx)) {
        val end = visibleBlock?.visibleEndOffset?.coerceIn(0, geometry.copyLength) ?: geometry.copyLength
        return TextPosition(end, renderedLength)
    }
    val rendered = probe.renderedOffsetAt(transform.hostToText(point)).coerceIn(0, renderedLength)
    return TextPosition(geometry.textMap.copyOffsetForRenderedOffset(rendered).coerceIn(0, geometry.copyLength), rendered)
}
private fun memberPressBounds(geometry: BlockGeometry, visible: SelectionRect, container: ContainerGeometry?): SelectionRect {
    val clip = container?.clipRect ?: return visible
    if (container.kind != SelectionContainerKind.CODE_BLOCK && container.kind != SelectionContainerKind.TOOL_OUTPUT) {
        return visible
    }
    val visibleMembers = container.members.filter { it.visible }
    val first = visibleMembers.firstOrNull()?.blockKey == geometry.blockKey
    val last = visibleMembers.lastOrNull()?.blockKey == geometry.blockKey
    if (!first && !last) return visible
    val top = if (first) minOf(visible.top, clip.top) else visible.top
    val bottom = if (last) maxOf(visible.bottom, clip.bottom) else visible.bottom
    if (top == visible.top && bottom == visible.bottom) return visible
    return SelectionRect(minOf(visible.left, clip.left), top, maxOf(visible.right, clip.right), bottom)
}
internal fun clipRangesToViewport(ranges: List<IntRange>, index: CodeTextIndex, viewport: CodeViewport): List<IntRange> {
    if (viewport.firstVisibleLine > viewport.lastVisibleLine || index.lineCount == 0) return emptyList()
    val firstLine = viewport.firstVisibleLine.coerceIn(0, index.lineCount - 1)
    val lastLine = viewport.lastVisibleLine.coerceIn(firstLine, index.lineCount - 1)
    val clipped = mutableListOf<IntRange>()
    for (range in ranges) {
        val rangeStart = minOf(range.first, range.last)
        val rangeEnd = maxOf(range.first, range.last)
        for (line in firstLine..lastLine) {
            val lineStart = index.lineStart(line)
            val length = index.lineLength(line)
            val visible = visibleLineInterval(viewport, line, length)
            val start = lineStart + visible.first.coerceIn(0, length)
            val end = lineStart + visible.last.coerceIn(visible.first.coerceIn(0, length), length)
            val segmentStart = maxOf(rangeStart, start)
            val segmentEnd = minOf(rangeEnd, end)
            when {
                segmentStart < segmentEnd -> clipped += segmentStart..segmentEnd
                rangeStart == rangeEnd && rangeStart in start..end -> clipped += rangeStart..rangeStart
            }
        }
    }
    return clipped
}
internal data class HighlightSpan(val start: Int, val end: Int, val emptyLine: Boolean)
internal data class BlockHighlight(val clip: SelectionRect, val spans: List<HighlightSpan>)
internal fun BlockGeometry.localClipRect(): SelectionRect? = localClipRect(0f)
internal fun BlockGeometry.localClipRect(barWidth: Float): SelectionRect? {
    val visible = visibleRect ?: return null
    val bounds = layoutBounds ?: return null
    if (bounds.width <= 0f || bounds.height <= 0f) return null
    val left = (visible.left - bounds.left).coerceIn(0f, bounds.width)
    val top = (visible.top - bounds.top).coerceIn(0f, bounds.height)
    val clippedRight = (visible.right - bounds.left).coerceIn(left, bounds.width)
    val right = if (clippedRight >= bounds.width) maxOf(clippedRight, barWidth.coerceAtLeast(0f)) else clippedRight
    val bottom = (visible.bottom - bounds.top).coerceIn(top, bounds.height)
    if (right <= left || bottom <= top) return null
    return SelectionRect(left, top, right, bottom)
}
internal fun mapHighlightSpans(ranges: List<IntRange>, textMap: SelectionTextMap, renderedLength: Int): List<HighlightSpan> {
    val length = renderedLength.coerceAtLeast(0)
    return ranges.mapNotNull { range ->
        val rendered = textMap.renderedRangeForCopyRange(range.first, range.last)
        if (rendered == null) {
            if (range.first == range.last) {
                val position = renderedOffsetForCopyOffset(textMap, range.first, length)
                HighlightSpan(position, position, true)
            } else {
                null
            }
        } else {
            val start = rendered.first.coerceIn(0, length)
            val end = rendered.last.coerceIn(0, length)
            HighlightSpan(start, end, start == end)
        }
    }
}
private fun renderedOffsetForCopyOffset(textMap: SelectionTextMap, copyOffset: Int, renderedLength: Int): Int {
    if (renderedLength <= 0) return 0
    val target = copyOffset.coerceAtLeast(0)
    var low = 0
    var high = renderedLength
    while (low < high) {
        val mid = (low + high) / 2
        if (textMap.copyOffsetForRenderedOffset(mid) < target) low = mid + 1 else high = mid
    }
    return low.coerceIn(0, renderedLength)
}
internal fun blockHighlight(snapshot: GeometrySnapshot, blockKey: String, ranges: List<IntRange>, renderedLength: Int): BlockHighlight? =
    blockHighlight(snapshot, blockKey, ranges, renderedLength, 0f)
internal fun blockHighlight(snapshot: GeometrySnapshot, blockKey: String, ranges: List<IntRange>, renderedLength: Int, barWidth: Float): BlockHighlight? {
    val geometry = snapshot.block(blockKey) ?: return null
    val clip = geometry.localClipRect(barWidth) ?: return null
    val copyRanges = highlightCopyRanges(snapshot, geometry, ranges)
    return BlockHighlight(clip, mapHighlightSpans(copyRanges, geometry.textMap, renderedLength))
}
private fun highlightCopyRanges(snapshot: GeometrySnapshot, geometry: BlockGeometry, ranges: List<IntRange>): List<IntRange> {
    val containerKey = geometry.containerKey ?: return ranges
    val member = snapshot.container(containerKey)?.members?.firstOrNull { it.blockKey == geometry.blockKey } ?: return emptyList()
    if (!member.visible) return emptyList()
    return clipRangesToViewport(ranges, geometry.textIndex, member.viewport)
}
internal data class OuterListGeometryInput(
    val coordinates: LayoutCoordinates?, val offsetPx: Float, val viewportSizePx: Float,
    val canScrollUp: Boolean, val canScrollDown: Boolean,
)
internal data class BlockGeometryInput(
    val block: SelectionBlock, val coordinates: LayoutCoordinates?, val probe: TextGeometryProbe?, val layout: TextLayoutResult?,
    val lineHeightPx: Float = DEFAULT_LINE_HEIGHT_PX, val viewportKey: String? = null,
)
internal data class ContainerGeometryInput(
    val key: String, val kind: SelectionContainerKind, val selectionViewportKey: String? = null, val coordinates: LayoutCoordinates?,
    val verticalScrollState: ScrollState? = null, val horizontalScrollState: ScrollState? = null,
    val contentInset: ViewportContentInset = ViewportContentInset.Zero, val wrap: Boolean = true, val registrationOrder: Int = 0,
)
internal interface GeometrySource {
    val hostViewport: SelectionRect
    val outerList: OuterListGeometryInput?
    val wheelRegion: SelectionRect?
    fun blocks(): List<BlockGeometryInput>
    fun containers(): List<ContainerGeometryInput>
    fun occlusionRects(): List<SelectionRect>
    fun boundsInHost(coordinates: LayoutCoordinates): SelectionRect?
    fun textIndex(block: SelectionBlock): CodeTextIndex? = null
}
internal fun buildGeometrySnapshot(source: GeometrySource, document: SelectionDocument): GeometrySnapshot {
    val host = source.hostViewport
    val outerInput = source.outerList
    val outerLayout = liveHostRect(source, outerInput?.coordinates)
    val outerViewport = outerLayout?.intersect(host)
    val outerContainer = outerInput?.let { outerGeometry(it, outerLayout, outerViewport) }
    val containerInputs = source.containers()
    val containerInputsByKey = containerInputs.associateBy { it.key }
    val builtContainers = containerInputs.map { buildContainerGeometry(it, host, outerViewport, source.wheelRegion, source) }
    val containersWithOuter = if (outerContainer != null && builtContainers.none { it.kind == SelectionContainerKind.OUTER_LIST }) {
        listOf(outerContainer) + builtContainers
    } else {
        builtContainers
    }
    val memberContainers = containersWithOuter.filter { it.kind == SelectionContainerKind.TOOL_OUTPUT || it.kind == SelectionContainerKind.CODE_BLOCK }
    val memberContainersByViewportKey = LinkedHashMap<String, ContainerGeometry>()
    memberContainers.forEach { container ->
        memberContainersByViewportKey.putIfAbsent(container.selectionViewportKey ?: container.key, container)
    }
    val inputByKey = LinkedHashMap<String, BlockGeometryInput>()
    source.blocks().forEach { inputByKey[it.block.key] = it }
    val orderedKeys = document.blocks.map { it.key }.filter { inputByKey.containsKey(it) }
    val blockGeometries = orderedKeys.mapNotNull { key ->
        val input = inputByKey[key] ?: return@mapNotNull null
        val block = document.block(key) ?: return@mapNotNull null
        val layoutBounds = liveHostRect(source, input.coordinates)
        val memberContainer = input.viewportKey?.let(memberContainersByViewportKey::get)
        val clipRect = if (layoutBounds == null) {
            null
        } else {
            val outerClipped = outerViewport?.let { layoutBounds.intersect(host)?.intersect(it) }
            if (input.viewportKey == null || memberContainer == null) outerClipped
            else outerClipped?.let { clipped -> memberContainer?.clipRect?.let { clipped.intersect(it) } }
        }
        val probe = input.probe
        val textWidth = probe?.widthPx?.takeIf { it > 0f }
            ?: input.layout?.size?.width?.toFloat()?.takeIf { it > 0f } ?: layoutBounds?.width?.takeIf { it > 0f } ?: 0f
        val textHeight = probe?.heightPx?.takeIf { it > 0f }
            ?: input.layout?.size?.height?.toFloat()?.takeIf { it > 0f } ?: layoutBounds?.height?.takeIf { it > 0f } ?: 0f
        val containerInput = memberContainer?.let { containerInputsByKey[it.key] }
        val transform = layoutBounds?.let {
            TextContentTransform(
                it, textWidth, textHeight, memberContainer?.vertical?.offsetPx ?: 0f, memberContainer?.horizontal?.offsetPx ?: 0f,
                memberContainer?.wrap ?: true, containerInput?.contentInset ?: ViewportContentInset.Zero,
            )
        }
        val textIndex = source.textIndex(block) ?: CodeTextIndex(block.text)
        BlockGeometry(block, layoutBounds, clipRect, transform, block.textMap, block.text.length, probe, input.lineHeightPx, memberContainer?.key, textIndex)
    }
    val layoutsByKey = orderedKeys.associateWith { inputByKey[it]?.layout }
    val geometryByKey = blockGeometries.associateBy { it.blockKey }
    val orderedInputs = orderedKeys.mapNotNull { inputByKey[it] }
    val inputsByViewportKey = orderedInputs.filter { it.viewportKey != null }.groupBy { it.viewportKey }
    val containers = containersWithOuter.map { container ->
        if (container.kind == SelectionContainerKind.OUTER_LIST) {
            container
        } else {
            val memberKey = container.selectionViewportKey ?: container.key
            container.copy(members = inputsByViewportKey[memberKey].orEmpty().map { input ->
                val geometry = geometryByKey[input.block.key]
                val visible = geometry?.visibleRect != null
                val viewport = if (geometry == null || !visible) CodeViewport(0, -1) else memberViewport(geometry, layoutsByKey[input.block.key], container)
                ContainerMember(input.block.key, geometry?.lineHeightPx ?: input.lineHeightPx, visible, viewport)
            })
        }
    }
    val occlusions = source.occlusionRects().mapNotNull { it.intersect(host) }.filter { it.width > 0f && it.height > 0f }
    return GeometrySnapshot(
        host, outerViewport,
        outerInput?.let { OuterScrollGeometry(it.offsetPx, it.viewportSizePx, it.canScrollUp, it.canScrollDown) },
        occlusions, blockGeometries, containers,
    )
}
private fun liveHostRect(source: GeometrySource, coordinates: LayoutCoordinates?): SelectionRect? {
    if (coordinates == null || !coordinates.isAttached) return null
    return source.boundsInHost(coordinates)?.takeIf { it.width > 0f && it.height > 0f }
}
private fun axisGeometry(axis: GeometryAxis, state: ScrollState, viewportSize: Float): AxisGeometry {
    val max = state.maxValue.toFloat()
    return AxisGeometry(axis, max > 0f, state.value.toFloat(), max, viewportSize, viewportSize + max, state.value > 0, state.value < state.maxValue)
}
// Synthetic outer container exposes capability flags only; consumers must use outerScroll/canScroll flags, not synthetic max/content sizes.
private fun outerGeometry(outer: OuterListGeometryInput, layoutBounds: SelectionRect?, clipRect: SelectionRect?): ContainerGeometry =
    ContainerGeometry(
        OUTER_LIST_CONTAINER_KEY, SelectionContainerKind.OUTER_LIST, null, layoutBounds, clipRect, layoutBounds,
        AxisGeometry(GeometryAxis.VERTICAL, outer.canScrollUp || outer.canScrollDown, outer.offsetPx, 0f, outer.viewportSizePx, outer.viewportSizePx, outer.canScrollUp, outer.canScrollDown),
        null, true, emptyList(), -1,
    )
private fun buildContainerGeometry(
    input: ContainerGeometryInput, host: SelectionRect, outerViewport: SelectionRect?, wheelRegion: SelectionRect?, source: GeometrySource,
): ContainerGeometry {
    val layout = liveHostRect(source, input.coordinates)
    val clip = when (input.kind) {
        SelectionContainerKind.OUTER_LIST -> outerViewport
        SelectionContainerKind.TOOL_OUTPUT, SelectionContainerKind.CODE_BLOCK -> outerViewport?.let { outer -> layout?.intersect(host)?.intersect(outer) }
        SelectionContainerKind.COMPOSER -> {
            val base = if (wheelRegion != null) layout?.intersect(wheelRegion) else layout
            if (outerViewport != null && layout != null && layout.top < outerViewport.bottom) base?.intersect(outerViewport) else base
        }
        SelectionContainerKind.QUEUED_PROMPTS, SelectionContainerKind.ELICITATION ->
            if (wheelRegion != null) layout?.intersect(wheelRegion) else layout
    }
    val contentRect = layout?.let {
        SelectionRect(it.left + input.contentInset.left, it.top + input.contentInset.top, it.right - input.contentInset.right, it.bottom - input.contentInset.bottom)
            .takeIf { rect -> rect.width > 0f && rect.height > 0f }
    }
    val width = layout?.width ?: 0f
    val height = layout?.height ?: 0f
    return ContainerGeometry(
        input.key, input.kind, input.selectionViewportKey, layout, clip, contentRect,
        input.verticalScrollState?.let { axisGeometry(GeometryAxis.VERTICAL, it, height) },
        if (!input.wrap && input.horizontalScrollState != null) axisGeometry(GeometryAxis.HORIZONTAL, input.horizontalScrollState, width) else null,
        input.wrap, emptyList(), input.registrationOrder,
    )
}
private fun memberViewport(geometry: BlockGeometry, layout: TextLayoutResult?, container: ContainerGeometry): CodeViewport {
    val transform = geometry.contentTransform ?: return CodeViewport(0, -1)
    val visible = geometry.visibleRect ?: return CodeViewport(0, -1)
    val bounds = transform.layoutBounds
    if (bounds.width <= 0f || bounds.height <= 0f) return CodeViewport(0, -1)
    val index = geometry.textIndex
    val localTop = (visible.top - bounds.top).coerceIn(0f, maxOf(0f, transform.textHeightPx))
    val localBottom = (visible.bottom - bounds.top).coerceIn(localTop, maxOf(0f, transform.textHeightPx))
    if (localBottom <= localTop) return CodeViewport(0, -1)
    val lines = if (layout != null) {
        if (layout.lineCount == 0) return CodeViewport(0, -1)
        val firstVisual = layout.getLineForVerticalPosition(localTop).coerceIn(0, layout.lineCount - 1)
        val lastVisual = layout.getLineForVerticalPosition((localBottom - 0.5f).coerceAtLeast(localTop)).coerceIn(0, layout.lineCount - 1)
        memberVisibleLines(
            layout.getLineStart(firstVisual), layout.getLineStart(lastVisual), layout.getLineEnd(lastVisual),
            layout.layoutInput.text.length, geometry.textMap, index,
        )
    } else {
        val lineHeight = geometry.lineHeightPx.takeIf { it.isFinite() && it > 0f } ?: DEFAULT_LINE_HEIGHT_PX
        val first = (localTop / lineHeight).toInt().coerceIn(0, (index.lineCount - 1).coerceAtLeast(0))
        val last = if (index.lineCount == 0) first else ((localBottom - 0.5f).coerceAtLeast(localTop) / lineHeight).toInt().coerceIn(first, index.lineCount - 1)
        CodeViewport(first, last)
    }
    if (container.horizontal == null || container.wrap || lines.firstVisibleLine > lines.lastVisibleLine) return lines
    val textWidth = maxOf(0f, transform.textWidthPx)
    val localLeft = (visible.left - bounds.left).coerceIn(0f, textWidth)
    val localRight = (visible.right - bounds.left).coerceIn(localLeft, textWidth)
    val columns = if (layout != null) {
        visibleColumns(lines.firstVisibleLine, lines.lastVisibleLine, localLeft, localRight, layout, index, geometry.textMap)
    } else {
        probeColumns(geometry, lines, localLeft, localRight, index)
    }
    val completedColumns = columns + (lines.firstVisibleLine..lines.lastVisibleLine)
        .filterNot(columns::containsKey).associateWith { line -> index.lineLength(line).let { it..it } }
    return lines.copy(visibleColumnsByLine = completedColumns)
}
private fun probeColumns(geometry: BlockGeometry, lines: CodeViewport, visibleLeft: Float, visibleRight: Float, index: CodeTextIndex): Map<Int, IntRange> {
    val probe = geometry.probe ?: return emptyMap()
    if (visibleRight <= visibleLeft) return emptyMap()
    val lineHeight = geometry.lineHeightPx.takeIf { it.isFinite() && it > 0f } ?: DEFAULT_LINE_HEIGHT_PX
    val columns = mutableMapOf<Int, IntRange>()
    for (line in lines.firstVisibleLine..lines.lastVisibleLine) {
        val y = (line * lineHeight + lineHeight / 2f).coerceIn(0f, maxOf(0f, probe.heightPx - 0.5f))
        val left = probe.renderedOffsetAt(SelectionPoint(visibleLeft, y)).coerceIn(0, geometry.textMap.renderedLength)
        val right = probe.renderedOffsetAt(SelectionPoint(visibleRight, y)).coerceIn(0, geometry.textMap.renderedLength)
        val copyLeft = geometry.textMap.copyOffsetForRenderedOffset(left).coerceIn(0, geometry.copyLength)
        val copyRight = geometry.textMap.copyOffsetForRenderedOffset(right).coerceIn(0, geometry.copyLength)
        val lineStart = index.lineStart(line)
        val lineLength = index.lineLength(line)
        val startColumn = (copyLeft - lineStart).coerceIn(0, lineLength)
        val endColumn = (copyRight - lineStart).coerceIn(0, lineLength)
        if (endColumn > startColumn) columns[line] = startColumn..(endColumn - 1)
    }
    return columns
}

internal fun DrawScope.drawHighlightSpan(
    textLayout: TextLayoutResult, start: Int, end: Int, drawEmptyLine: Boolean, color: Color, barWidth: Float,
) {
    when {
        start < end -> drawPath(textLayout.getPathForRange(start, end), color)
        drawEmptyLine -> drawEmptyLineHighlight(textLayout, start, color, barWidth)
    }
}

internal fun DrawScope.drawEmptyLineHighlight(
    textLayout: TextLayoutResult, offset: Int, color: Color, barWidth: Float,
) {
    if (textLayout.lineCount == 0) return
    val length = textLayout.layoutInput.text.length
    val safeOffset = offset.coerceIn(0, length)
    val line = textLayout.getLineForOffset(safeOffset)
    val top = textLayout.getLineTop(line)
    val bottom = textLayout.getLineBottom(line)
    if (bottom <= top) return
    val left = textLayout.getLineLeft(line)
    val width = maxOf(textLayout.getLineRight(line) - left, barWidth)
    val clipRight = maxOf(size.width, barWidth)
    val right = minOf(left + width, clipRight)
    if (right <= left) return
    drawRect(color, topLeft = Offset(left, top), size = Size(right - left, bottom - top))
}
