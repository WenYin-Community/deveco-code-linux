package org.deveco.code.session.ui.selection

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectionAutoScrollTest {
    private val viewport = SelectionRect(0f, 0f, 400f, 300f)
    private val inner = ScrollSource.INNER_VIEWPORT
    private val outer = ScrollSource.OUTER_LIST
    private val up = ScrollDirection.UP
    private val down = ScrollDirection.DOWN
    @Test
    fun `auto scroll decision prioritizes inner hot zones edge fraction and caps quarter height`() {
        val list = SelectionRect(0f, 0f, 1000f, 1000f)
        assertNull(decide(SelectionPoint(500f, 500f), list, SelectionRect(100f, 200f, 900f, 800f)))
        val tall = SelectionRect(100f, 0f, 900f, 1000f)
        assertDecision(decide(SelectionPoint(500f, 950f), list, tall), inner, down, 0.5f)
        assertDecision(decide(SelectionPoint(500f, 50f), list, tall), inner, up, 0.5f)
        fun bottomAt(y: Float, listDown: Boolean = false) = decide(SelectionPoint(500f, y), list, tall, innerUp = false, listUp = false, listDown = listDown)
        assertEquals(listOf(0f, 0.5f, (999f - 900f) / 100f), listOf(900f, 950f, 999f).map { bottomAt(it)!!.edgeFraction })
        assertNull(bottomAt(1000f))
        assertDecision(bottomAt(1500f, listDown = true), outer, down, 1f)
        val capped = SelectionRect(100f, 200f, 900f, 400f)
        assertDecision(decide(SelectionPoint(500f, 240f), list, capped), inner, up, 0.2f)
        assertNull(decide(SelectionPoint(500f, 260f), list, capped))
        assertEquals(listOf(28f, 20f, 10f, 7f, 0f), listOf(400f to 28f, 80f to 28f, 40f to 28f, 80f to 7f, 0f to 28f).map { (h, max) -> codeHotZoneHeightPx(h, max) })
    }
    @Test
    fun `auto scroll decision chains outer at limits clips host and clamps pointer`() {
        val list = SelectionRect(0f, 0f, 1000f, 1000f)
        val full = SelectionRect(100f, 0f, 900f, 1000f)
        assertDecision(decide(SelectionPoint(500f, 950f), list, full, innerDown = false), outer, down, 0.5f)
        val short = SelectionRect(100f, 0f, 900f, 200f)
        assertEquals(listOf(null, null, null), listOf(decide(SelectionPoint(500f, 750f), list, SelectionRect(100f, 200f, 900f, 800f), innerDown = false), decide(SelectionPoint(500f, 950f), list, full, innerDown = false, listDown = false), decide(SelectionPoint(500f, 185f), SelectionRect(0f, 0f, 1000f, 300f), SelectionRect(100f, 150f, 900f, 300f), innerUp = false, outerZone = 120f)))
        assertDecision(decide(SelectionPoint(500f, 50f), list, short, innerScrollable = false, innerUp = false, innerDown = false), outer, up, 0.5f)
        assertEquals(listOf(null, null, null), listOf(decide(SelectionPoint(500f, 50f), list, short, innerScrollable = false, innerUp = false, innerDown = false, listUp = false), decide(SelectionPoint(500f, 300f), list, short, innerScrollable = false, innerUp = false, innerDown = false), decide(SelectionPoint(500f, 950f), list, null, innerScrollable = false, innerUp = false, innerDown = false, listDown = false)))
        assertDecision(decide(SelectionPoint(500f, 50f), list, SelectionRect(100f, 300f, 900f, 700f)), outer, up)
        assertDecision(decide(SelectionPoint(500f, 950f), list, null, innerScrollable = false, innerUp = false, innerDown = false), outer, down)
        val clampedList = SelectionRect(100f, 100f, 900f, 800f)
        fun clamped(pointer: SelectionPoint) = decide(pointer, clampedList, null, innerScrollable = false, innerUp = false, innerDown = false, innerZone = 50f, outerZone = 80f)
        assertDecision(clamped(SelectionPoint(-50f, -50f)), outer, up, 1f)
        assertDecision(clamped(SelectionPoint(2000f, 2000f)), outer, down, 1f)
        assertDecision(decide(SelectionPoint(500f, 50f), list, SelectionRect(100f, 0f, 900f, 500f)), inner, up, 0.5f)
        assertDecision(decide(SelectionPoint(500f, 950f), list, SelectionRect(100f, 500f, 900f, 1000f), innerDown = false, outerZone = 80f), outer, down, 0.375f)
        assertDecision(decide(SelectionPoint(40f, 950f), list, full), outer, down)
    }
    @Test
    fun `dwell policy activates leaves resets reversal chaining and wheel suppression deadlines`() {
        val policy = HotZoneDwellPolicy()
        val code = downCodeDecision()
        val reverse = code.copy(direction = up, edgeFraction = 0.2f)
        assertTrue(!policy.active && policy.activeSource == null && policy.activeElapsedMs(1000L) == 0L)
        policy.onPointer(1000L, code)
        policy.onPointer(1249L, code)
        assertTrue(!policy.active && policy.activeElapsedMs(1500L) == 0L)
        policy.onPointer(1250L, code)
        assertEquals(listOf(true, inner, down, 0L, 250L), listOf(policy.active, policy.activeSource, policy.activeDirection, policy.activeElapsedMs(1250L), policy.activeElapsedMs(1500L)))
        policy.onPointer(1600L, null)
        assertEquals(listOf(false, null, null, 0L), listOf(policy.active, policy.activeSource, policy.activeDirection, policy.activeElapsedMs(1700L)))
        policy.onPointer(1700L, code)
        policy.onPointer(1949L, code)
        assertFalse(policy.active)
        policy.onPointer(1950L, code)
        assertEquals(listOf(true, 0L), listOf(policy.active, policy.activeElapsedMs(1950L)))
        val reversal = HotZoneDwellPolicy()
        reversal.onPointer(0L, reverse)
        reversal.onPointer(100L, code)
        reversal.onPointer(349L, code)
        assertFalse(reversal.active)
        reversal.onPointer(350L, code)
        assertEquals(listOf(true, down), listOf(reversal.active, reversal.activeDirection))
        reversal.onPointer(400L, reverse)
        assertEquals(listOf(false, null, null), listOf(reversal.active, reversal.activeDirection, reversal.activeSource))
        reversal.onPointer(649L, reverse)
        assertFalse(reversal.active)
        reversal.onPointer(650L, reverse)
        assertEquals(listOf(true, up, 0L), listOf(reversal.active, reversal.activeDirection, reversal.activeElapsedMs(650L)))
        val chaining = HotZoneDwellPolicy()
        chaining.onPointer(0L, code)
        chaining.onPointer(250L, code)
        chaining.onPointer(300L, downOuterDecision())
        assertEquals(listOf(true, outer, down, 50L), listOf(chaining.active, chaining.activeSource, chaining.activeDirection, chaining.activeElapsedMs(300L)))
        chaining.onPointer(320L, code)
        assertEquals(listOf(true, inner, 70L), listOf(chaining.active, chaining.activeSource, chaining.activeElapsedMs(320L)))
        val wheel = HotZoneDwellPolicy()
        wheel.onPointer(0L, code)
        wheel.onPointer(250L, code)
        wheel.onWheel(300L)
        assertEquals(listOf(false, null, null, 0L), listOf(wheel.active, wheel.activeSource, wheel.activeDirection, wheel.activeElapsedMs(350L)))
        assertInactiveAfter(wheel, listOf(450L, 599L, 600L, 849L), code)
        wheel.onPointer(850L, code)
        assertEquals(listOf(true, inner, 0L, 50L), listOf(wheel.active, wheel.activeSource, wheel.activeElapsedMs(850L), wheel.activeElapsedMs(900L)))
        val longSuppression = HotZoneDwellPolicy(dwellMs = 100L, wheelSuppressMs = 500L)
        longSuppression.onPointer(0L, code)
        longSuppression.onPointer(100L, code)
        longSuppression.onWheel(200L)
        assertInactiveAfter(longSuppression, listOf(699L, 799L), code)
        longSuppression.onPointer(800L, code)
        assertTrue(longSuppression.active)
        val longDwell = HotZoneDwellPolicy(dwellMs = 250L, wheelSuppressMs = 100L)
        longDwell.onPointer(0L, code)
        longDwell.onPointer(250L, code)
        longDwell.onWheel(300L)
        assertInactiveAfter(longDwell, listOf(400L, 649L), code)
        longDwell.onPointer(650L, code)
        assertTrue(longDwell.active)
        val dwelling = HotZoneDwellPolicy()
        dwelling.onPointer(0L, code)
        assertFalse(dwelling.active)
        dwelling.onWheel(100L)
        assertInactiveAfter(dwelling, listOf(300L, 400L, 649L), code)
        dwelling.onPointer(650L, code)
        assertTrue(dwelling.active)
        listOf(listOf(200L, 399L, 400L, 649L) to 650L, listOf(350L, 649L) to 650L, listOf(450L, 699L) to 700L).forEach { (before, activateAt) ->
            val suppressed = HotZoneDwellPolicy(dwellMs = 250L, wheelSuppressMs = 300L)
            suppressed.onWheel(100L)
            assertInactiveAfter(suppressed, before, code)
            suppressed.onPointer(activateAt, code)
            assertTrue(suppressed.active)
        }
        val reset = HotZoneDwellPolicy()
        reset.onPointer(0L, code)
        reset.onPointer(250L, code)
        reset.onWheel(300L)
        reset.reset(1000L)
        assertEquals(listOf(false, null, null, 0L), listOf(reset.active, reset.activeSource, reset.activeDirection, reset.activeElapsedMs(2000L)))
        reset.onPointer(1000L, code)
        assertFalse(reset.active)
        reset.onPointer(1250L, code)
        assertTrue(reset.active)
    }
    @Test
    fun `scroll speed ramps monotonically clamps inputs and caps at maximum`() {
        val initial = 500f
        val maximum = 1800f
        assertEquals(listOf(initial, initial, maximum, maximum), listOf(scrollSpeedPxPerSecond(initial, maximum, 0L, 0f), scrollSpeedPxPerSecond(initial, maximum, 0L, 1f), scrollSpeedPxPerSecond(initial, maximum, 1500L, 1f), scrollSpeedPxPerSecond(initial, maximum, 9000L, 1f)))
        val elapsed = (0L..3000L step 100L).map { scrollSpeedPxPerSecond(initial, maximum, it, 1f) }
        assertTrue(scrollSpeedPxPerSecond(initial, maximum, 0L, 1f) < maximum * 0.5f && elapsed == elapsed.sorted() && elapsed.first() >= initial && elapsed.last() <= maximum && elapsed.zipWithNext().any { (a, b) -> b > a })
        val edge = (0..10).map { scrollSpeedPxPerSecond(initial, maximum, 750L, it / 10f) }
        assertTrue(edge == edge.sorted() && edge.first() >= initial && edge.last() <= maximum && edge.zipWithNext().all { (a, b) -> b > a })
        val smallInitial = 5f
        val smallMax = 18f
        assertEquals(listOf(smallInitial, smallInitial, smallMax), listOf(scrollSpeedPxPerSecond(smallInitial, smallMax, -100L, 0.5f), scrollSpeedPxPerSecond(smallInitial, smallMax, 0L, -2f), scrollSpeedPxPerSecond(smallInitial, smallMax, 10_000L, 5f)))
        (0L..4000L step 73L).forEach { elapsedMs -> (0..12).forEach { edgeIndex -> assertTrue(scrollSpeedPxPerSecond(smallInitial, smallMax, elapsedMs, edgeIndex / 10f) in smallInitial..smallMax) } }
    }
    @Test
    fun `coordinator chains inner to outer without redwell keeps counter held and stop releases`() = runBlocking {
        val host = scroller(scrollMax = 2f, lineHeightPx = 16f)
        val coordinator = DragAutoScrollCoordinator(host, HotZoneDwellPolicy())
        val pointer = SelectionPoint(200f, 290f)
        var nowMs = 1_000L
        var limitFrame = -1
        var outerFrame = -1
        var lastInnerElapsed = -1L
        var outerElapsed = -1L
        for (frame in 0 until 160) {
            coordinator.onFrame(nowMs * 1_000_000L, pointer, 1f, dragInProgress = true)
            if (limitFrame < 0 && host.scrollOffset >= host.scrollMax) limitFrame = frame
            if (outerFrame < 0 && host.outerScrollCalls.isNotEmpty()) {
                outerFrame = frame
                outerElapsed = coordinator.dwellPolicy.activeElapsedMs(nowMs)
            }
            if (host.scrollCalls.isNotEmpty() && coordinator.activeSource == inner) lastInnerElapsed = coordinator.dwellPolicy.activeElapsedMs(nowMs)
            if (outerFrame >= 0) break
            nowMs += 16
        }
        assertTrue(host.scrollCalls.isNotEmpty() && limitFrame >= 0 && outerFrame >= 0 && outerFrame <= limitFrame + 1)
        assertEquals(outer, host.events.last().source)
        assertTrue(lastInnerElapsed > 0L && outerElapsed > lastInnerElapsed)
        assertEquals(listOf(1, 1, true, true, outer, down), listOf(host.acquires, host.value, coordinator.counterHeld, coordinator.autoScrollActive, coordinator.activeSource, coordinator.activeDirection))
        coordinator.stop()
        assertEquals(listOf(0, 1, false, false), listOf(host.value, host.releases, coordinator.counterHeld, coordinator.autoScrollActive))
        coordinator.stop()
        assertEquals(1, host.releases)
    }
    @Test
    fun `coordinator pointer leaving hot zone and drag end stop auto scroll release counter and restart cleanly`() = runBlocking {
        val leaveHost = scroller(scrollMax = 100f)
        val leaving = DragAutoScrollCoordinator(leaveHost)
        val nowMs = runAutoScrollFrames(leaving, SelectionPoint(200f, 290f)) { leaveHost.scrollCalls.isNotEmpty() }
        assertTrue(leaveHost.scrollCalls.isNotEmpty())
        assertEquals(listOf(1, true), listOf(leaveHost.value, leaving.autoScrollActive))
        leaving.onFrame((nowMs + 16) * 1_000_000L, SelectionPoint(200f, 150f), 1f, dragInProgress = true)
        val callsAfterLeave = leaveHost.scrollCalls.size
        assertEquals(listOf(false, 0), listOf(leaving.autoScrollActive, leaveHost.value))
        leaving.onFrame((nowMs + 32) * 1_000_000L, SelectionPoint(200f, 150f), 1f, dragInProgress = true)
        assertEquals(callsAfterLeave, leaveHost.scrollCalls.size)
        val host = scroller(scrollMax = 400f)
        val coordinator = DragAutoScrollCoordinator(host)
        val pointer = SelectionPoint(200f, 290f)
        val endMs = runAutoScrollFrames(coordinator, pointer) { host.scrollCalls.isNotEmpty() }
        assertTrue(host.scrollCalls.isNotEmpty())
        assertEquals(1, host.value)
        val callsAtEnd = host.scrollCalls.size
        coordinator.onFrame((endMs + 16) * 1_000_000L, pointer, 1f, dragInProgress = false)
        assertEquals(listOf(0, host.acquires, host.releases, false), listOf(host.value, host.acquires, host.releases, coordinator.autoScrollActive))
        coordinator.onFrame((endMs + 32) * 1_000_000L, pointer, 1f, dragInProgress = false)
        assertEquals(callsAtEnd, host.scrollCalls.size)
        runAutoScrollFrames(coordinator, pointer, startMs = endMs + 48) { host.scrollCalls.size > callsAtEnd }
        assertEquals(1, host.value)
        coordinator.stop()
        assertEquals(listOf(0, host.acquires, host.releases), listOf(host.value, host.acquires, host.releases))
    }
    @Test
    fun `coordinator wheel suppression releases counter and requires full redwell`() = runBlocking {
        val host = scroller(scrollMax = 400f)
        val coordinator = DragAutoScrollCoordinator(host, HotZoneDwellPolicy())
        val pointer = SelectionPoint(200f, 290f)
        val wheelMs = runAutoScrollFrames(coordinator, pointer) { host.scrollCalls.isNotEmpty() }
        assertTrue(host.scrollCalls.isNotEmpty())
        assertEquals(listOf(1, true), listOf(host.value, coordinator.counterHeld))
        val callsAtWheel = host.scrollCalls.size
        coordinator.onWheel(wheelMs)
        assertEquals(listOf(false, false, 0, 1), listOf(coordinator.autoScrollActive, coordinator.counterHeld, host.value, host.releases))
        val resumedAt = runAutoScrollFrames(coordinator, pointer, startMs = wheelMs + 16, maxFrames = 80, onFrame = { nowMs ->
            if (host.scrollCalls.size <= callsAtWheel) assertFalse("must not activate before suppression plus dwell at ${nowMs - wheelMs}ms", coordinator.autoScrollActive)
        }) { host.scrollCalls.size > callsAtWheel }
        assertTrue(resumedAt - wheelMs >= 550L)
        assertEquals(listOf(2, 1, true), listOf(host.acquires, host.value, coordinator.dwellPolicy.active))
    }
    @Test
    fun `auto scroll strict raw pointer gutter middle near edge composer reserve and inner zone decisions`() {
        val outerList = SelectionRect(0f, 0f, 400f, 480f)
        val innerRect = SelectionRect(50f, 100f, 350f, 400f)
        fun strict(pointer: SelectionPoint, inner: SelectionRect? = innerRect, innerScrollable: Boolean = true, innerUp: Boolean = true, innerDown: Boolean = true) =
            decide(pointer, outerList, inner, innerScrollable, innerUp, innerDown, true, true, 50f, 40f)
        assertNull(strict(SelectionPoint(20f, 250f)))
        assertDecision(strict(SelectionPoint(20f, 20f)), outer, up, 0.5f)
        assertDecision(strict(SelectionPoint(20f, 460f)), outer, down, 0.5f)
        assertDecision(strict(SelectionPoint(100f, 520f)), outer, down, 1f)
        assertDecision(strict(SelectionPoint(100f, 490f)), outer, down, 1f)
        assertDecision(strict(SelectionPoint(100f, 120f)), inner, up, 0.6f)
        assertNull(strict(SelectionPoint(20f, 120f)))
        assertNull(strict(SelectionPoint(50f, 250f)))
        assertNull(strict(SelectionPoint(100f, 400f)))
        val innerBottom = SelectionRect(50f, 100f, 350f, 470f)
        assertDecision(strict(SelectionPoint(100f, 450f), innerBottom, innerDown = false), outer, down, 0.25f)
        assertDecision(strict(SelectionPoint(100f, 450f), innerBottom), inner, down, (450f - (470f - 50f)) / 50f)
        assertDecision(strict(SelectionPoint(100f, 450f), innerBottom, innerScrollable = false), outer, down, 0.25f)
    }
    @Test
    fun `auto scroll coordinator uses snapshot outer clip strict inner selection and keeps dwell speed chaining`() = runBlocking {
        val outerRect = SelectionRect(0f, 0f, 400f, 480f)
        val gutterHost = FakeAutoScrollHost(text = "line0\nline1\nline2\nline3", scrollable = true, scrollMax = 2f, bounds = SelectionRect(50f, 100f, 350f, 470f), outerBounds = outerRect, lineHeightPx = 16f, canScrollUp = true, canScrollDown = true)
        val gutter = DragAutoScrollCoordinator(gutterHost, HotZoneDwellPolicy())
        repeat(20) { frame -> gutter.onFrame((1_000L + frame * 16) * 1_000_000L, SelectionPoint(20f, 250f), 1f, dragInProgress = true) }
        assertEquals(listOf(0, 0, false, 0), listOf(gutterHost.scrollCalls.size, gutterHost.outerScrollCalls.size, gutter.autoScrollActive, gutterHost.value))
        gutter.stop()
        val outerAt = runAutoScrollFrames(gutter, SelectionPoint(20f, 460f)) { gutterHost.outerScrollCalls.isNotEmpty() }
        assertTrue(outerAt >= 1_250L)
        assertEquals(listOf(1, 1, true, true, outer, down), listOf(gutterHost.acquires, gutterHost.value, gutter.counterHeld, gutter.autoScrollActive, gutter.activeSource, gutter.activeDirection))
        assertEquals(outer, gutterHost.events.last().source)
        gutter.stop()
        assertEquals(listOf(0, 1, false), listOf(gutterHost.value, gutterHost.releases, gutter.counterHeld))
        val composerHost = FakeAutoScrollHost(text = "line0\nline1", scrollable = true, scrollMax = 20f, bounds = SelectionRect(50f, 100f, 350f, 470f), outerBounds = outerRect, canScrollUp = true, canScrollDown = true)
        val composer = DragAutoScrollCoordinator(composerHost, HotZoneDwellPolicy())
        runAutoScrollFrames(composer, SelectionPoint(100f, 520f)) { composerHost.outerScrollCalls.isNotEmpty() }
        assertTrue(composerHost.outerScrollCalls.isNotEmpty())
        assertEquals(outer to down, composerHost.events.last().let { it.source to it.direction })
        composer.stop()
        val chainHost = FakeAutoScrollHost(text = "line0\nline1\nline2\nline3", scrollable = true, scrollMax = 2f, bounds = SelectionRect(50f, 100f, 350f, 470f), outerBounds = outerRect, lineHeightPx = 16f, canScrollUp = true, canScrollDown = true)
        val chain = DragAutoScrollCoordinator(chainHost, HotZoneDwellPolicy())
        runAutoScrollFrames(chain, SelectionPoint(100f, 460f), maxFrames = 300) { chainHost.outerScrollCalls.isNotEmpty() }
        assertTrue(chainHost.scrollCalls.isNotEmpty() && chainHost.outerScrollCalls.isNotEmpty())
        assertEquals(listOf(outer, down, 1, true, true), listOf(chainHost.events.last().source, chainHost.events.last().direction, chainHost.value, chain.counterHeld, chain.autoScrollActive))
        assertTrue(chainHost.events.any { it.source == inner && it.direction == down })
        chain.stop()
        assertEquals(listOf(0, 1, false), listOf(chainHost.value, chainHost.releases, chain.counterHeld))
    }
    @Test
    fun `inner pinned boundary uses visible member geometry snapshot`() {
        val rig = GeometryRig(host = SelectionRect(0f, 0f, 400f, 400f), outer = SelectionRect(0f, 0f, 400f, 380f))
        val hidden = rowBlock("hidden", "h0\nh1")
        val visible = rowBlock("visible", "a0\na1\na2")
        val probe = FakeTextProbe(400f, 120f) { p -> listOf(0, 3, 6)[(p.y / 40f).toInt().coerceIn(0, 2)] + (p.x / 20f).toInt().coerceIn(0, 2) }
        val blocks = listOf(rig.block(hidden, SelectionRect(0f, -60f, 400f, -20f), viewportKey = "tool"), rig.block(visible, SelectionRect(0f, 140f, 400f, 260f), probe, lineHeightPx = 40f, viewportKey = "tool"))
        val container = rig.container("tool", SelectionContainerKind.TOOL_OUTPUT, SelectionRect(0f, 100f, 400f, 300f), viewportKey = "tool")
        val snapshot = rig.snapshot(SelectionDocument(listOf(hidden, visible)), blocks, listOf(container))
        assertEquals(listOf(false, true), snapshot.container("tool")!!.members.map { it.visible })
        val indexOf = { block: SelectionBlock -> CodeTextIndex(block.text) }
        val snapOf = { _: String, text: String, offset: Int, biasAfter: Boolean -> snapOffsetToGrapheme(text, offset, biasAfter) }
        assertEquals(listOf(SelectionEndpoint("m", "visible", 2), SelectionEndpoint("m", "visible", 8)), listOf(pinnedBoundaryFocus(snapshot, "tool", ScrollDirection.UP, SelectionPoint(40f, 100f), indexOf, snapOf), pinnedBoundaryFocus(snapshot, "tool", ScrollDirection.DOWN, SelectionPoint(500f, 300f), indexOf, snapOf)))
    }
    private fun scroller(text: String = "line1\nline2\nline3\nline4\nline5", scrollMax: Float, lineHeightPx: Float = 20f) = FakeAutoScrollHost(text = text, scrollable = true, scrollOffset = 0f, scrollMax = scrollMax, bounds = viewport, lineHeightPx = lineHeightPx, visibleLineCount = 3)
}
