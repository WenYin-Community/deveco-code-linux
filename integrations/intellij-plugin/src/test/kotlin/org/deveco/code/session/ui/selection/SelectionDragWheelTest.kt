package org.deveco.code.session.ui.selection

import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.Density
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectionDragWheelTest {
    @Test
    fun `drag started in one code block scrolls hovered viewport zero delta consumes and non drag wheel is untouched`() {
        val document = SelectionDocument(listOf(block("c1", "line1\nline2", kind = SelectionBlockKind.CODE, messageId = "m"), block("c2", "line3\nline4", kind = SelectionBlockKind.CODE, messageId = "m")))
        val outerDeltas = mutableListOf<Float>()
        val controller = selectionController(outerDeltas)
        val scroll1 = ScrollState(0)
        val scroll2 = ScrollState(0)
        controller.updateDocument(document)
        registerPort(controller, "c1", SelectionRect(0f, 0f, 400f, 120f), scroll1)
        registerPort(controller, "c2", SelectionRect(0f, 160f, 400f, 280f), scroll2)
        assertEquals(listOf(false, 0, true), listOf(controller.onWheelDuringDrag(SelectionPoint(100f, 50f), deltaY = 2f), scroll1.value, outerDeltas.isEmpty()))
        startDrag(controller, document, to = SelectionPoint(100f, 200f))
        assertEquals(listOf(true, 0, 40, true), listOf(controller.onWheelDuringDrag(SelectionPoint(100f, 200f), deltaY = 2f) && controller.onWheelDuringDrag(SelectionPoint(100f, 200f), deltaY = 0f), scroll1.value, scroll2.value, outerDeltas.isEmpty()))
        val singleOuter = mutableListOf<Float>()
        val single = selectionController(singleOuter)
        val onlyDocument = SelectionDocument(listOf(block("c1", "line1\nline2", kind = SelectionBlockKind.CODE, messageId = "m")))
        val scroll = ScrollState(0)
        single.updateDocument(onlyDocument)
        registerPort(single, "c1", SelectionRect(0f, 0f, 400f, 120f), scroll)
        assertEquals(listOf(false, 0, true), listOf(single.onWheelDuringDrag(SelectionPoint(100f, 50f), deltaY = 2f), scroll.value, singleOuter.isEmpty()))
        startDrag(single, onlyDocument, to = SelectionPoint(100f, 50f))
        assertEquals(listOf(true, 20, true), listOf(single.onWheelDuringDrag(SelectionPoint(100f, 50f), deltaY = 1f), scroll.value, singleOuter.isEmpty()))
    }
    @Test
    fun `drag wheel over non scrollable code or blank area scrolls outer list and scrollable tool output scrolls that viewport`() {
        val document = SelectionDocument(listOf(block("c1", "line1\nline2", kind = SelectionBlockKind.CODE, messageId = "m"), block("c2", "short", kind = SelectionBlockKind.CODE, messageId = "m"), block("md", "markdown", messageId = "m"), block("out1", "output", messageId = "m")))
        val outerDeltas = mutableListOf<Float>()
        val controller = selectionController(outerDeltas)
        val scroll1 = ScrollState(0)
        val scroll2 = scrollStateWithMax(0, 0)
        val toolScroll = ScrollState(0)
        controller.updateDocument(document)
        controller.registerBlock("md", FakeLayoutCoordinates(Rect.Zero), { null }, null)
        registerPort(controller, "c1", SelectionRect(0f, 0f, 400f, 120f), scroll1)
        registerPort(controller, "c2", SelectionRect(0f, 160f, 400f, 280f), scroll2)
        registerPort(controller, "tool", SelectionRect(0f, 300f, 400f, 420f), toolScroll)
        startDrag(controller, document, to = SelectionPoint(100f, 200f))
        assertTrue(controller.onWheelDuringDrag(SelectionPoint(100f, 200f), deltaY = 2f))
        assertEquals(listOf(40f, 0, 0), listOf(outerDeltas.single(), scroll1.value, scroll2.value))
        assertTrue(controller.onWheelDuringDrag(SelectionPoint(100f, 480f), deltaY = -1f))
        assertEquals(listOf(40f, -20f, 0, 0), listOf(outerDeltas[0], outerDeltas[1], scroll1.value, scroll2.value))
        assertTrue(controller.onWheelDuringDrag(SelectionPoint(100f, 350f), deltaY = 1.5f))
        assertEquals(listOf(0, 30, 40f, -20f), listOf(scroll1.value, toolScroll.value, outerDeltas[0], outerDeltas[1]))
    }
    @Test
    fun `drag wheel outside right falls back to outer while inside code and tool viewports use scaled pixels`() {
        val document = SelectionDocument(listOf(block("c1", "line1\nline2", kind = SelectionBlockKind.CODE, messageId = "m"), block("out1", "line0\nline1\nline2", messageId = "m")))
        val outerDeltas = mutableListOf<Float>()
        val controller = selectionController(outerDeltas)
        val codeScroll = scrollStateWithMax(0, 200)
        val toolScroll = scrollStateWithMax(0, 200)
        controller.updateDocument(document)
        registerPort(controller, "c1", SelectionRect(0f, 0f, 200f, 120f), codeScroll)
        registerPort(controller, "tool", SelectionRect(0f, 300f, 200f, 420f), toolScroll)
        startDrag(controller, document, to = SelectionPoint(100f, 350f))
        assertTrue(controller.onWheelDuringDrag(SelectionPoint(500f, 350f), deltaY = 2f))
        assertEquals(listOf(listOf(40f), 0, 0), listOf(outerDeltas, codeScroll.value, toolScroll.value))
        assertTrue(controller.onWheelDuringDrag(SelectionPoint(500f, 60f), deltaY = 1f))
        assertEquals(listOf(listOf(40f, 20f), 0, 0), listOf(outerDeltas, codeScroll.value, toolScroll.value))
        assertTrue(controller.onWheelDuringDrag(SelectionPoint(100f, 350f), deltaY = 2f))
        assertTrue(controller.onWheelDuringDrag(SelectionPoint(100f, 60f), deltaY = 2f))
        assertEquals(listOf(listOf(40f, 20f), 40, 40), listOf(outerDeltas, codeScroll.value, toolScroll.value))
        controller.dispose()
    }
    @Test
    fun `drag wheel non finite or zero delta consumes without scrolling and non scrollable uses outer`() {
        val document = SelectionDocument(listOf(block("c1", "line1\nline2", kind = SelectionBlockKind.CODE, messageId = "m"), block("c2", "short", kind = SelectionBlockKind.CODE, messageId = "m")))
        val outerDeltas = mutableListOf<Float>()
        val controller = selectionController(outerDeltas)
        val codeScroll = scrollStateWithMax(0, 200)
        val flatScroll = scrollStateWithMax(0, 0)
        controller.updateDocument(document)
        registerPort(controller, "c1", SelectionRect(0f, 0f, 200f, 120f), codeScroll)
        registerPort(controller, "c2", SelectionRect(0f, 160f, 200f, 280f), flatScroll)
        startDrag(controller, document, to = SelectionPoint(100f, 60f))
        assertTrue(controller.onWheelDuringDrag(SelectionPoint(100f, 60f), deltaY = Float.NaN) && controller.onWheelDuringDrag(SelectionPoint(100f, 60f), deltaY = 0f))
        assertEquals(listOf(0, 0, true), listOf(codeScroll.value, flatScroll.value, outerDeltas.isEmpty()))
        assertTrue(controller.onWheelDuringDrag(SelectionPoint(100f, 200f), deltaY = 2f))
        assertEquals(listOf(0, 0, 40f), listOf(codeScroll.value, flatScroll.value, outerDeltas.single()))
        assertTrue(controller.onWheelDuringDrag(SelectionPoint(100f, 450f), deltaY = Float.NaN))
        assertEquals(listOf(40f), outerDeltas)
        controller.dispose()
    }
    @Test
    fun `wheel remap frames refresh outside right focus cancel stops refresh and prune retains last valid selection`() {
        val document = SelectionDocument(listOf(block("b", "hello", messageId = "m")))
        val outerDeltas = mutableListOf<Float>()
        val controller = selectionController(outerDeltas)
        val blockCoordinates = FakeLayoutCoordinates(Rect(0f, 0f, 200f, 100f))
        controller.registerBlock("b", blockCoordinates, { null }, null, FakeTextProbe(200f, 100f) { 0 })
        controller.updateDocument(document)
        assertTrue(controller.onPointerDown(SelectionPoint(100f, 50f), document.endpoint("b", 4), inViewport = true))
        controller.onPointerMove(SelectionPoint(500f, 350f))
        assertEquals(listOf(4..5), controller.selectionRanges("b"))
        blockCoordinates.bounds = Rect(0f, 300f, 200f, 400f)
        assertTrue(controller.onWheelDuringDrag(SelectionPoint(500f, 350f), deltaY = 1f))
        assertEquals(listOf(20f), outerDeltas)
        runBlocking { controller.onAutoScrollFrame(1_000_000_000L, Density(1f)) }
        assertEquals(listOf(4..5), controller.selectionRanges("b"))
        runBlocking { controller.onAutoScrollFrame(1_016_000_000L, Density(1f)) }
        assertEquals(listOf(0..4), controller.selectionRanges("b"))
        assertTrue(controller.dragInProgress)
        val cancel = controller.onPointerCancel()
        assertEquals(listOf(true, false, true, listOf(0..4)), listOf((cancel as DragUp.End).wasDragging, controller.dragInProgress, controller.hasSelection, controller.selectionRanges("b")))
        blockCoordinates.bounds = Rect(0f, 0f, 200f, 100f)
        runBlocking {
            controller.onAutoScrollFrame(2_000_000_000L, Density(1f))
            controller.onAutoScrollFrame(2_016_000_000L, Density(1f))
        }
        assertEquals(listOf(0..4), controller.selectionRanges("b"))
        assertTrue(controller.onPointerDown(SelectionPoint(100f, 50f), document.endpoint("b", 4), inViewport = true))
        controller.onPointerMove(SelectionPoint(100f, 60f))
        assertTrue(controller.dragInProgress)
        assertEquals(listOf(0..4), controller.selectionRanges("b"))
        controller.notifyLayoutChanging()
        assertFalse(controller.dragInProgress)
        assertTrue(controller.hasSelection)
        assertEquals(listOf(0..4), controller.selectionRanges("b"))
        controller.dispose()
        val autoScrolling = mutableStateOf(0)
        val autoController = selectionController(autoScrolling = autoScrolling)
        val toolDocument = SelectionDocument(listOf(block("before", "before", messageId = "m"), block("out1", "line0\nline1\nline2", messageId = "m"), block("after", "after", messageId = "m")))
        autoController.updateDocument(toolDocument)
        autoController.registerBlock("before", FakeLayoutCoordinates(Rect(0f, 0f, 200f, 40f)), { null }, null, FakeTextProbe(200f, 40f) { 0 })
        autoController.registerBlock("out1", FakeLayoutCoordinates(Rect(0f, 300f, 200f, 420f)), { null }, "tool", FakeTextProbe(200f, 120f) { 8 })
        autoController.registerBlock("after", FakeLayoutCoordinates(Rect(0f, 460f, 200f, 500f)), { null }, null, FakeTextProbe(200f, 40f) { 0 })
        registerTestScrollPort(autoController, "auto-tool", SelectionContainerKind.TOOL_OUTPUT, SelectionRect(0f, 300f, 200f, 420f), scrollStateWithMax(0, 100), selectionViewportKey = "tool")
        assertTrue(autoController.onPointerDown(SelectionPoint(50f, 20f), toolDocument.endpoint("before", 0), inViewport = true))
        autoController.onPointerMove(SelectionPoint(100f, 410f))
        assertTrue(autoController.dragInProgress)
        val preserved = autoController.selectionRanges("before")
        runBlocking {
            var frameNanos = 1_000_000_000L
            while (autoScrolling.value == 0 && frameNanos < 2_000_000_000L) {
                autoController.onAutoScrollFrame(frameNanos, Density(1f))
                frameNanos += 16_000_000L
            }
        }
        assertEquals(1, autoScrolling.value)
        autoController.notifyLayoutChanging()
        assertEquals(listOf(0, false, true, preserved), listOf(autoScrolling.value, autoController.dragInProgress, autoController.hasSelection, autoController.selectionRanges("before")))
        autoController.dispose()
        val pruneOuter = mutableListOf<Float>()
        val prune = selectionController(pruneOuter)
        val pruneDocument = SelectionDocument(listOf(block("before", "before", messageId = "m"), block("out1", "line0\nline1\nline2", messageId = "m"), block("after", "after", messageId = "m")))
        prune.updateDocument(pruneDocument)
        prune.registerBlock("before", FakeLayoutCoordinates(Rect(0f, 0f, 200f, 40f)), { null }, null, FakeTextProbe(200f, 40f) { 0 })
        prune.registerBlock("out1", FakeLayoutCoordinates(Rect(0f, 60f, 200f, 140f)), { null }, "tool", FakeTextProbe(200f, 80f) { 8 })
        prune.registerBlock("after", FakeLayoutCoordinates(Rect(0f, 160f, 200f, 200f)), { null }, null, FakeTextProbe(200f, 40f) { p -> (p.x / 40f).toInt().coerceIn(0, 4) })
        registerTestScrollPort(prune, "tool-token", SelectionContainerKind.TOOL_OUTPUT, SelectionRect(0f, 60f, 200f, 140f), ScrollState(0), selectionViewportKey = "tool")
        assertTrue(prune.onPointerDown(SelectionPoint(50f, 20f), pruneDocument.endpoint("before", 0), inViewport = true))
        prune.onPointerMove(SelectionPoint(180f, 180f))
        assertEquals(listOf(true, listOf(0..6), listOf(0..17)), listOf(prune.dragInProgress, prune.selectionRanges("before"), prune.selectionRanges("out1")))
        prune.unregisterScrollPort("tool-token")
        assertEquals(listOf(null, listOf(0..6), listOf(0..17)), listOf(prune.geometrySnapshot().container("tool"), prune.selectionRanges("before"), prune.selectionRanges("out1")))
        val pruneCancel = prune.onPointerCancel()
        assertEquals(listOf(true, false, true, listOf(0..6), listOf(0..17)), listOf((pruneCancel as DragUp.End).wasDragging, prune.dragInProgress, prune.hasSelection, prune.selectionRanges("before"), prune.selectionRanges("out1")))
        prune.dispose()
    }
    @Test
    fun `strict drag wheel requires raw pointer strictly inside clipped scrollable viewport and consumes outer fallback`() {
        val toolMembers = listOf(ContainerMember("out", 18f, true, CodeViewport(0, 1)))
        val tool = port("tool", SelectionContainerKind.TOOL_OUTPUT, SelectionRect(50f, 40f, 350f, 240f), axis(GeometryAxis.VERTICAL, canNeg = true, canPos = true), members = toolMembers)
        val code = port("code", SelectionContainerKind.CODE_BLOCK, SelectionRect(50f, 260f, 350f, 380f), axis(GeometryAxis.VERTICAL, canNeg = false, canPos = true), members = listOf(ContainerMember("code", 18f, true, CodeViewport(0, 2))), order = 1)
        val composer = port("composer", SelectionContainerKind.COMPOSER, SelectionRect(50f, 385f, 350f, 425f), axis(GeometryAxis.VERTICAL, canNeg = true, canPos = true), order = 2)
        val snap = snapshot(listOf(tool, code, composer), occlusions = listOf(SelectionRect(300f, 60f, 340f, 100f)))
        val cases = listOf(
            Triple(SelectionPoint(100f, 100f), 2f, DragWheelResolution.Inner("tool", 36f)), Triple(SelectionPoint(100f, 239f), 2f, DragWheelResolution.Inner("tool", 36f)),
            Triple(SelectionPoint(20f, 100f), 2f, DragWheelResolution.Outer(40f)), Triple(SelectionPoint(50f, 100f), 2f, DragWheelResolution.Outer(40f)),
            Triple(SelectionPoint(100f, 40f), 2f, DragWheelResolution.Outer(40f)), Triple(SelectionPoint(100f, 520f), 2f, DragWheelResolution.Outer(40f)),
            Triple(SelectionPoint(100f, 490f), 2f, DragWheelResolution.Outer(40f)), Triple(SelectionPoint(320f, 80f), 2f, DragWheelResolution.Outer(40f)),
            Triple(SelectionPoint(100f, 100f), 0f, DragWheelResolution.Outer(0f)), Triple(SelectionPoint(100f, 100f), Float.NaN, DragWheelResolution.Outer(0f)),
            Triple(SelectionPoint(100f, 280f), 2.5f, DragWheelResolution.Inner("code", 45f)), Triple(SelectionPoint(100f, 280f), -2f, DragWheelResolution.Outer(-40f)),
            Triple(SelectionPoint(100f, 400f), 2f, DragWheelResolution.Outer(40f)),
        )
        cases.forEach { (point, delta, expected) -> assertEquals("$point delta=$delta", expected, resolveDragWheel(snap, point, delta)) }
        val small = port("small", SelectionContainerKind.TOOL_OUTPUT, SelectionRect(100f, 80f, 200f, 160f), axis(GeometryAxis.VERTICAL, canNeg = true, canPos = true), order = 3, members = toolMembers)
        val sameArea = port("b", SelectionContainerKind.TOOL_OUTPUT, SelectionRect(100f, 80f, 200f, 160f), axis(GeometryAxis.VERTICAL, canNeg = true, canPos = true), order = 2, members = toolMembers)
        val zero = port("zero", SelectionContainerKind.TOOL_OUTPUT, SelectionRect(50f, 40f, 50f, 240f), axis(GeometryAxis.VERTICAL, canNeg = true, canPos = true), order = 0, members = toolMembers)
        assertEquals(DragWheelResolution.Inner("small", 36f), resolveDragWheel(snapshot(listOf(tool, small)), SelectionPoint(150f, 120f), 2f))
        assertEquals(DragWheelResolution.Inner("b", 36f), resolveDragWheel(snapshot(listOf(tool, small, sameArea, zero)), SelectionPoint(150f, 120f), 2f))
        val flat = port("flat", SelectionContainerKind.TOOL_OUTPUT, SelectionRect(50f, 385f, 350f, 425f), axis(GeometryAxis.VERTICAL, canNeg = true, canPos = true, scrollable = false), order = 5, members = toolMembers)
        assertEquals(DragWheelResolution.Outer(40f), resolveDragWheel(snapshot(listOf(flat)), SelectionPoint(100f, 400f), 2f))
        val fallback = port("fallback", SelectionContainerKind.CODE_BLOCK, SelectionRect(10f, 10f, 110f, 110f), axis(GeometryAxis.VERTICAL, canNeg = true, canPos = true), order = 6, members = listOf(ContainerMember("f", 0f, true, CodeViewport(0, 1))))
        val nanLine = port("nan", SelectionContainerKind.TOOL_OUTPUT, SelectionRect(10f, 10f, 110f, 110f), axis(GeometryAxis.VERTICAL, canNeg = true, canPos = true), order = 7, members = listOf(ContainerMember("n", Float.NaN, true, CodeViewport(0, 1))))
        assertEquals(DragWheelResolution.Inner("fallback", 40f), resolveDragWheel(snapshot(listOf(fallback)), SelectionPoint(50f, 50f), 2f))
        assertEquals(DragWheelResolution.Inner("nan", 20f), resolveDragWheel(snapshot(listOf(nanLine)), SelectionPoint(50f, 50f), 1f))
    }
    @Test
    fun `tool output wheel policy preserves fresh handoff and same gesture edge block`() {
        val policy = ToolOutputWheelPolicy()
        assertEquals(ToolOutputWheelAction.HANDOFF, policy.decide(2f, canScroll = false, scrolling = false, uptimeMs = 100L))
        assertFalse(policy.ownsGesture)
        assertEquals(ToolOutputWheelAction.INNER_SCROLL, policy.decide(2f, canScroll = true, scrolling = false, uptimeMs = 150L))
        assertTrue(policy.ownsGesture)
        assertEquals(ToolOutputWheelAction.EDGE_BLOCK, policy.decide(2f, canScroll = false, scrolling = false, uptimeMs = 200L))
        assertTrue(policy.ownsGesture)
        assertEquals(ToolOutputWheelAction.HANDOFF, policy.decide(2f, canScroll = false, scrolling = false, uptimeMs = 251L))
        assertFalse(policy.ownsGesture)
        val scrolling = ToolOutputWheelPolicy()
        assertEquals(ToolOutputWheelAction.EDGE_BLOCK, scrolling.decide(2f, canScroll = false, scrolling = true, uptimeMs = 10L))
        assertEquals(ToolOutputWheelAction.HANDOFF, scrolling.decide(0f, canScroll = false, scrolling = false, uptimeMs = 20L))
        assertTrue(scrolling.ownsGesture)
        val inner = ToolOutputWheelPolicy()
        assertEquals(ToolOutputWheelAction.INNER_SCROLL, inner.decide(2f, canScroll = true, scrolling = false, uptimeMs = 10L))
        assertEquals(ToolOutputWheelAction.HANDOFF, inner.decide(0f, canScroll = false, scrolling = false, uptimeMs = 20L))
        assertTrue(inner.ownsGesture)
        assertEquals(ToolOutputWheelAction.HANDOFF, inner.decide(2f, canScroll = false, scrolling = false, uptimeMs = 100L))
        assertFalse(inner.ownsGesture)
    }
    @Test
    fun `controller drag wheel dispatches strict routes and consume semantics`() {
        val outerDeltas = mutableListOf<Float>()
        val controller = selectionController(outerDeltas)
        val doc = SelectionDocument(listOf(block("out", "out0\nout1", messageId = "m")))
        controller.updateDocument(doc)
        val toolScroll = scrollStateWithMax(0, 200)
        val composerScroll = scrollStateWithMax(0, 100)
        controller.registerBlock("out", FakeLayoutCoordinates(Rect(50f, 40f, 350f, 240f)), { null }, "tool", FakeTextProbe(300f, 40f) { p -> p.x.toInt().coerceIn(0, 9) })
        registerTestScrollPort(controller, "tool-token", SelectionContainerKind.TOOL_OUTPUT, SelectionRect(50f, 40f, 350f, 240f), toolScroll, selectionViewportKey = "tool")
        registerTestScrollPort(controller, "composer-token", SelectionContainerKind.COMPOSER, SelectionRect(50f, 360f, 350f, 420f), composerScroll)
        assertFalse(controller.onWheelDuringDrag(SelectionPoint(100f, 100f), 2f))
        assertTrue(controller.onPointerDown(SelectionPoint(50f, 20f), doc.endpoint("out", 0), inViewport = true))
        controller.onPointerMove(SelectionPoint(100f, 100f))
        assertTrue(controller.dragInProgress)
        assertTrue(controller.onWheelDuringDrag(SelectionPoint(100f, 100f), 2f))
        assertEquals(listOf(40, true), listOf(toolScroll.value, outerDeltas.isEmpty()))
        assertTrue(controller.onWheelDuringDrag(SelectionPoint(20f, 100f), 2f) && controller.onWheelDuringDrag(SelectionPoint(100f, 380f), 2f) && controller.onWheelDuringDrag(SelectionPoint(500f, 100f), 2f))
        assertEquals(listOf(40, 3, 120f, 0), listOf(toolScroll.value, outerDeltas.size, outerDeltas.sum(), composerScroll.value))
        assertTrue(controller.onWheelDuringDrag(SelectionPoint(100f, 100f), 0f) && controller.onWheelDuringDrag(SelectionPoint(100f, 100f), Float.NaN))
        assertEquals(listOf(40, 3), listOf(toolScroll.value, outerDeltas.size))
        controller.onPointerCancel()
        assertTrue(controller.onWheelDuringDrag(SelectionPoint(100f, 380f), 2f).not())
        assertEquals(listOf(40, 3, 0), listOf(toolScroll.value, outerDeltas.size, composerScroll.value))
        controller.dispose()
    }
    @Test
    fun `drag wheel delta prefers vertical axis and falls back to horizontal with zero and NaN preserved`() {
        assertEquals(listOf(2f, -2f, 4f, -3f, 0f), listOf(dragWheelDelta(Offset(9f, 2f)), dragWheelDelta(Offset(9f, -2f)), dragWheelDelta(Offset(4f, 0f)), dragWheelDelta(Offset(-3f, 0f)), dragWheelDelta(Offset.Zero)))
        assertTrue(dragWheelDelta(Offset(9f, Float.NaN)).isNaN())
        assertTrue(dragWheelDelta(Offset(Float.NaN, 0f)).isNaN())
    }
    @Test
    fun `during drag x only wheel scrolls inner viewport and outer fallback`() {
        val document = SelectionDocument(listOf(block("c1", "line1\nline2", kind = SelectionBlockKind.CODE, messageId = "m")))
        val outerDeltas = mutableListOf<Float>()
        val controller = selectionController(outerDeltas)
        val codeScroll = scrollStateWithMax(0, 200)
        controller.updateDocument(document)
        registerPort(controller, "c1", SelectionRect(0f, 0f, 200f, 120f), codeScroll)
        assertFalse(controller.onWheelDuringDrag(SelectionPoint(100f, 60f), dragWheelDelta(Offset(2f, 0f))))
        assertEquals(listOf(0, true), listOf(codeScroll.value, outerDeltas.isEmpty()))
        startDrag(controller, document, to = SelectionPoint(100f, 60f))
        assertTrue(controller.onWheelDuringDrag(SelectionPoint(100f, 60f), dragWheelDelta(Offset(2f, 0f))))
        assertEquals(listOf(40, 0), listOf(codeScroll.value, outerDeltas.size))
        assertTrue(controller.onWheelDuringDrag(SelectionPoint(500f, 60f), dragWheelDelta(Offset(-1.5f, 0f))))
        assertEquals(listOf(40, listOf(-30f)), listOf(codeScroll.value, outerDeltas))
        controller.dispose()
    }
    private fun registerPort(controller: HostConversationSelectionController, key: String, bounds: SelectionRect, scrollState: ScrollState) =
        registerTestScrollPort(controller, "viewport:$key", if (key == "tool") SelectionContainerKind.TOOL_OUTPUT else SelectionContainerKind.CODE_BLOCK, bounds, scrollState, selectionViewportKey = key)
    private fun startDrag(controller: HostConversationSelectionController, document: SelectionDocument, to: SelectionPoint) {
        assertTrue(controller.onPointerDown(SelectionPoint(50f, 20f), document.endpoint("c1", 0), inViewport = true))
        controller.onPointerMove(to)
        assertTrue(controller.dragInProgress)
    }
}
