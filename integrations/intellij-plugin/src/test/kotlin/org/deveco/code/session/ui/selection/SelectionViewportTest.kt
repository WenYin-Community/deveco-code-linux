
// Compact table-driven assertions keep this file within the test raw-line gate.
@file:Suppress("ktlint", "INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")

package org.deveco.code.session.ui.selection

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.ScrollConfig
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectionViewportTest {
    @Test
    fun `selection rect reports size containment inclusive edges intersection and clamp`() {
        val rect = SelectionRect(10f, 20f, 110f, 220f)
        assertEquals(listOf(100f, 200f), listOf(rect.width, rect.height))
        val overlapping = SelectionRect(100f, 200f, 200f, 300f)
        val touch = SelectionRect(110f, 20f, 200f, 220f)
        val disjoint = SelectionRect(300f, 300f, 400f, 400f)
        assertEquals(listOf(true, true, false, true, false, false), listOf(rect.containsPoint(SelectionPoint(10f, 20f)), rect.containsPoint(SelectionPoint(110f, 220f)), rect.containsPoint(SelectionPoint(111f, 220f)), rect.intersects(overlapping), rect.intersects(touch), rect.intersects(disjoint)))
        assertEquals(SelectionRect(100f, 200f, 110f, 220f), rect.intersect(overlapping))
        assertNull(rect.intersect(touch))
        assertNull(rect.intersect(disjoint))
        assertEquals(listOf(SelectionPoint(10f, 20f), SelectionPoint(110f, 220f)), listOf(rect.clamp(SelectionPoint(-5f, -1f)), rect.clamp(SelectionPoint(500f, 900f))))
    }
    @Test
    fun `visible line window and copy offset convert rendered boundaries for decorated members`() {
        val command = "echo a\necho b"
        val index = CodeTextIndex(command)
        val map = bashCommandTextMap(command.length)
        val rendered = command.length + 2
        val windows = listOf(memberVisibleLines(0, 0, 8, rendered, map, index), memberVisibleLines(0, 0, 9, rendered, map, index), memberVisibleLines(0, 9, 16, rendered, map, index), memberVisibleLines(9, 9, 16, rendered, map, index))
        assertEquals(listOf(CodeViewport(0, 0), CodeViewport(0, 0), CodeViewport(0, 1), CodeViewport(1, 1)), windows)
        val code = "line0\nline1\nline2"
        val codeIndex = CodeTextIndex(code)
        val identity = SelectionTextMap.identity(code.length)
        val cases = listOf(Triple(0, 0, 5), Triple(0, 0, 6), Triple(0, 6, 11), Triple(6, 12, 17), Triple(0, 12, 17))
        cases.forEach { (firstStart, lastStart, lastEnd) ->
            val expectedLast = if (lastEnd > lastStart) lastEnd - 1 else lastStart
            assertEquals(CodeViewport(codeIndex.lineOf(firstStart.coerceIn(0, code.length)), codeIndex.lineOf(expectedLast.coerceIn(0, code.length))), memberVisibleLines(firstStart, lastStart, lastEnd, code.length, identity, codeIndex))
        }
        val copyCommand = "echo hi"
        val copyMap = bashCommandTextMap(copyCommand.length)
        val copyRendered = copyCommand.length + 2
        assertEquals(listOf(0, 0, 0, 3, copyCommand.length, copyCommand.length), listOf(0, 1, 2, 5, copyRendered, copyRendered + 4).map { memberCopyOffset(it, copyRendered, copyMap, copyCommand.length) })
    }
    @Test
    fun `registrations clip exclusions and scroll port key follows selection viewport`() {
        val registrations = SelectionRegistrations()
        val viewport = SelectionRect(0f, 0f, 100f, 100f)
        val attached = FakeLayoutCoordinates(Rect(0f, 0f, 100f, 100f), attached = true)
        val key = Any()
        registrations.registerExclusion(key, attached) { SelectionRect(80f, 10f, 140f, 40f) }
        val detached = FakeLayoutCoordinates(Rect(0f, 0f, 100f, 100f), attached = false)
        registrations.registerExclusion(Any(), detached) { SelectionRect(10f, 10f, 20f, 20f) }
        assertEquals(listOf(SelectionRect(80f, 10f, 100f, 40f)), registrations.exclusionRects(viewport))
        registrations.unregisterExclusion(key)
        assertTrue(registrations.exclusionRects(viewport).isEmpty())
        val token = Any()
        val coords = FakeLayoutCoordinates(Rect(0f, 0f, 100f, 100f))
        val zero = ViewportContentInset.Zero
        registrations.registerScrollPort(token, SelectionContainerKind.TOOL_OUTPUT, coords, ScrollState(0), null, { zero }, { true }, "vp")
        assertEquals("vp", registrations.scrollPort(token)!!.key)
        registrations.registerScrollPort(token, SelectionContainerKind.TOOL_OUTPUT, coords, ScrollState(0), null, { zero }, { true }, null)
        assertEquals(token.toString(), registrations.scrollPort(token)!!.key)
        registrations.unregisterScrollPort(token)
        assertNull(registrations.scrollPort(token))
    }
    @Test
    fun `code wheel pixels scale line height with fallback`() {
        val actual = listOf(2f to 18f, 0.5f to 18f, -1f to 18f, 0f to 18f, 1f to 0f, 1f to -4f, 1f to Float.NaN, 1f to Float.POSITIVE_INFINITY, 0f to Float.NaN, Float.NaN to 18f)
        assertEquals(listOf(36f, 9f, -18f, 0f, 20f, 20f, 20f, 20f, 0f, 0f), actual.map { (delta, height) -> codeWheelScrollPixels(delta, height) })
    }
    @Test
    fun `list viewport scroll config substitutes measured list viewport with host fallback and delegates platform config`() {
        val seenBounds = mutableListOf<IntSize>()
        val seenDensity = mutableListOf<Density>()
        val seenEvents = mutableListOf<PointerEvent>()
        val delegate = object : ScrollConfig {
            override val isSmoothScrollingEnabled: Boolean get() = false
            override fun isPreciseWheelScroll(event: PointerEvent): Boolean = true
            override fun Density.calculateMouseWheelScroll(event: PointerEvent, bounds: IntSize): Offset {
                val density = this
                seenBounds += bounds
                seenDensity += density
                seenEvents += event
                return Offset(bounds.width.toFloat(), bounds.height.toFloat())
            }
        }
        val event = PointerEvent(emptyList())
        var listViewport = IntSize(640, 420)
        val config = ListViewportScrollConfig(delegate) { listViewport }
        val hostViewport = IntSize(1000, 900)
        val scroll: (config: ScrollConfig, density: Density, bounds: IntSize) -> Offset = { target, density, bounds ->
            with(target) { density.calculateMouseWheelScroll(event, bounds) }
        }
        assertEquals(listOf(false, true), listOf(config.isSmoothScrollingEnabled, config.isPreciseWheelScroll(event)))
        assertEquals(Offset(640f, 420f), scroll(config, Density(1f), hostViewport))
        listViewport = IntSize(700, 500)
        assertEquals(Offset(700f, 500f), scroll(config, Density(2f), hostViewport))
        listViewport = IntSize.Zero
        assertEquals(Offset(1000f, 900f), scroll(config, Density(1f), hostViewport))
        listViewport = IntSize(640, 0)
        assertEquals(Offset(1000f, 900f), scroll(config, Density(1f), hostViewport))
        listViewport = IntSize(0, 500)
        assertEquals(Offset(1000f, 900f), scroll(config, Density(1f), hostViewport))
        assertEquals(listOf(IntSize(640, 420), IntSize(700, 500), hostViewport, hostViewport, hostViewport), seenBounds)
        assertEquals(listOf(Density(1f), Density(2f), Density(1f), Density(1f), Density(1f)), seenDensity)
        assertTrue(seenEvents.size == 5 && seenEvents.all { it === event })
    }
    @Test
    fun `geometry snapshot clips blocks and members to real outer viewport and never falls back to host`() {
        val rig = GeometryRig()
        val partial = block("partial", "partial")
        val clipped = block("clipped", "clipped")
        val detached = block("detached", "detached")
        val command = rowBlock("command", "command")
        val output = rowBlock("output", "output")
        val tool = rig.container("tool", SelectionContainerKind.TOOL_OUTPUT, SelectionRect(0f, 50f, 400f, 180f), viewportKey = "tool")
        val detachedCoords = rig.coords(SelectionRect(0f, 0f, 400f, 100f), attached = false)
        val blocks = listOf(
            rig.block(partial, SelectionRect(0f, 460f, 400f, 520f)),
            rig.block(clipped, SelectionRect(0f, 480f, 400f, 520f)),
            rig.block(detached, SelectionRect(0f, 0f, 400f, 100f), coordinates = detachedCoords),
            rig.block(command, SelectionRect(0f, -80f, 400f, -10f), viewportKey = "tool"),
            rig.block(output, SelectionRect(0f, 60f, 400f, 200f), viewportKey = "tool"),
        )
        val snapshot = rig.snapshot(SelectionDocument(listOf(partial, clipped, detached, command, output)), blocks, listOf(tool))
        assertEquals(SelectionRect(0f, 460f, 400f, 480f), snapshot.block("partial")!!.visibleRect)
        assertEquals(listOf(SelectionRect(0f, 480f, 400f, 520f), null), listOf(snapshot.block("clipped")!!.layoutBounds, snapshot.block("clipped")!!.visibleRect))
        assertEquals(listOf(null, null), listOf(snapshot.block("detached")!!.layoutBounds, snapshot.block("detached")!!.visibleRect))
        assertEquals(listOf(null, null, SelectionRect(0f, 60f, 400f, 180f)), listOf(snapshot.block("command")!!.visibleRect, mapPointToText(snapshot, "command", SelectionPoint(100f, 100f)), snapshot.block("output")!!.visibleRect))
        assertEquals(listOf("partial", "output"), snapshot.visibleBlocks.map { it.block.key })
        val members = snapshot.container("tool")!!.members
        assertEquals(listOf("command" to false, "output" to true), members.map { it.blockKey to it.visible })
        assertEquals(listOf("command", "output"), snapshot.memberBlocks("tool").map { it.key })
        assertEquals(CodeViewport(0, -1), members.first().viewport)
        assertEquals(SelectionRect(0f, 0f, 400f, 500f), snapshot.hostViewport)
        assertEquals(SelectionRect(0f, 0f, 400f, 480f), snapshot.outerListViewport)
        assertEquals(SelectionRect(0f, 0f, 400f, 480f), snapshot.outerContainer()?.clipRect)
    }
    @Test
    fun `geometry snapshot without outer list exposes no visible fallback geometry`() {
        val rig = GeometryRig()
        val block = block("b", "text")
        val container = rig.container("tool", SelectionContainerKind.TOOL_OUTPUT, SelectionRect(0f, 0f, 400f, 200f), viewportKey = "tool")
        val snapshot = rig.snapshot(SelectionDocument(listOf(block)), listOf(rig.block(block, SelectionRect(0f, 0f, 400f, 200f), viewportKey = "tool")), listOf(container), outerList = null)
        assertNull(snapshot.outerListViewport)
        assertTrue(snapshot.visibleBlocks.isEmpty())
        assertEquals(listOf(SelectionRect(0f, 0f, 400f, 200f), null), listOf(snapshot.block("b")!!.layoutBounds, snapshot.block("b")!!.visibleRect))
    }
    @Test
    fun `geometry snapshot clips composer queue elicitation to wheel region and filters occlusions`() {
        val occlusion = SelectionRect(350f, 0f, 390f, 40f)
        val rig = GeometryRig(wheelRegion = SelectionRect(40f, 0f, 360f, 600f), occlusions = listOf(occlusion))
        val containers = listOf(
            rig.container("composer", SelectionContainerKind.COMPOSER, SelectionRect(0f, 520f, 400f, 600f), order = 1),
            rig.container("queue", SelectionContainerKind.QUEUED_PROMPTS, SelectionRect(20f, 400f, 380f, 450f), order = 2),
            rig.container("elicit", SelectionContainerKind.ELICITATION, SelectionRect(10f, 100f, 300f, 200f), order = 3),
            rig.container("inline", SelectionContainerKind.COMPOSER, SelectionRect(0f, 460f, 400f, 530f), scrollStateWithMax(0, 100), order = 4),
        )
        val doc = SelectionDocument(listOf(block("b", "b")))
        val snapshot = rig.snapshot(doc, containers = containers)
        assertEquals(
            listOf(SelectionRect(40f, 520f, 360f, 600f), SelectionRect(40f, 400f, 360f, 450f), SelectionRect(40f, 100f, 300f, 200f), SelectionRect(40f, 460f, 360f, 480f)),
            listOf("composer", "queue", "elicit", "inline").map { snapshot.container(it)!!.clipRect },
        )
        assertEquals(listOf(occlusion), snapshot.occlusionRects)
    }
    @Test
    fun `geometry snapshot applies per edge inset scroll axes and wrap disabling horizontal`() {
        val rig = GeometryRig()
        val inset = ViewportContentInset(left = 10f, top = 4f, right = 18f, bottom = 6f)
        val vertical = scrollStateWithMax(25, 300)
        val horizontal = scrollStateWithMax(40, 200)
        val codeText = "0123456789\nabcdefghij"
        val codeBlock = block("code", codeText, kind = SelectionBlockKind.CODE)
        val codeProbe = FakeTextProbe(100f, 40f) { p -> (if (p.y < 20f) 0 else 11) + (p.x / 10f).toInt().coerceIn(0, 9) }
        val rect = SelectionRect(0f, 0f, 400f, 480f)
        val containers = listOf(
            rig.container("code", SelectionContainerKind.CODE_BLOCK, rect, vertical, horizontal, inset, wrap = false, viewportKey = "code"),
            rig.container("wrapped", SelectionContainerKind.CODE_BLOCK, rect, ScrollState(0), scrollStateWithMax(40, 200), inset, wrap = true, viewportKey = "wrapped"),
            rig.container("tool", SelectionContainerKind.TOOL_OUTPUT, rect, ScrollState(0), null, inset, wrap = true, viewportKey = "tool"),
        )
        val snapshot = rig.snapshot(SelectionDocument(listOf(codeBlock)), listOf(rig.block(codeBlock, SelectionRect(10f, 30f, 110f, 70f), codeProbe, viewportKey = "code")), containers)
        val code = snapshot.container("code")!!
        assertEquals(SelectionRect(10f, 4f, 382f, 474f), code.contentRect)
        assertEquals(AxisGeometry(GeometryAxis.VERTICAL, true, 25f, 300f, 480f, 780f, true, true), code.vertical)
        assertEquals(AxisGeometry(GeometryAxis.HORIZONTAL, true, 40f, 200f, 400f, 600f, true, true), code.horizontal)
        assertEquals(listOf(false, true, true, true, true), listOf(code.wrap, code.canScroll(GeometryAxis.VERTICAL, 1f), code.canScroll(GeometryAxis.VERTICAL, -1f), code.canScroll(GeometryAxis.HORIZONTAL, 1f), code.canScroll(GeometryAxis.HORIZONTAL, -1f)))
        assertEquals(false, code.canScroll(GeometryAxis.HORIZONTAL, 0f))
        val wrapped = snapshot.container("wrapped")!!
        assertEquals(listOf(true, null, false, true), listOf(wrapped.wrap, wrapped.horizontal, wrapped.canScroll(GeometryAxis.HORIZONTAL, 1f), wrapped.canScroll(GeometryAxis.VERTICAL, 1f)))
        val tool = snapshot.container("tool")!!
        assertEquals(listOf(true, null, true), listOf(tool.wrap, tool.horizontal, tool.canScroll(GeometryAxis.VERTICAL, 1f)))
        val transform = snapshot.block("code")!!.contentTransform!!
        assertEquals(listOf(25f, 40f, 100f, 40f, false, inset), listOf(transform.verticalScrollPx, transform.horizontalScrollPx, transform.textWidthPx, transform.textHeightPx, transform.wrapped, transform.contentInset))
    }
    @Test
    fun `unified text mapping respects visible clip probe offsets and strict containment`() {
        val rig = GeometryRig()
        val inset = ViewportContentInset(left = 10f, top = 4f, right = 18f, bottom = 6f)
        val codeText = "0123456789\nabcdefghij"
        val codeBlock = block("code", codeText, kind = SelectionBlockKind.CODE)
        val bottomBlock = block("bottom", "bottom")
        val hiddenBlock = block("hidden", "hidden")
        val detachedBlock = block("detached", "detached")
        val codeProbe = FakeTextProbe(100f, 40f) { p -> (if (p.y < 20f) 0 else 11) + (p.x / 10f).toInt().coerceIn(0, 9) }
        val bottomProbe = FakeTextProbe(400f, 30f) { p -> p.x.toInt().coerceIn(0, 5) }
        val rect = SelectionRect(0f, 0f, 400f, 480f)
        val detachedCoords = rig.coords(SelectionRect(10f, 30f, 110f, 70f), attached = false)
        val blocks = listOf(
            rig.block(codeBlock, SelectionRect(10f, 30f, 110f, 70f), codeProbe, viewportKey = "code"),
            rig.block(bottomBlock, SelectionRect(0f, 470f, 400f, 500f), bottomProbe),
            rig.block(hiddenBlock, SelectionRect(0f, 485f, 400f, 499f), bottomProbe),
            rig.block(detachedBlock, SelectionRect(10f, 30f, 110f, 70f), bottomProbe, coordinates = detachedCoords),
        )
        val container = rig.container("code", SelectionContainerKind.CODE_BLOCK, rect, scrollStateWithMax(25, 300), scrollStateWithMax(40, 200), inset, wrap = false, viewportKey = "code")
        val snapshot = rig.snapshot(SelectionDocument(listOf(codeBlock, bottomBlock, hiddenBlock, detachedBlock)), blocks, listOf(container))
        assertEquals(listOf(TextPosition(16, 16), TextPosition(0, 0)), listOf(mapPointToText(snapshot, "code", SelectionPoint(60f, 50f)), mapPointToText(snapshot, "code", SelectionPoint(10f, 30f))))
        assertEquals(listOf(null, null), listOf(mapPointToText(snapshot, "code", SelectionPoint(5f, 30f)), mapPointToText(snapshot, "code", SelectionPoint(60f, 72f))))
        assertEquals(listOf(TextPosition(5, 5), null), listOf(mapPointToText(snapshot, "bottom", SelectionPoint(100f, 475f)), mapPointToText(snapshot, "bottom", SelectionPoint(100f, 490f))))
        assertEquals(listOf(null, null), listOf(mapPointToText(snapshot, "hidden", SelectionPoint(100f, 475f)), mapPointToText(snapshot, "detached", SelectionPoint(50f, 40f))))
        val strict = SelectionRect(10f, 20f, 110f, 220f)
        assertEquals(listOf(false, false, false, false, true), listOf(SelectionPoint(10f, 50f), SelectionPoint(110f, 50f), SelectionPoint(50f, 20f), SelectionPoint(50f, 220f), SelectionPoint(50f, 50f)).map(strict::strictlyContains))
    }
    @Test
    fun `compressed inline math rendered offsets map hit testing to full copy tail`() {
        val markdown = "前半 \$E=mc^2\$ 中间 \$\\frac{1}{\$ 后半行、以及 HTML 文本。"
        val doc = documentOf(agentItem("a1", markdown))
        val block = doc.block("a1:md:0")!!
        val compressedLength = block.text.length - 13
        val rig = GeometryRig()
        val probe = FakeTextProbe(400f, 24f) { p -> if (p.x > 0f) compressedLength else 0 }
        val snapshot = rig.snapshot(
            SelectionDocument(listOf(block)),
            listOf(rig.block(block, SelectionRect(0f, 0f, 400f, 24f), probe)),
        )
        val start = mapPointToText(snapshot, block.key, SelectionPoint(0f, 12f))!!
        val end = mapPointToText(snapshot, block.key, SelectionPoint(400f, 12f))!!
        assertEquals(compressedLength, block.textMap.renderedLength)
        assertEquals(listOf(0, compressedLength, block.text.length), listOf(start.copyOffset, end.renderedOffset, end.copyOffset))
        val range = doc.normalizeRange(doc.endpoint(block.key, start.copyOffset), doc.endpoint(block.key, end.copyOffset))!!
        assertEquals(block.text, doc.serializeSelection(range))
        assertTrue(doc.serializeSelection(range).endsWith("以及 HTML 文本。"))
    }
    @Test
    fun `geometry snapshot multi member visible members only gaps partial clip and zero bounds`() {
        val rig = GeometryRig()
        val command = rowBlock("command", "command")
        val output = rowBlock("output", "out0\nout1")
        val gap = rowBlock("gap", "gap")
        val zero = rowBlock("zero", "zero")
        val partial = rowBlock("partial", "partial")
        val rects = listOf(SelectionRect(0f, 0f, 400f, 50f), SelectionRect(0f, 60f, 400f, 200f), SelectionRect(0f, 202f, 400f, 230f), SelectionRect(0f, 100f, 400f, 100f), SelectionRect(0f, 232f, 400f, 300f))
        val blocks = listOf(command, output, gap, zero, partial).mapIndexed { index, b -> rig.block(b, rects[index], viewportKey = "tool") }
        val container = rig.container("tool", SelectionContainerKind.TOOL_OUTPUT, SelectionRect(0f, 60f, 400f, 240f), viewportKey = "tool")
        val snapshot = rig.snapshot(SelectionDocument(listOf(command, output, gap, zero, partial)), blocks, listOf(container))
        assertEquals(listOf(null, null, null), listOf(snapshot.block("command")!!.visibleRect, snapshot.block("command")!!.localClipRect(), blockHighlight(snapshot, "command", listOf(0..6), 7)))
        assertEquals(listOf(SelectionRect(0f, 60f, 400f, 200f), SelectionRect(0f, 202f, 400f, 230f)), listOf(snapshot.block("output")!!.visibleRect, snapshot.block("gap")!!.visibleRect))
        assertEquals(listOf(null, null), listOf(snapshot.block("zero")!!.layoutBounds, snapshot.block("zero")!!.visibleRect))
        assertEquals(SelectionRect(0f, 232f, 400f, 240f), snapshot.block("partial")!!.visibleRect)
        assertEquals(listOf("command" to false, "output" to true, "gap" to true, "zero" to false, "partial" to true), snapshot.container("tool")!!.members.map { it.blockKey to it.visible })
        assertEquals(listOf("output", "gap", "partial"), snapshot.visibleBlocks.map { it.block.key })
        assertEquals(listOf("command", "output", "gap", "zero", "partial"), snapshot.memberBlocks("tool").map { it.key })
    }
    @Test
    fun `geometry snapshot excludes stale registrations from blocks and members`() {
        val rig = GeometryRig()
        val live = rowBlock("live", "live")
        val stale = rowBlock("stale", "stale")
        val blocks = listOf(
            rig.block(live, SelectionRect(0f, 60f, 400f, 120f), viewportKey = "tool"),
            rig.block(stale, SelectionRect(0f, 120f, 400f, 180f), viewportKey = "tool"),
        )
        val container = rig.container("tool", SelectionContainerKind.TOOL_OUTPUT, SelectionRect(0f, 60f, 400f, 240f), viewportKey = "tool")
        val snapshot = rig.snapshot(SelectionDocument(listOf(live)), blocks, listOf(container))
        assertNull(snapshot.block("stale"))
        assertEquals(listOf("live"), snapshot.blocks.map { it.blockKey })
        assertEquals(listOf("live"), snapshot.memberBlocks("tool").map { it.key })
        assertEquals(listOf("live" to true), snapshot.container("tool")!!.members.map { it.blockKey to it.visible })
        assertEquals(listOf("live"), snapshot.visibleBlocks.map { it.block.key })
    }
    @Test
    fun `clip ranges to viewport clips lines and columns and empty viewports`() {
        val index = CodeTextIndex("01234\nabcdef")
        assertEquals(listOf(2..4, 6..9, 11..11, 10..11), clipRangesToViewport(listOf(0..4, 5..9, 11..11, 10..11), index, CodeViewport(0, 1, mapOf(0 to 2..4))))
        assertEquals(listOf(0..4, 6..11, 11..11), clipRangesToViewport(listOf(0..4, 6..11, 11..11), index, CodeViewport(0, 1)))
        assertTrue(clipRangesToViewport(listOf(0..4), index, CodeViewport(0, -1)).isEmpty())
        assertEquals(listOf(0..0), clipRangesToViewport(listOf(0..0), CodeTextIndex(""), CodeViewport(0, 0)))
    }
    @Test
    fun `geometry local clip excludes outer reserve hidden members and scrolled code lines and columns`() {
        val rig = GeometryRig()
        val outerBlock = block("outer", "line0\nline1")
        val hiddenBlock = block("hidden", "hidden")
        val outerBlocks = listOf(
            rig.block(outerBlock, SelectionRect(0f, 460f, 400f, 520f), FakeTextProbe(400f, 60f) { 0 }),
            rig.block(hiddenBlock, SelectionRect(0f, 485f, 400f, 520f), FakeTextProbe(400f, 35f) { 0 }),
        )
        val outerSnapshot = rig.snapshot(SelectionDocument(listOf(outerBlock, hiddenBlock)), outerBlocks)
        assertEquals(SelectionRect(0f, 0f, 400f, 20f), outerSnapshot.block("outer")!!.localClipRect())
        assertNull(outerSnapshot.block("hidden")!!.localClipRect())
        assertNull(blockHighlight(outerSnapshot, "hidden", listOf(0..5), 6))
        assertEquals(BlockHighlight(SelectionRect(0f, 0f, 400f, 20f), listOf(HighlightSpan(0, 11, false))), blockHighlight(outerSnapshot, "outer", listOf(0..11), 12))
        assertNull(blockHighlight(outerSnapshot, "missing", listOf(0..1), 2))
        val codeText = (0 until 6).joinToString("\n") { digit -> "$digit".repeat(10) }
        val codeBlock = block("code", codeText, kind = SelectionBlockKind.CODE)
        val probe = FakeTextProbe(100f, 120f) { p -> (p.y / 20f).toInt().coerceIn(0, 5) * 11 + (p.x / 10f).toInt().coerceIn(0, 10) }
        val container = rig.container("code", SelectionContainerKind.CODE_BLOCK, SelectionRect(0f, 0f, 100f, 100f), ScrollState(0), scrollStateWithMax(40, 200), wrap = false, viewportKey = "code")
        val codeSnapshot = rig.snapshot(SelectionDocument(listOf(codeBlock)), listOf(rig.block(codeBlock, SelectionRect(-40f, -40f, 60f, 80f), probe, viewportKey = "code")), listOf(container))
        val geometry = codeSnapshot.block("code")!!
        assertEquals(listOf(SelectionRect(0f, 0f, 60f, 80f), SelectionRect(40f, 40f, 100f, 120f)), listOf(geometry.visibleRect, geometry.localClipRect()))
        assertEquals(CodeViewport(2, 5, (2..5).associateWith { 4..9 }), codeSnapshot.container("code")!!.members.single().viewport)
        assertEquals(
            BlockHighlight(SelectionRect(40f, 40f, 100f, 120f), listOf(HighlightSpan(26, 32, false), HighlightSpan(37, 43, false), HighlightSpan(48, 54, false), HighlightSpan(59, 65, false))),
            blockHighlight(codeSnapshot, "code", listOf(0..codeText.length), codeText.length),
        )
    }
    @Test
    fun `geometry snapshot clips occlusions outer scroll metadata and probe member columns`() {
        val rig = GeometryRig()
        val codeBlock = block("code", "0123456789\nabcdefghij", kind = SelectionBlockKind.CODE)
        val probe = FakeTextProbe(100f, 40f) { p -> (if (p.y < 20f) 0 else 11) + (p.x / 10f).toInt().coerceIn(0, 10) }
        val container = rig.container("code", SelectionContainerKind.CODE_BLOCK, SelectionRect(0f, 0f, 400f, 480f), ScrollState(0), scrollStateWithMax(40, 200), wrap = false, viewportKey = "code")
        val source = rig.snapshot(
            SelectionDocument(listOf(codeBlock)),
            listOf(rig.block(codeBlock, SelectionRect(-30f, 30f, 70f, 70f), probe, viewportKey = "code")),
            listOf(container),
            outerList = OuterListGeometryInput(rig.outerCoords, 30f, null, 480f, canScrollUp = true, canScrollDown = false),
            occlusions = listOf(SelectionRect(-20f, -20f, 50f, 60f), SelectionRect(500f, 0f, 550f, 50f), SelectionRect(10f, 20f, 10f, 40f), SelectionRect(300f, 200f, 340f, 240f)),
        )
        assertEquals(listOf(SelectionRect(0f, 0f, 50f, 60f), SelectionRect(300f, 200f, 340f, 240f)), source.occlusionRects)
        assertEquals(OuterScrollGeometry(30f, null, 480f, canScrollUp = true, canScrollDown = false), source.outerScroll)
        val outer = source.outerContainer()!!
        assertEquals(listOf(OUTER_LIST_CONTAINER_KEY, -1, AxisGeometry(GeometryAxis.VERTICAL, true, 30f, 0f, 480f, 480f, true, false)), listOf(outer.key, outer.registrationOrder, outer.vertical))
        val geometry = source.block("code")!!
        assertEquals(listOf(SelectionRect(-30f, 30f, 70f, 70f), SelectionRect(0f, 30f, 70f, 70f)), listOf(geometry.layoutBounds, geometry.visibleRect))
        val transform = geometry.contentTransform!!
        assertEquals(listOf(100f, 40f, 0f, 40f, false), listOf(transform.textWidthPx, transform.textHeightPx, transform.verticalScrollPx, transform.horizontalScrollPx, transform.wrapped))
        assertEquals(CodeViewport(0, 1, mapOf(0 to 3..9, 1 to 3..9)), source.container("code")!!.members.single().viewport)
    }
    @Test
    fun `visible line interval and clipped highlight keep zero width end markers for short and blank lines`() {
        assertEquals(listOf(5..10, 0..0, 2..2), listOf(visibleLineInterval(CodeViewport(0, 1, mapOf(0 to 5..9)), 0, 10), visibleLineInterval(CodeViewport(0, 0, mapOf(0 to 0..0)), 0, 0), visibleLineInterval(CodeViewport(0, 0, mapOf(0 to 2..2)), 0, 2)))
        assertEquals(listOf(0..3, 3..3), listOf(visibleLineInterval(CodeViewport(0, 0), 0, 3), visibleLineInterval(CodeViewport(0, 0, mapOf(0 to 9..9)), 0, 3)))
        val rig = GeometryRig()
        val text = "0123456789\n\nab\n0123456789"
        val index = CodeTextIndex(text)
        val block = block("code", text, kind = SelectionBlockKind.CODE)
        val starts = listOf(0, 11, 12, 15)
        val probe = FakeTextProbe(100f, 80f) { p ->
            val line = (p.y / 20f).toInt().coerceIn(0, 3)
            if (line == 2) 14 else starts[line] + (p.x / 10f).toInt().coerceIn(0, 10)
        }
        val container = rig.container("code", SelectionContainerKind.CODE_BLOCK, SelectionRect(0f, 0f, 100f, 100f), ScrollState(0), scrollStateWithMax(40, 200), wrap = false, viewportKey = "code")
        val snapshot = rig.snapshot(SelectionDocument(listOf(block)), listOf(rig.block(block, SelectionRect(-50f, 0f, 50f, 80f), probe, viewportKey = "code")), listOf(container))
        val viewport = snapshot.container("code")!!.members.single().viewport
        assertEquals(CodeViewport(0, 3, mapOf(0 to 5..9, 1 to 0..0, 2 to 2..2, 3 to 5..9)), viewport)
        assertEquals(listOf(5..9, 11..11, 20..24), clipRangesToViewport(listOf(0..9, 11..11, 15..24), index, viewport))
        assertEquals(listOf(11..11), clipRangesToViewport(listOf(11..11), index, viewport))
        assertTrue(clipRangesToViewport(listOf(10..12, 12..13), index, viewport).isEmpty())
        assertEquals(BlockHighlight(SelectionRect(50f, 0f, 100f, 80f), emptyList()), blockHighlight(snapshot, "code", listOf(10..12, 12..13), text.length))
    }
    @Test
    fun `local clip preserves bar width tolerance at bounds edge and zero width highlight keeps line position`() {
        val rig = GeometryRig()
        val text = "a\n\nb"
        val block = block("code", text, kind = SelectionBlockKind.CODE)
        val probe = FakeTextProbe(2f, 80f) { p -> if (p.y < 20f) 0 else if (p.y < 40f) 2 else 3 }
        val snapshot = rig.snapshot(SelectionDocument(listOf(block)), listOf(rig.block(block, SelectionRect(0f, 0f, 2f, 80f), probe)))
        val geometry = snapshot.block("code")!!
        assertEquals(listOf(SelectionRect(0f, 0f, 2f, 80f), SelectionRect(0f, 0f, 6f, 80f)), listOf(geometry.localClipRect(), geometry.localClipRect(6f)))
        assertEquals(listOf(HighlightSpan(2, 2, true), HighlightSpan(3, 3, true)), mapHighlightSpans(listOf(2..2, 3..3), SelectionTextMap.identity(text.length), text.length))
        assertEquals(BlockHighlight(SelectionRect(0f, 0f, 6f, 80f), listOf(HighlightSpan(2, 2, true))), blockHighlight(snapshot, "code", listOf(2..2), text.length, 6f))
    }
}
