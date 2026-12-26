package org.deveco.code.session.ui.selection

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.IntSize
import com.agentclientprotocol.model.ToolCallLocation
import com.agentclientprotocol.model.ToolCallStatus
import com.agentclientprotocol.model.ToolKind
import kotlinx.serialization.json.JsonElement
import org.deveco.code.session.model.conversation.AssistantContentState
import org.deveco.code.session.model.conversation.ConversationInput
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.ConversationRow
import org.deveco.code.session.model.conversation.SystemRole
import org.deveco.code.session.model.conversation.ToolItem
import org.deveco.code.session.model.conversation.conversationRows
import org.deveco.code.session.model.conversation.groupMessages
import org.deveco.code.session.model.prompt.Prompt
import org.deveco.code.session.model.prompt.PromptPart
import org.deveco.code.session.model.prompt.pathToPromptUri
import org.deveco.code.session.panel.ChangeEntry
import org.deveco.code.session.panel.ChangeStatus
import org.deveco.code.session.ui.markdown.MarkdownBlockNode
import org.deveco.code.session.ui.markdown.MarkdownDocumentParser
import org.deveco.code.session.ui.markdown.MarkdownInlineNode
import org.deveco.code.session.ui.messages.parseMarkdownDocumentBlocks
import org.deveco.code.session.ui.messages.tool.ToolItemTestFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

internal fun userItem(
    id: String, text: String, attachments: List<PromptPart> = emptyList(), fileRefs: List<Pair<String, IntRange?>> = emptyList(), internalOnly: Boolean = false,
): ConversationItem.User {
    val parts = listOf(PromptPart.Text(text)) + attachments +
        fileRefs.map { (path, range) -> PromptPart.ResourceLink(uri = pathToPromptUri(path, range), name = path.substringAfterLast('/')) }
    return ConversationItem.user(input = ConversationInput.fromPrompt(id, Prompt(parts = parts), createdAt = 0), internalOnly = internalOnly)
}
internal fun agentItem(id: String, text: String, state: AssistantContentState = AssistantContentState.Completed) = ConversationItem.agent(id, text, state)
internal fun thoughtItem(id: String, text: String, state: AssistantContentState = AssistantContentState.Completed) = ConversationItem.thought(id, text, state)
internal fun systemItem(id: String, title: String, text: String, internalOnly: Boolean = false, creditExhausted: Boolean = false, role: SystemRole = SystemRole.NOTICE) =
    ConversationItem.system(id, title, text, internalOnly = internalOnly, creditExhausted = creditExhausted, role = role)
internal fun toolItem(
    id: String = "tool-1", name: String? = null, title: String = "tool", text: String = "output", kind: ToolKind? = null,
    status: ToolCallStatus? = ToolCallStatus.COMPLETED, locations: List<ToolCallLocation> = emptyList(), rawInput: JsonElement? = null, rawOutput: JsonElement? = null,
): ToolItem = ToolItemTestFactory.create(id = id, title = title, text = text, kind = kind, status = status, locations = locations, rawInput = rawInput, rawOutput = rawOutput, name = name)
internal fun rowsOf(items: List<ConversationItem>): List<ConversationRow> = conversationRows(groupMessages(items))
internal fun documentOf(
    vararg items: ConversationItem, options: SelectionBuildOptions = SelectionBuildOptions(), cache: SelectionDocumentCache? = null,
    parse: (text: String, streaming: Boolean) -> List<MarkdownBlockNode> = ::parseMarkdownDocumentBlocks,
): SelectionDocument = documentOf(items.toList(), options, cache, parse)
internal fun documentOf(
    items: List<ConversationItem>, options: SelectionBuildOptions = SelectionBuildOptions(), cache: SelectionDocumentCache? = null,
    parse: (text: String, streaming: Boolean) -> List<MarkdownBlockNode> = ::parseMarkdownDocumentBlocks,
): SelectionDocument = buildSelectionDocument(rowsOf(items), options, cache, parse)
internal fun block(
    key: String, text: String, kind: SelectionBlockKind = SelectionBlockKind.TEXT, messageId: String = "m", join: SelectionJoin = SelectionJoin.BLOCK,
    tableCell: TableCellPos? = null, inlineGroup: String? = null, textMap: SelectionTextMap = SelectionTextMap.identity(text.length),
    granularity: SelectionGranularity = SelectionGranularity.CHARACTER,
): SelectionBlock = when (kind) {
    SelectionBlockKind.ATOM -> SelectionBlock.atom(key, messageId, text, join, inlineGroup)
    SelectionBlockKind.CODE -> SelectionBlock.code(key, messageId, text, join, inlineGroup)
    SelectionBlockKind.TEXT -> SelectionBlock.text(key, messageId, text, join, tableCell, inlineGroup, textMap)
}.copy(granularity = granularity)
internal fun rowBlock(
    key: String, text: String, kind: SelectionBlockKind = SelectionBlockKind.TEXT, messageId: String = "m", join: SelectionJoin = SelectionJoin.BLOCK,
): SelectionBlock = block(key, text, kind = kind, messageId = messageId, join = join, granularity = SelectionGranularity.ROW)
internal fun SelectionDocument.endpoint(key: String, offset: Int): SelectionEndpoint {
    val block = block(key) ?: error("missing block $key")
    return if (block.kind == SelectionBlockKind.ATOM) SelectionEndpoint(block.messageId, key, 0, atomic = true) else SelectionEndpoint(block.messageId, key, offset, atomic = false)
}
internal fun SelectionDocument.copyRange(aKey: String, aOffset: Int, fKey: String, fOffset: Int): String =
    normalizeRange(endpoint(aKey, aOffset), endpoint(fKey, fOffset))?.let(::serializeSelection) ?: ""
internal fun SelectionDocument.copyAll(): String = if (blocks.isEmpty()) "" else copyRange(blocks.first().key, 0, blocks.last().key, blocks.last().text.length)
internal fun cardOptions(
    rows: List<ConversationRow> = emptyList(), expandedTools: Map<String, Boolean> = emptyMap(),
    expandedThoughts: Map<String, Boolean> = emptyMap(), cardInputs: SelectionCardInputs = SelectionCardInputs(),
): SelectionBuildOptions = SelectionBuildOptions(
    expandedTools = rows.filterIsInstance<ConversationRow.Process>().associate { (it.activityRowId ?: it.id) to true } + expandedTools,
    expandedThoughts = expandedThoughts, cardInputs = cardInputs,
)
internal fun changeEntry(path: String, additions: Int = 1, deletions: Int = 0, status: ChangeStatus = ChangeStatus.MODIFIED): ChangeEntry =
    ChangeEntry(
        path = path,
        status = status,
        additions = additions,
        deletions = deletions,
        beforeText = "",
        afterText = "",
        hasFullSnapshot = true,
        beforeExists = status != ChangeStatus.ADDED,
        afterExists = status != ChangeStatus.DELETED,
        ledgerManaged = true,
        ledgerReversible = true,
    )
internal fun goldenMarkdown(): String =
    "# Head\n\nPara \$x+1\$ and [Main.kt](/repo/src/Main.kt)\n\n- item\n  - child\n- [x] task\n\n> [!NOTE]\n> Alert body\n\n" +
        "| A |  |\n| --- | --- |\n| 1 |  |\n\nTerm\n: Definition\n\n<details>\n<summary>Sum</summary>\n\nHidden body\n</details>\n\n" +
        "<details>\n\nEmpty summary body\n</details>\n\n\$\$\nx^2\n\$\$\n\n![alt](/repo/pic.png)\n\n```kt\ncode()\n```\n\n" +
        "<div>Hello <b>world</b></div>\n\nText[^1]\n\n[^1]: Note content\n\n---"
internal fun markdownInlines(markdown: String): List<MarkdownInlineNode> = (MarkdownDocumentParser.parse(markdown).single() as MarkdownBlockNode.Paragraph).inlines
internal class CountingParse {
    var calls = 0
    fun parse(text: String, streaming: Boolean): List<MarkdownBlockNode> = parseMarkdownDocumentBlocks(text, streaming).also { calls += 1 }
}
internal data class AutoScrollEvent(val source: ScrollSource, val direction: ScrollDirection, val innerKey: String?)
internal class FakeAutoScrollHost(
    var key: String = "code", var text: String = "", var scrollable: Boolean = false, var scrollOffset: Float = 0f, var scrollMax: Float = 0f,
    var bounds: SelectionRect = SelectionRect(0f, 0f, 400f, 300f), var lineHeightPx: Float = 20f, var visibleLineCount: Int = 3,
    var canScrollUp: Boolean = false, var canScrollDown: Boolean = true, private val memberLineHeights: List<Float> = emptyList(),
    var outerBounds: SelectionRect = bounds,
) : AutoScrollHost {
    val scrollCalls = mutableListOf<Pair<String, Float>>()
    val outerScrollCalls = mutableListOf<Float>()
    val events = mutableListOf<AutoScrollEvent>()
    var onScrolled: ((ScrollSource, ScrollDirection, String?, SelectionPoint) -> Unit)? = null
    var value = 0
    var acquires = 0
    var releases = 0
    override fun geometrySnapshot(): GeometrySnapshot {
        val members = if (memberLineHeights.isNotEmpty()) {
            memberLineHeights.mapIndexed { index, height -> ContainerMember("$key-$index", height, true, CodeViewport(0, 1)) }
        } else {
            val count = CodeTextIndex(text).lineCount
            val first = (scrollOffset / lineHeightPx).toInt().coerceIn(0, count - 1)
            val last = (first + visibleLineCount - 1).coerceAtMost(count - 1)
            listOf(ContainerMember(key, lineHeightPx, true, CodeViewport(first, last)))
        }
        val vertical = AxisGeometry(
            GeometryAxis.VERTICAL, scrollable, scrollOffset, scrollMax, bounds.height, bounds.height + scrollMax,
            canScrollNegative = scrollable && scrollOffset > 0f, canScrollPositive = scrollable && scrollOffset < scrollMax,
        )
        val container = ContainerGeometry(key, SelectionContainerKind.CODE_BLOCK, key, bounds, bounds.intersect(outerBounds), bounds, vertical, null, true, members, 0)
        return GeometrySnapshot(
            hostViewport = outerBounds, outerListViewport = outerBounds,
            outerScroll = OuterScrollGeometry(0f, outerBounds.height, canScrollUp, canScrollDown),
            occlusionRects = emptyList(), blocks = emptyList(), containers = listOf(container),
        )
    }
    override suspend fun scrollInnerBy(viewportKey: String, deltaPx: Float): Float {
        if (viewportKey != key) return 0f
        scrollCalls += viewportKey to deltaPx
        val before = scrollOffset
        scrollOffset = (scrollOffset + deltaPx).coerceIn(0f, scrollMax)
        return scrollOffset - before
    }
    override suspend fun scrollOuterBy(deltaPx: Float): Float {
        outerScrollCalls += deltaPx
        return deltaPx
    }
    override fun acquireAutoScrolling() {
        acquires += 1
        value += 1
    }
    override fun releaseAutoScrolling() {
        releases += 1
        value = (value - 1).coerceAtLeast(0)
    }
    override fun onAutoScrolled(source: ScrollSource, direction: ScrollDirection, key: String?, pointer: SelectionPoint) {
        events += AutoScrollEvent(source, direction, key)
        onScrolled?.invoke(source, direction, key, pointer)
    }
}
internal fun assertMapParity(expected: SelectionTextMap, actual: SelectionTextMap) {
    assertEquals(expected.renderedLength, actual.renderedLength)
    for (offset in 0..expected.renderedLength) assertEquals(expected.copyOffsetForRenderedOffset(offset), actual.copyOffsetForRenderedOffset(offset))
    val copyLength = expected.copyOffsetForRenderedOffset(expected.renderedLength)
    for (offset in 0..copyLength) assertEquals(expected.renderedRangeForCopyRange(0, offset), actual.renderedRangeForCopyRange(0, offset))
}
internal fun assertZeroLength(range: IntRange) = assertTrue(range.first == range.last)
internal fun scrollStateWithMax(value: Int, maxValue: Int): ScrollState = ScrollState(value).also { state ->
    ScrollState::class.java.getMethod("setMaxValue\$foundation", Int::class.javaPrimitiveType).invoke(state, maxValue)
}
internal class FakeTextProbe(override val widthPx: Float, override val heightPx: Float, private val hit: (SelectionPoint) -> Int) : TextGeometryProbe {
    override fun renderedOffsetAt(localPoint: SelectionPoint): Int = hit(localPoint)
}
internal class FakeGeometrySource(
    host: SelectionRect, override val outerList: OuterListGeometryInput? = null, override val wheelRegion: SelectionRect? = null,
    blocks: List<BlockGeometryInput> = emptyList(), containers: List<ContainerGeometryInput> = emptyList(),
    private val occlusions: List<SelectionRect> = emptyList(), private val boundsMap: Map<out Any?, SelectionRect> = emptyMap<Any?, SelectionRect>(),
) : GeometrySource {
    override val hostViewport: SelectionRect = host
    private val blockInputs = blocks
    private val containerInputs = containers
    override fun blocks(): List<BlockGeometryInput> = blockInputs
    override fun containers(): List<ContainerGeometryInput> = containerInputs
    override fun occlusionRects(): List<SelectionRect> = occlusions
    override fun boundsInHost(coordinates: LayoutCoordinates): SelectionRect? =
        boundsMap.entries.firstOrNull { it.key === coordinates || it.key == coordinates }?.value
}
internal fun registerTestOuterList(controller: HostConversationSelectionController, bounds: SelectionRect): LayoutCoordinates =
    FakeLayoutCoordinates(Rect(bounds.left, bounds.top, bounds.right, bounds.bottom)).also(controller::registerOuterListViewport)
internal fun registerTestScrollPort(
    controller: HostConversationSelectionController, token: Any, kind: SelectionContainerKind, bounds: SelectionRect,
    scrollState: ScrollState?, horizontalScrollState: ScrollState? = null, contentInset: ViewportContentInset = ViewportContentInset.Zero,
    wrap: Boolean = true, selectionViewportKey: String? = null,
): LayoutCoordinates = FakeLayoutCoordinates(Rect(bounds.left, bounds.top, bounds.right, bounds.bottom)).also { coordinates ->
    controller.registerScrollPort(token, kind, coordinates, scrollState, horizontalScrollState, { contentInset }, { wrap }, selectionViewportKey)
}
internal class FakeLayoutCoordinates(var bounds: Rect, var attached: Boolean = true) : LayoutCoordinates {
    override val size: IntSize get() = IntSize(bounds.width.toInt(), bounds.height.toInt())
    override val providedAlignmentLines: Set<AlignmentLine> = emptySet()
    override val parentLayoutCoordinates: LayoutCoordinates? = null
    override val parentCoordinates: LayoutCoordinates? = null
    override val isAttached: Boolean get() = attached
    override fun windowToLocal(relativeToWindow: Offset): Offset = relativeToWindow
    override fun localToWindow(relativeToLocal: Offset): Offset = relativeToLocal
    override fun localToRoot(relativeToLocal: Offset): Offset = relativeToLocal
    override fun localPositionOf(sourceCoordinates: LayoutCoordinates, relativeToSource: Offset): Offset = relativeToSource
    override fun localBoundingBoxOf(sourceCoordinates: LayoutCoordinates, clipBounds: Boolean): Rect = (sourceCoordinates as? FakeLayoutCoordinates)?.bounds ?: bounds
    override operator fun get(alignmentLine: AlignmentLine): Int = 0
}
internal class GeometryRig(
    val host: SelectionRect = SelectionRect(0f, 0f, 400f, 500f), val outer: SelectionRect = SelectionRect(0f, 0f, 400f, 480f),
    val wheelRegion: SelectionRect? = null, val occlusions: List<SelectionRect> = emptyList(),
) {
    val bounds = linkedMapOf<Any, SelectionRect>()
    val outerCoords = coords(outer)
    fun coords(rect: SelectionRect, attached: Boolean = true): FakeLayoutCoordinates =
        FakeLayoutCoordinates(Rect(rect.left, rect.top, rect.right, rect.bottom), attached).also { bounds[it] = rect }
    fun block(
        block: SelectionBlock, rect: SelectionRect, probe: TextGeometryProbe? = null, textLayout: TextLayoutResult? = null,
        lineHeightPx: Float = 20f, viewportKey: String? = null, coordinates: FakeLayoutCoordinates = coords(rect),
    ) = BlockGeometryInput(block, coordinates, probe, textLayout, lineHeightPx, viewportKey)
    fun container(
        key: String, kind: SelectionContainerKind, rect: SelectionRect, vertical: ScrollState? = ScrollState(0), horizontal: ScrollState? = null,
        inset: ViewportContentInset = ViewportContentInset.Zero, wrap: Boolean = true, order: Int = 0, viewportKey: String? = null,
        coordinates: FakeLayoutCoordinates = coords(rect),
    ) = ContainerGeometryInput(key, kind, viewportKey, coordinates, vertical, horizontal, inset, wrap, order)
    fun snapshot(
        document: SelectionDocument, blocks: List<BlockGeometryInput> = emptyList(), containers: List<ContainerGeometryInput> = emptyList(),
        outerList: OuterListGeometryInput? = OuterListGeometryInput(outerCoords, 0f, outer.height, false, true),
        wheelRegion: SelectionRect? = this.wheelRegion, occlusions: List<SelectionRect> = this.occlusions,
    ) = buildGeometrySnapshot(FakeGeometrySource(host, outerList, wheelRegion, blocks, containers, occlusions, bounds), document)
}
internal fun selectionController(
    outerDeltas: MutableList<Float>? = null, clipboard: PlainTextClipboard = IntelliJPlainTextClipboard(),
    host: SelectionRect? = SelectionRect(0f, 0f, 400f, 500f), outer: SelectionRect? = SelectionRect(0f, 0f, 400f, 480f),
    autoScrolling: MutableState<Int> = mutableStateOf(0),
): HostConversationSelectionController = HostConversationSelectionController(
    LazyListState(), autoScrolling, 4f, { delta -> outerDeltas?.apply { add(delta) }?.let { delta } ?: delta }, clipboard,
).also { controller ->
    if (host != null) controller.onHostCoordinates(FakeLayoutCoordinates(Rect(host.left, host.top, host.right, host.bottom)))
    if (outer != null) registerTestOuterList(controller, outer)
}
internal fun decide(pointer: SelectionPoint, list: SelectionRect = SelectionRect(0f, 0f, 1000f, 1000f), code: SelectionRect? = null, innerScrollable: Boolean = true, innerUp: Boolean = true, innerDown: Boolean = true, listUp: Boolean = true, listDown: Boolean = true, innerZone: Float = 100f, outerZone: Float = 100f): ScrollDecision? = decideAutoScroll(pointer, list, code, innerScrollable, innerUp, innerDown, listUp, listDown, innerZone, outerZone)
internal fun assertDecision(decision: ScrollDecision?, source: ScrollSource, direction: ScrollDirection, edge: Float? = null) {
    val actual = decision ?: error("expected $source $direction")
    assertEquals(source, actual.source)
    assertEquals(direction, actual.direction)
    if (edge != null) assertEquals(edge, actual.edgeFraction, 0f)
}
internal fun assertInactiveAfter(policy: HotZoneDwellPolicy, times: List<Long>, decision: ScrollDecision) {
    times.forEach { time ->
        policy.onPointer(time, decision)
        assertFalse(policy.active)
    }
}
internal fun downCodeDecision() = ScrollDecision(ScrollSource.INNER_VIEWPORT, ScrollDirection.DOWN, 0.5f)
internal fun downOuterDecision() = ScrollDecision(ScrollSource.OUTER_LIST, ScrollDirection.DOWN, 0.5f)
internal suspend fun runAutoScrollFrames(
    coordinator: DragAutoScrollCoordinator, pointer: SelectionPoint, startMs: Long = 1_000L, maxFrames: Int = 60,
    onFrame: (Long) -> Unit = {}, stop: () -> Boolean,
): Long {
    var nowMs = startMs
    for (frame in 0 until maxFrames) {
        coordinator.onFrame(nowMs * 1_000_000L, pointer, 1f, dragInProgress = true)
        onFrame(nowMs)
        if (stop()) return nowMs
        nowMs += 16
    }
    return nowMs
}
internal fun axis(axis: GeometryAxis, canNeg: Boolean = false, canPos: Boolean = false, scrollable: Boolean = true, offset: Float = 0f, max: Float = 100f) =
    AxisGeometry(axis, scrollable, offset, max, 300f, 300f + max, canScrollNegative = canNeg, canScrollPositive = canPos)
internal fun port(
    key: String, kind: SelectionContainerKind, clip: SelectionRect, vertical: AxisGeometry? = null, horizontal: AxisGeometry? = null,
    wrap: Boolean = true, order: Int = 0, members: List<ContainerMember> = emptyList(),
) = ContainerGeometry(key, kind, key, clip, clip, clip, vertical, horizontal, wrap, members, order)
internal fun snapshot(
    containers: List<ContainerGeometry>, occlusions: List<SelectionRect> = emptyList(),
) = GeometrySnapshot(
    hostViewport = SelectionRect(0f, 0f, 400f, 500f), outerListViewport = SelectionRect(0f, 0f, 400f, 480f),
    outerScroll = OuterScrollGeometry(0f, 480f, canScrollUp = true, canScrollDown = true),
    occlusionRects = occlusions, blocks = emptyList(), containers = containers,
)
