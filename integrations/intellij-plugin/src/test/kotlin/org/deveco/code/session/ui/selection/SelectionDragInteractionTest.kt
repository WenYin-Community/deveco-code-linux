package org.deveco.code.session.ui.selection

import androidx.compose.foundation.ScrollState
import androidx.compose.ui.geometry.Rect
import org.deveco.code.session.model.conversation.AssistantContentState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectionDragInteractionTest {
    private val fixtureDocument = SelectionDocument(listOf(block("m:0", "0123456789", messageId = "m")))
    private val anchor = fixtureDocument.endpoint("m:0", 5)
    private val focus1 = fixtureDocument.endpoint("m:0", 10)
    private val focus2 = fixtureDocument.endpoint("m:0", 2)
    @Test
    fun `below threshold release is click threshold strictly exceeded drag lifecycle cancel layout reset and new down`() {
        val controller = SelectionDragController(4f)
        var focusCalls = 0
        val focusAt = { _: SelectionPoint -> focusCalls++; focus1 }
        assertEquals(listOf(true, SelectionDragPhase.PENDING, false, anchor, null), listOf(controller.onDown(SelectionPoint(10f, 10f), anchor), controller.phase, controller.dragInProgress, controller.anchor, controller.focus))
        assertEquals(listOf(DragMove.Pending, DragUp.Click(true), 0, SelectionDragPhase.IDLE, null, null), listOf(controller.onMove(SelectionPoint(13f, 10f), focusAt), controller.onUp(SelectionPoint(13f, 10f), focusAt), focusCalls, controller.phase, controller.anchor, controller.focus))
        val strict = SelectionDragController(4f)
        assertEquals(listOf(true, DragMove.Pending, DragMove.Pending, 0), listOf(strict.onDown(SelectionPoint(0f, 0f), anchor), strict.onMove(SelectionPoint(4f, 0f), focusAt), strict.onMove(SelectionPoint(0f, 3f), focusAt), focusCalls))
        assertEquals(listOf(DragMove.Updated(anchor, focus1), 1, SelectionDragPhase.DRAGGING), listOf(strict.onMove(SelectionPoint(4.1f, 0f), focusAt), focusCalls, strict.phase))
        val requested = mutableListOf<SelectionPoint>()
        var resolved: SelectionEndpoint? = focus1
        val dynamicFocus = { point: SelectionPoint -> requested += point; resolved }
        val dragging = SelectionDragController(4f)
        assertEquals(listOf(true, DragMove.Updated(anchor, focus1), SelectionPoint(15f, 10f), SelectionDragPhase.DRAGGING, true, anchor, focus1), listOf(dragging.onDown(SelectionPoint(10f, 10f), anchor), dragging.onMove(SelectionPoint(15f, 10f), dynamicFocus), requested.single(), dragging.phase, dragging.dragInProgress, dragging.anchor, dragging.focus))
        resolved = focus2
        assertEquals(listOf(DragMove.Updated(anchor, focus2), anchor, focus2), listOf(dragging.onMove(SelectionPoint(30f, 10f), dynamicFocus), dragging.anchor, dragging.focus))
        resolved = null
        assertEquals(listOf(DragMove.Updated(anchor, focus2), focus2), listOf(dragging.onMove(SelectionPoint(40f, 10f), dynamicFocus), dragging.focus))
        val reverse = SelectionDragController(4f)
        val afterAnchor = SelectionEndpoint("m", "m:0", 12)
        val beforeAnchor = SelectionEndpoint("m", "m:0", 1)
        val reverseFocus = { p: SelectionPoint -> if (p.x >= 100f) afterAnchor else beforeAnchor }
        assertEquals(listOf(true, DragMove.Updated(anchor, afterAnchor), DragMove.Updated(anchor, beforeAnchor), anchor, beforeAnchor), listOf(reverse.onDown(SelectionPoint(50f, 10f), anchor), reverse.onMove(SelectionPoint(120f, 10f), reverseFocus), reverse.onMove(SelectionPoint(10f, 10f), reverseFocus), reverse.anchor, reverse.focus))
        val nullFocus = SelectionDragController(4f)
        var nullable: SelectionEndpoint? = null
        val nullableFocus = { _: SelectionPoint -> nullable }
        assertEquals(listOf(true, DragMove.Updated(anchor, null), null), listOf(nullFocus.onDown(SelectionPoint(10f, 10f), anchor), nullFocus.onMove(SelectionPoint(20f, 10f), nullableFocus), nullFocus.focus))
        nullable = focus1
        assertEquals(DragMove.Updated(anchor, focus1), nullFocus.onMove(SelectionPoint(30f, 10f), nullableFocus))
        nullable = null
        assertEquals(DragMove.Updated(anchor, focus1), nullFocus.onMove(SelectionPoint(40f, 10f), nullableFocus))
        val lifecycle = SelectionDragController(4f)
        var resolvedLifecycle: SelectionEndpoint? = focus1
        val lifecycleFocus = { _: SelectionPoint -> resolvedLifecycle }
        lifecycle.onDown(SelectionPoint(10f, 10f), anchor)
        lifecycle.onMove(SelectionPoint(20f, 10f), lifecycleFocus)
        resolvedLifecycle = focus2
        assertEquals(listOf(DragUp.End(anchor, focus2, true), SelectionDragPhase.IDLE, false, anchor, focus2), listOf(lifecycle.onUp(SelectionPoint(30f, 10f), lifecycleFocus), lifecycle.phase, lifecycle.dragInProgress, lifecycle.anchor, lifecycle.focus))
        val nullUp = SelectionDragController(4f)
        assertTrue(nullUp.onDown(SelectionPoint(10f, 10f), anchor).also { nullUp.onMove(SelectionPoint(20f, 10f), lifecycleFocus) })
        assertEquals(listOf(DragUp.End(anchor, focus2, true), focus2), listOf(nullUp.onUp(SelectionPoint(30f, 10f)) { null }, nullUp.focus))
        fun dragged() = SelectionDragController(4f).also {
            it.onDown(SelectionPoint(10f, 10f), anchor)
            it.onMove(SelectionPoint(20f, 10f), lifecycleFocus)
        }
        val cancelled = dragged()
        assertEquals(listOf(DragUp.End(anchor, focus2, true), SelectionDragPhase.IDLE, false, focus2), listOf(cancelled.onCancel(), cancelled.phase, cancelled.dragInProgress, cancelled.focus))
        val pending = SelectionDragController(4f)
        pending.onDown(SelectionPoint(10f, 10f), anchor)
        assertEquals(listOf(DragUp.None, SelectionDragPhase.IDLE, null, null), listOf(pending.onCancel(), pending.phase, pending.anchor, pending.focus))
        val reset = dragged().also { it.onUp(SelectionPoint(20f, 10f), lifecycleFocus) }
        assertEquals(listOf(true, null), listOf(reset.onDown(SelectionPoint(30f, 30f), focus2), reset.focus))
        reset.onMove(SelectionPoint(40f, 30f), lifecycleFocus)
        reset.reset()
        assertEquals(listOf(SelectionDragPhase.IDLE, null, null), listOf(reset.phase, reset.anchor, reset.focus))
        var countingCalls = 0
        val counting = { _: SelectionPoint -> countingCalls++; focus1 }
        assertEquals(listOf(DragMove.None, DragUp.Click(false), 0), listOf(reset.onMove(SelectionPoint(50f, 30f), counting), reset.onUp(SelectionPoint(50f, 30f), counting), countingCalls))
    }
    @Test
    fun `excluded and neutral presses drags reach content outside clicks and preserve anchors`() {
        val controller = SelectionDragController(4f)
        var focusCalls = 0
        val focusAt = { _: SelectionPoint -> focusCalls++; focus1 }
        assertEquals(listOf(false, SelectionDragPhase.IDLE, false, null), listOf(controller.onDown(SelectionPoint(10f, 10f), null, neutral = false), controller.phase, controller.dragInProgress, controller.anchor))
        assertEquals(listOf(DragMove.None, DragUp.Click(true)), listOf(controller.onMove(SelectionPoint(12f, 10f), focusAt), controller.onUp(SelectionPoint(12f, 10f), focusAt)))
        assertEquals(listOf(false, false, DragMove.None, false), listOf(controller.onDown(SelectionPoint(10f, 10f), null, neutral = false), controller.idleMovedBeyondThreshold, controller.onMove(SelectionPoint(12f, 10f), focusAt), controller.idleMovedBeyondThreshold))
        assertEquals(DragMove.None, controller.onMove(SelectionPoint(60f, 10f), focusAt))
        assertEquals(listOf(true, DragUp.Click(false)), listOf(controller.idleMovedBeyondThreshold, controller.onUp(SelectionPoint(60f, 10f), focusAt)))
        assertFalse(controller.idleMovedBeyondThreshold)
        controller.onDown(SelectionPoint(10f, 10f), null, neutral = false)
        assertEquals(DragUp.Click(true), controller.onUp(SelectionPoint(10f, 10f), focusAt))
        assertFalse(controller.idleMovedBeyondThreshold)
        controller.onDown(SelectionPoint(10f, 10f), null, neutral = false)
        assertEquals(listOf(DragMove.None, DragUp.Click(true)), listOf(controller.onMove(SelectionPoint(14f, 10f), focusAt), controller.onUp(SelectionPoint(14f, 10f), focusAt)))
        controller.onDown(SelectionPoint(10f, 10f), null, inViewport = false, neutral = false)
        controller.onMove(SelectionPoint(10f, 100f), focusAt)
        assertEquals(DragUp.Click(false), controller.onUp(SelectionPoint(10f, 100f), focusAt))
        controller.onDown(SelectionPoint(10f, 10f), null, inViewport = false, neutral = true)
        assertEquals(DragUp.Click(false), controller.onUp(SelectionPoint(10f, 10f), focusAt))
        controller.onDown(SelectionPoint(10f, 10f), anchor)
        assertEquals(listOf(DragMove.Updated(anchor, focus1), true, false), listOf(controller.onMove(SelectionPoint(60f, 10f), focusAt), controller.dragInProgress, controller.idleMovedBeyondThreshold))
        controller.onUp(SelectionPoint(60f, 10f), focusAt)
        assertEquals(listOf(false, 2), listOf(controller.idleMovedBeyondThreshold, focusCalls))
        val neutral = SelectionDragController(4f)
        var neutralFocusCalls = 0
        val neutralFocus = { _: SelectionPoint -> neutralFocusCalls++; focus1 }
        assertFalse(neutral.onDown(SelectionPoint(10f, 10f), null, neutral = true))
        assertEquals(listOf(SelectionDragPhase.NEUTRAL, false, DragMove.Pending), listOf(neutral.phase, neutral.dragInProgress, neutral.onMove(SelectionPoint(13f, 10f), neutralFocus)))
        assertEquals(DragUp.Click(true), neutral.onUp(SelectionPoint(13f, 10f), neutralFocus))
        var anchorCalls = 0
        neutral.onDown(SelectionPoint(10f, 10f), null, neutral = true)
        assertFalse(neutral.idleMovedBeyondThreshold)
        assertEquals(DragMove.None, neutral.onMove(SelectionPoint(60f, 10f), neutralFocus, { false }, { anchorCalls++; anchor }))
        assertEquals(listOf(true, SelectionDragPhase.NEUTRAL, false, null), listOf(neutral.idleMovedBeyondThreshold, neutral.phase, neutral.dragInProgress, neutral.anchor))
        assertEquals(DragUp.Click(false), neutral.onUp(SelectionPoint(60f, 10f), neutralFocus))
        assertEquals(listOf(0, 0, SelectionDragPhase.IDLE), listOf(neutralFocusCalls, anchorCalls, neutral.phase))
        val reach = SelectionDragController(4f)
        val requested = mutableListOf<SelectionPoint>()
        val reachFocus = { p: SelectionPoint -> requested += p; if (p.x < 50f) focus1 else focus2 }
        val anchorPoints = mutableListOf<SelectionPoint>()
        val anchorAt = { p: SelectionPoint -> anchorPoints += p; anchor }
        reach.onDown(SelectionPoint(0f, 0f), null, neutral = true)
        assertEquals(listOf(DragMove.Pending, SelectionDragPhase.NEUTRAL, 0), listOf(reach.onMove(SelectionPoint(4f, 0f), reachFocus, { true }, anchorAt), reach.phase, anchorPoints.size))
        assertEquals(DragMove.Updated(anchor, focus1), reach.onMove(SelectionPoint(30f, 0f), reachFocus, { it == SelectionPoint(30f, 0f) }, anchorAt))
        assertEquals(listOf(SelectionPoint(0f, 0f), SelectionPoint(30f, 0f), SelectionDragPhase.DRAGGING, false, anchor, focus1), listOf(anchorPoints.single(), requested.single(), reach.phase, reach.idleMovedBeyondThreshold, reach.anchor, reach.focus))
        assertEquals(DragMove.Updated(anchor, focus2), reach.onMove(SelectionPoint(80f, 0f), reachFocus, { false }, { error("re-resolved") }))
        assertEquals(DragUp.End(anchor, focus2, true), reach.onUp(SelectionPoint(80f, 0f), reachFocus))
        val directional = SelectionDragController(4f)
        val pressAnchor = SelectionEndpoint("m", "m:0", 2)
        val focusAfter = SelectionEndpoint("m", "m:0", 6)
        val focusBefore = SelectionEndpoint("m", "m:0", 0)
        val directionalFocus = { p: SelectionPoint -> if (p.y >= 50f) focusAfter else focusBefore }
        val pressAnchorAt = { p: SelectionPoint -> assertEquals(SelectionPoint(50f, 50f), p); pressAnchor }
        directional.onDown(SelectionPoint(50f, 50f), null, neutral = true)
        assertEquals(listOf(DragMove.Updated(pressAnchor, focusAfter), DragMove.Updated(pressAnchor, focusBefore)), listOf(directional.onMove(SelectionPoint(50f, 80f), directionalFocus, { true }, pressAnchorAt), directional.onMove(SelectionPoint(50f, 20f), directionalFocus, { true }, pressAnchorAt)))
        assertEquals(listOf(pressAnchor, focusBefore), listOf(directional.anchor, directional.focus))
        var outsideCalls = 0
        val outsideFocus = { _: SelectionPoint -> outsideCalls++; focus1 }
        val outside = SelectionDragController(4f)
        assertTrue(outside.onDown(SelectionPoint(10f, 10f), anchor, inViewport = false))
        assertEquals(listOf(SelectionDragPhase.PENDING, DragUp.Click(false), 0), listOf(outside.phase, outside.onUp(SelectionPoint(11f, 10f), outsideFocus), outsideCalls))
        val nonSelectable = SelectionDragController(4f)
        assertEquals(listOf(false, DragUp.Click(false)), listOf(nonSelectable.onDown(SelectionPoint(10f, 10f), null, inViewport = false), nonSelectable.onUp(SelectionPoint(10f, 10f), outsideFocus)))
        outside.onDown(SelectionPoint(10f, 10f), anchor)
        outside.onMove(SelectionPoint(20f, 10f), outsideFocus)
        outside.onUp(SelectionPoint(20f, 10f), outsideFocus)
        assertTrue(outside.onDown(SelectionPoint(30f, 30f), focus2))
        assertEquals(listOf(SelectionDragPhase.PENDING, focus2, null), listOf(outside.phase, outside.anchor, outside.focus))
    }
    @Test
    fun `selection active reversed drag click clear excluded blank and layout cancel`() {
        val state = SelectionSessionState(documentOf(userItem("u1", "hello")))
        val bodyAnchor = SelectionEndpoint("u1", "u1:user:body", 1)
        assertEquals(listOf(false, true, false), listOf(state.selectionActive, state.pointerDown(SelectionPoint(10f, 10f), bodyAnchor), state.selectionActive))
        assertTrue(state.pointerMove(SelectionPoint(30f, 10f)) { SelectionEndpoint("u1", "u1:user:body", 4) } is DragMove.Updated)
        assertEquals(listOf(true, true, "ell"), listOf(state.dragInProgress, state.selectionActive, state.serializeCurrent()))
        assertTrue(state.pointerUp(SelectionPoint(30f, 10f)) { SelectionEndpoint("u1", "u1:user:body", 4) } is DragUp.End)
        assertEquals(listOf(false, true, "ell"), listOf(state.dragInProgress, state.selectionActive, state.serializeCurrent()))
        state.clearSelection()
        val reversed = SelectionSessionState(documentOf(userItem("u1", "hello")))
        reversed.pointerDown(SelectionPoint(40f, 10f), SelectionEndpoint("u1", "u1:user:body", 4))
        reversed.pointerMove(SelectionPoint(10f, 10f)) { SelectionEndpoint("u1", "u1:user:body", 1) }
        assertEquals(listOf("ell", 1, 4), listOf(reversed.serializeCurrent(), reversed.selection!!.anchor.offset, reversed.selection!!.focus.offset))
        val click = SelectionSessionState(documentOf(userItem("u1", "hello")))
        selectBody(click, 0, 5)
        assertEquals(listOf(DragUp.Click(false), "hello"), listOf(click.pointerUp(SelectionPoint(1f, 1f)) { error("focus") }, click.serializeCurrent()))
        click.pointerDown(SelectionPoint(5f, 5f), anchor = null, inViewport = true, neutral = true)
        assertEquals(listOf(DragUp.Click(true), null, false), listOf(click.pointerUp(SelectionPoint(5f, 5f)) { error("focus") }, click.selection, click.selectionActive))
        selectBody(click, 0, 5)
        click.pointerDown(SelectionPoint(5f, 5f), SelectionEndpoint("u1", "u1:user:body", 2), inViewport = true)
        assertEquals(listOf(DragUp.Click(true), null), listOf(click.pointerUp(SelectionPoint(6f, 5f)) { error("focus") }, click.selection))
        val blank = SelectionSessionState(documentOf(userItem("u1", "hello")))
        selectBody(blank, 0, 5)
        blank.pointerDown(SelectionPoint(5f, 5f), anchor = null, inViewport = true)
        assertEquals(listOf(DragMove.None, true, false, DragUp.Click(false), false, "hello"), listOf(blank.pointerMove(SelectionPoint(80f, 5f)) { error("no focus") }, blank.idleMovedBeyondThreshold, blank.dragInProgress, blank.pointerUp(SelectionPoint(80f, 5f)) { error("no focus") }, blank.idleMovedBeyondThreshold, blank.serializeCurrent()))
        val neutral = SelectionSessionState(documentOf(userItem("u1", "hello")), dragThresholdPx = 4f)
        selectBody(neutral, 0, 5)
        neutral.pointerDown(SelectionPoint(5f, 5f), anchor = null, inViewport = true, neutral = true)
        assertEquals(listOf(true, false), listOf(neutral.dragPending, neutral.dragInProgress))
        assertEquals(listOf(DragMove.None, true, false, true, DragUp.Click(false), "hello", false), listOf(neutral.pointerMove(SelectionPoint(80f, 5f), { error("no focus") }, { false }, { error("no anchor") }), neutral.idleMovedBeyondThreshold, neutral.dragInProgress, neutral.hasSelection, neutral.pointerUp(SelectionPoint(80f, 5f)) { error("no focus") }, neutral.serializeCurrent(), neutral.dragPending))
        val cancelled = SelectionSessionState(documentOf(userItem("u1", "hello")), dragThresholdPx = 4f)
        selectBody(cancelled, 0, 5)
        cancelled.pointerDown(SelectionPoint(5f, 5f), anchor = null, inViewport = true, neutral = true)
        cancelled.pointerMove(SelectionPoint(80f, 5f), { error("no focus") }, { false }, { error("no anchor") })
        cancelled.cancelDrag()
        assertEquals(listOf(false, false, "hello"), listOf(cancelled.dragPending, cancelled.dragInProgress, cancelled.serializeCurrent()))
        val layout = SelectionSessionState(documentOf(userItem("u1", "hello")))
        layout.pointerDown(SelectionPoint(10f, 10f), SelectionEndpoint("u1", "u1:user:body", 0))
        layout.pointerMove(SelectionPoint(40f, 10f)) { SelectionEndpoint("u1", "u1:user:body", 3) }
        assertEquals(listOf(true, "hel"), listOf(layout.dragInProgress, layout.serializeCurrent()))
        layout.cancelDrag()
        assertEquals(listOf(false, true, "hel"), listOf(layout.dragInProgress, layout.selectionActive, layout.serializeCurrent()))
        assertEquals(DragMove.None, layout.pointerMove(SelectionPoint(60f, 10f)) { error("no focus") })
        layout.cancelDrag()
        assertEquals("hel", layout.serializeCurrent())
    }
    @Test
    fun `streaming append soft break completion and replacement update selection`() {
        val state = SelectionSessionState(documentOf(agentItem("a1", "hello", AssistantContentState.Streaming)))
        select(state, "a1", "a1:md:0", 0, 5)
        state.updateDocument(documentOf(agentItem("a1", "hello world", AssistantContentState.Streaming)))
        assertEquals(listOf(0, 5, "hello"), listOf(state.selection!!.anchor.offset, state.selection!!.focus.offset, state.serializeCurrent()))
        val softStream = documentOf(agentItem("a1", "line1\nline2", AssistantContentState.Streaming))
        val softState = SelectionSessionState(softStream)
        val block = softStream.block("a1:md:0")!!
        assertEquals("line1\nline2", block.text)
        select(softState, "a1", "a1:md:0", 6, block.text.length)
        softState.updateDocument(documentOf(agentItem("a1", "line1\nline2", AssistantContentState.Completed)))
        assertEquals(listOf("line1 line2", "line2"), listOf(softState.document.block("a1:md:0")!!.text, softState.serializeCurrent()))
        val replaced = SelectionSessionState(documentOf(agentItem("a1", "answer")))
        select(replaced, "a1", "a1:md:0", 0, 6)
        replaced.updateDocument(documentOf(agentItem("a1", "completely different")))
        assertEquals(listOf(null, false), listOf(replaced.selection, replaced.selectionActive))
    }
    @Test
    fun `copy snapshot passes contributions retains selection and rendered text reports prune on dispose`() {
        val state = SelectionSessionState(documentOf(userItem("u1", "hello")))
        selectBody(state, 1, 4)
        val writes = mutableListOf<String>()
        val copied = state.copySelectionSnapshot(PlainTextClipboard { writes += it })
        assertEquals(listOf(CopyResult.Copied, "ell", "ell"), listOf(copied, writes.single(), state.serializeCurrent()))
        assertEquals(listOf(CopyResult.Failed, "ell"), listOf(state.copySelectionSnapshot(PlainTextClipboard { throw IllegalStateException("busy") }), state.serializeCurrent()))
        val retry = mutableListOf<String>()
        assertEquals(listOf(CopyResult.Copied, "ell"), listOf(state.copySelectionSnapshot(PlainTextClipboard { retry += it }), retry.single()))
        state.clearSelection()
        val emptyCalls = mutableListOf<String>()
        assertEquals(listOf(CopyResult.IgnoredEmpty, true), listOf(state.copySelectionSnapshot(PlainTextClipboard { emptyCalls += it }), emptyCalls.isEmpty()))
        val codeDoc = SelectionDocument(listOf(block("a1:md:0", "line1\nline2\nline3", kind = SelectionBlockKind.CODE, messageId = "a1")))
        val codeState = SelectionSessionState(codeDoc)
        codeState.setSelection(codeDoc.normalizeRange(SelectionEndpoint("a1", "a1:md:0", 0), SelectionEndpoint("a1", "a1:md:0", codeDoc.blocks.single().text.length))!!)
        val codeWrites = mutableListOf<String>()
        assertEquals(listOf(CopyResult.Copied, "line2", true), listOf(codeState.copySelectionSnapshot(PlainTextClipboard { codeWrites += it }, mapOf("a1:md:0" to listOf(6..11))), codeWrites.single(), codeState.selection != null))
        val controller = selectionController()
        val key = turnChangesFileKey("anchor", 0)
        controller.updateRenderedText(key, "src/…/A.kt")
        controller.updateDocument(SelectionDocument(listOf(block(key, "src/A.kt", messageId = "anchor"))))
        assertEquals("src/…/A.kt", controller.renderedTexts[key])
        controller.updateDocument(SelectionDocument(emptyList()))
        val pruned = controller.renderedTexts.containsKey(key)
        controller.updateRenderedText(key, "stale")
        controller.dispose()
        assertTrue(!pruned && controller.renderedTexts.isEmpty())
    }
    @Test
    fun `scrollability flip has no tracker state and selection copy stays document interval`() {
        val copies = mutableListOf<String>()
        val controller = selectionController(clipboard = PlainTextClipboard { copies += it })
        val document = SelectionDocument(listOf(block("b", "line1\nline2", messageId = "m")))
        controller.updateDocument(document)
        val probe = FakeTextProbe(200f, 100f) { p -> (p.x / 20f).toInt().coerceIn(0, 5) }
        controller.registerBlock("b", FakeLayoutCoordinates(Rect(0f, 0f, 200f, 100f)), { null }, "vp", probe)
        registerTestScrollPort(controller, "vp-token", SelectionContainerKind.CODE_BLOCK, SelectionRect(0f, 0f, 200f, 100f), scrollStateWithMax(0, 0), selectionViewportKey = "vp")
        assertTrue(controller.onPointerDown(SelectionPoint(20f, 30f), document.endpoint("b", 0), inViewport = true))
        controller.onPointerMove(SelectionPoint(60f, 30f))
        val expectedRange = document.normalizeRange(document.endpoint("b", 0), document.endpoint("b", 3))!!
        assertEquals(listOf(listOf(0..3), false, CopyResult.Copied, listOf("lin")), listOf(controller.selectionRanges("b"), controller.geometrySnapshot().container("vp")!!.scrollable, controller.copySelectionSnapshot(), copies))
        controller.unregisterScrollPort("vp-token")
        registerTestScrollPort(controller, "vp-token", SelectionContainerKind.CODE_BLOCK, SelectionRect(0f, 0f, 200f, 100f), scrollStateWithMax(0, 200), selectionViewportKey = "vp")
        assertEquals(listOf(listOf(0..3), true, "lin"), listOf(controller.selectionRanges("b"), controller.geometrySnapshot().container("vp")!!.scrollable, copyText(controller, document, expectedRange)))
        val replacement = SelectionDocument(listOf(block("b", "different\ncode", messageId = "m")))
        controller.updateDocument(replacement)
        assertEquals(listOf(false, emptyList<IntRange>(), CopyResult.IgnoredEmpty), listOf(controller.hasSelection, controller.selectionRanges("b"), controller.copySelectionSnapshot()))
        controller.dispose()
    }
    @Test
    fun `outside right drag enters scrollable tool output and copies same as inside drag`() {
        val controller = selectionController()
        val document = SelectionDocument(listOf(block("before", "before", messageId = "m"), rowBlock("out", "out0\nout1", messageId = "m"), block("after", "after", messageId = "m")))
        controller.updateDocument(document)
        controller.registerBlock("before", FakeLayoutCoordinates(Rect(0f, 0f, 400f, 30f)), { null }, null, FakeTextProbe(400f, 30f) { 0 })
        controller.registerBlock("after", FakeLayoutCoordinates(Rect(0f, 300f, 400f, 330f)), { null }, null, FakeTextProbe(400f, 30f) { 0 })
        val outProbe = FakeTextProbe(400f, 120f) { p ->
            val line = if (p.y < 60f) 0 else 1
            val col = (p.x / 20f).toInt().coerceIn(0, 4)
            if (line == 0) col else 5 + col
        }
        controller.registerBlock("out", FakeLayoutCoordinates(Rect(0f, 60f, 400f, 180f)), { null }, "tool", outProbe)
        registerTestScrollPort(controller, "tool-token", SelectionContainerKind.TOOL_OUTPUT, SelectionRect(0f, 60f, 400f, 180f), ScrollState(0), selectionViewportKey = "tool")
        assertTrue(controller.onPointerDown(SelectionPoint(50f, 15f), document.endpoint("before", 2), inViewport = true))
        controller.onPointerMove(SelectionPoint(500f, 130f))
        val outsideRanges = listOf(controller.selectionRanges("before"), controller.selectionRanges("out"))
        val outsideRange = document.normalizeRange(document.endpoint("before", 2), document.endpoint("out", 9))!!
        val outsideCopy = copyText(controller, document, outsideRange)
        controller.onPointerMove(SelectionPoint(120f, 130f))
        assertEquals(listOf(listOf(2..6), listOf(0..9)), outsideRanges)
        assertEquals("fore\n\nout0\nout1", outsideCopy)
        assertEquals(listOf(listOf(2..6), listOf(0..9), outsideCopy), listOf(controller.selectionRanges("before"), controller.selectionRanges("out"), copyText(controller, document, outsideRange)))
        controller.dispose()
    }
    @Test
    fun `document interval selects hidden tool output without tracker entry or viewport unlock`() {
        val controller = selectionController()
        val document = SelectionDocument(listOf(block("before", "before", messageId = "m"), rowBlock("out", "line0\nline1\nline2", messageId = "m"), block("after", "after", messageId = "m")))
        controller.updateDocument(document)
        controller.registerBlock("before", FakeLayoutCoordinates(Rect(0f, 0f, 400f, 30f)), { null }, null, FakeTextProbe(400f, 30f) { 0 })
        controller.registerBlock("out", FakeLayoutCoordinates(Rect(0f, -120f, 400f, -20f)), { null }, "tool", FakeTextProbe(400f, 100f) { 0 })
        controller.registerBlock("after", FakeLayoutCoordinates(Rect(0f, 460f, 400f, 480f)), { null }, null, FakeTextProbe(400f, 20f) { p -> (p.x / 50f).toInt().coerceIn(0, 5) })
        registerTestScrollPort(controller, "tool-token", SelectionContainerKind.TOOL_OUTPUT, SelectionRect(0f, -140f, 400f, -40f), ScrollState(0), selectionViewportKey = "tool")
        assertTrue(controller.onPointerDown(SelectionPoint(50f, 15f), document.endpoint("before", 0), inViewport = true))
        controller.onPointerMove(SelectionPoint(50f, 470f))
        val range = document.normalizeRange(document.endpoint("before", 0), document.endpoint("after", 1))!!
        val copy = copyText(controller, document, range)
        assertEquals(listOf(false, listOf(0..17), "before\n\nline0\nline1\nline2\n\na"), listOf(controller.geometrySnapshot().visibleBlocks.any { it.block.key == "out" }, controller.selectionRanges("out"), copy))
        controller.unregisterScrollPort("tool-token")
        assertEquals(listOf(listOf(0..17), copy), listOf(controller.selectionRanges("out"), copyText(controller, document, range)))
        controller.dispose()
    }
    @Test
    fun `streaming append keeps row character and code unselected until next interaction`() {
        val controller = selectionController()
        val charText = "char0\nchar1"
        val rowText = "row0\nrow1"
        val codeText = "code0\ncode1"
        fun document(char: String = charText, row: String = rowText, code: String = codeText) = SelectionDocument(listOf(block("before", "head", messageId = "m"), block("char", char, messageId = "m"), rowBlock("row", row, messageId = "m"), block("code", code, kind = SelectionBlockKind.CODE, messageId = "m"), block("after", "tail", messageId = "m")))
        val doc = document()
        controller.updateDocument(doc)
        controller.registerBlock("after", FakeLayoutCoordinates(Rect(0f, 300f, 400f, 340f)), { null }, null, FakeTextProbe(400f, 40f) { p -> (p.x / 100f).toInt().coerceIn(0, 4) })
        assertTrue(controller.onPointerDown(SelectionPoint(20f, 20f), doc.endpoint("before", 0), inViewport = true))
        controller.onPointerMove(SelectionPoint(200f, 320f))
        val range = doc.normalizeRange(doc.endpoint("before", 0), doc.endpoint("after", 2))!!
        assertEquals(listOf(listOf(0..4), listOf(0..11), listOf(0..9), listOf(0..11), listOf(0..2)), listOf("before", "char", "row", "code", "after").map { controller.selectionRanges(it) })
        val appended = document("$charText\nchar2", "$rowText\nrow2", "$codeText\ncode2")
        controller.updateDocument(appended)
        val cappedCopy = copyText(controller, appended, range)
        assertEquals(listOf(listOf(0..11), listOf(0..9), listOf(0..11)), listOf("char", "row", "code").map { controller.selectionRanges(it) })
        assertTrue(listOf("char2", "row2", "code2").none { cappedCopy.contains(it) })
        controller.onPointerMove(SelectionPoint(200f, 320f))
        val interactedCopy = copyText(controller, appended, range)
        assertEquals(listOf(listOf(0..17), listOf(0..14), listOf(0..17)), listOf("char", "row", "code").map { controller.selectionRanges(it) })
        assertTrue(listOf("char2", "row2", "code2").all { interactedCopy.contains(it) })
        controller.dispose()
    }
    @Test
    fun `press classification remains exact 2D and ignores drag normalization`() {
        val document = SelectionDocument(listOf(block("b", "hello", messageId = "m"), block("noprobe", "plain", messageId = "m")))
        val controller = selectionController()
        controller.updateDocument(document)
        controller.registerBlock("b", FakeLayoutCoordinates(Rect(0f, 0f, 200f, 100f)), { null }, null, FakeTextProbe(200f, 100f) { p -> (p.x / 40f).toInt().coerceIn(0, 5) })
        controller.registerBlock("noprobe", FakeLayoutCoordinates(Rect(200f, 0f, 400f, 100f)), { null }, null)
        assertEquals(SelectionPressKind.OUTSIDE, controller.classifyPressAt(SelectionPoint(500f, 50f)).kind)
        val exclusionKey = Any()
        controller.registerExclusion(exclusionKey, FakeLayoutCoordinates(Rect(10f, 10f, 50f, 50f)))
        assertEquals(SelectionPressKind.EXCLUDED, controller.classifyPressAt(SelectionPoint(20f, 20f)).kind)
        val direct = controller.classifyPressAt(SelectionPoint(100f, 50f))
        assertEquals(listOf(SelectionPressKind.DIRECT, "b"), listOf(direct.kind, direct.anchor?.blockKey))
        assertEquals(SelectionPressKind.NEUTRAL, controller.classifyPressAt(SelectionPoint(300f, 50f)).kind)
        controller.unregisterExclusion(exclusionKey)
        assertEquals(SelectionPressKind.DIRECT, controller.classifyPressAt(SelectionPoint(20f, 20f)).kind)
        controller.dispose()
    }
    @Test
    fun `overlapping scrollbar exclusion rejects press and move without starting selection`() {
        val document = SelectionDocument(listOf(block("b", "hello", messageId = "m")))
        val controller = selectionController()
        controller.updateDocument(document)
        controller.registerBlock("b", FakeLayoutCoordinates(Rect(0f, 0f, 200f, 100f)), { null }, null, FakeTextProbe(200f, 100f) { 0 })
        assertEquals(SelectionPressKind.DIRECT, controller.classifyPressAt(SelectionPoint(180f, 50f)).kind)
        val exclusionKey = Any()
        controller.registerExclusion(exclusionKey, FakeLayoutCoordinates(Rect(160f, 10f, 200f, 90f)))
        val press = controller.classifyPressAt(SelectionPoint(180f, 50f))
        assertEquals(listOf(SelectionPressKind.EXCLUDED, null), listOf(press.kind, press.anchor))
        assertFalse(controller.onPointerDown(SelectionPoint(180f, 50f), press.anchor, press.kind != SelectionPressKind.OUTSIDE, press.kind == SelectionPressKind.NEUTRAL))
        controller.onPointerMove(SelectionPoint(185f, 60f))
        assertFalse(controller.dragPending || controller.dragInProgress)
        assertFalse(controller.hasSelection)
        assertEquals(emptyList<IntRange>(), controller.selectionRanges("b"))
        assertEquals(DragUp.Click(false), controller.onPointerUp(SelectionPoint(185f, 60f)))
        assertFalse(controller.dragPending || controller.dragInProgress || controller.hasSelection)
        controller.unregisterExclusion(exclusionKey)
        assertEquals(SelectionPressKind.DIRECT, controller.classifyPressAt(SelectionPoint(180f, 50f)).kind)
        controller.dispose()
    }
    @Test
    fun `auto scroll callbacks route inner pinned boundary and outer drag focus through one refresh`() {
        val outerDeltas = mutableListOf<Float>()
        val outer = selectionController(outerDeltas)
        val outerDocument = SelectionDocument(listOf(block("before", "before", messageId = "m"), block("code", "code0\ncode1", kind = SelectionBlockKind.CODE, messageId = "m"), block("after", "after", messageId = "m")))
        outer.updateDocument(outerDocument)
        outer.registerBlock("before", FakeLayoutCoordinates(Rect(0f, 0f, 200f, 40f)), { null }, null, FakeTextProbe(200f, 40f) { 0 })
        outer.registerBlock("code", FakeLayoutCoordinates(Rect(0f, 40f, 200f, 120f)), { null }, null, FakeTextProbe(200f, 80f) { 0 })
        outer.registerBlock("after", FakeLayoutCoordinates(Rect(0f, 120f, 200f, 160f)), { null }, null, FakeTextProbe(200f, 40f) { p -> (p.x / 40f).toInt().coerceIn(0, 4) })
        assertTrue(outer.onPointerDown(SelectionPoint(50f, 20f), outerDocument.endpoint("before", 0), inViewport = true))
        outer.onPointerMove(SelectionPoint(50f, 140f))
        assertEquals(listOf(0..11), outer.selectionRanges("code"))
        outer.updateDocument(SelectionDocument(listOf(block("before", "before", messageId = "m"), block("code", "code0\ncode1\ncode2", kind = SelectionBlockKind.CODE, messageId = "m"), block("after", "after", messageId = "m"))))
        assertEquals(listOf(0..11), outer.selectionRanges("code"))
        outer.onAutoScrolled(ScrollSource.OUTER_LIST, ScrollDirection.DOWN, null, SelectionPoint(500f, 140f))
        assertEquals(listOf(listOf(0..17), true, true), listOf(outer.selectionRanges("code"), outer.dragInProgress, outerDeltas.isEmpty()))
        outer.dispose()
        val inner = selectionController()
        val innerDocument = SelectionDocument(listOf(block("before", "before", messageId = "m"), block("code", "code0\ncode1", kind = SelectionBlockKind.CODE, messageId = "m"), rowBlock("out1", "line0\nline1\nline2", messageId = "m"), block("after", "after", messageId = "m")))
        inner.updateDocument(innerDocument)
        inner.registerBlock("before", FakeLayoutCoordinates(Rect(0f, 0f, 200f, 40f)), { null }, null, FakeTextProbe(200f, 40f) { 0 })
        inner.registerBlock("code", FakeLayoutCoordinates(Rect(0f, 40f, 200f, 120f)), { null }, null, FakeTextProbe(200f, 80f) { 0 })
        inner.registerBlock("out1", FakeLayoutCoordinates(Rect(0f, 300f, 200f, 420f)), { null }, "tool", FakeTextProbe(200f, 120f) { p -> listOf(0, 6, 12)[(p.y / 40f).toInt().coerceIn(0, 2)] + (p.x / 20f).toInt().coerceIn(0, 5) })
        inner.registerBlock("after", FakeLayoutCoordinates(Rect(0f, 460f, 200f, 500f)), { null }, null, FakeTextProbe(200f, 40f) { p -> (p.x / 40f).toInt().coerceIn(0, 4) })
        registerTestScrollPort(inner, "tool-token", SelectionContainerKind.TOOL_OUTPUT, SelectionRect(0f, 300f, 200f, 420f), scrollStateWithMax(0, 100), selectionViewportKey = "tool")
        assertTrue(inner.onPointerDown(SelectionPoint(50f, 20f), innerDocument.endpoint("before", 0), inViewport = true))
        inner.onPointerMove(SelectionPoint(50f, 470f))
        assertEquals(listOf(0..11), inner.selectionRanges("code"))
        inner.updateDocument(SelectionDocument(listOf(block("before", "before", messageId = "m"), block("code", "code0\ncode1\ncode2", kind = SelectionBlockKind.CODE, messageId = "m"), rowBlock("out1", "line0\nline1\nline2", messageId = "m"), block("after", "after", messageId = "m"))))
        assertEquals(listOf(0..11), inner.selectionRanges("code"))
        inner.onAutoScrolled(ScrollSource.INNER_VIEWPORT, ScrollDirection.DOWN, "tool", SelectionPoint(100f, 410f))
        assertEquals(listOf(listOf(0..17), true), listOf(inner.selectionRanges("code"), inner.dragInProgress))
        inner.dispose()
    }
    @Test
    fun `option a composer and below focus copies hidden tool output tail`() {
        val controller = selectionController()
        val document = SelectionDocument(listOf(block("before", "head", messageId = "m"), rowBlock("output", "line0\nline1\nline2\nline3", messageId = "m")))
        controller.updateDocument(document)
        controller.registerBlock("before", FakeLayoutCoordinates(Rect(0f, 0f, 400f, 30f)), { null }, null, FakeTextProbe(400f, 30f) { 0 })
        controller.registerBlock("output", FakeLayoutCoordinates(Rect(0f, 40f, 400f, 120f)), { null }, "tool", FakeTextProbe(400f, 80f) { 0 })
        registerTestScrollPort(controller, "tool-token", SelectionContainerKind.TOOL_OUTPUT, SelectionRect(0f, 40f, 400f, 120f), ScrollState(0), selectionViewportKey = "tool")
        registerTestScrollPort(controller, "composer-token", SelectionContainerKind.COMPOSER, SelectionRect(0f, 380f, 400f, 460f), ScrollState(0))
        assertTrue(controller.onPointerDown(SelectionPoint(50f, 15f), document.endpoint("before", 0), inViewport = true))
        val expected = "head\n\nline0\nline1\nline2\nline3"
        val range = document.normalizeRange(document.endpoint("before", 0), document.endpoint("output", 23))!!
        listOf(SelectionPoint(100f, 420f), SelectionPoint(100f, 490f), SelectionPoint(100f, 520f)).forEach { point ->
            controller.onPointerMove(point)
            assertEquals("$point", listOf(listOf(0..23), expected), listOf(controller.selectionRanges("output"), copyText(controller, document, range)))
        }
        controller.dispose()
    }
    @Test
    fun `drag focus option a below composer reserve outside and above top resolves document boundaries including hidden tail`() {
        val rig = GeometryRig()
        val before = block("before", "before", messageId = "m")
        val command = rowBlock("command", "echo hi", messageId = "m")
        val output = rowBlock("output", "out0\nout1\nout2", messageId = "m")
        val after = block("after", "after", messageId = "m")
        val probe = FakeTextProbe(320f, 160f) { p -> listOf(0, 5, 10, 15)[(p.y / 50f).toInt().coerceIn(0, 3)] + (p.x / 20f).toInt().coerceIn(0, 4) }
        val document = SelectionDocument(listOf(before, command, output, after))
        val blocks = listOf(rig.block(before, SelectionRect(0f, -60f, 400f, -30f)), rig.block(command, SelectionRect(0f, 0f, 400f, 40f), FakeTextProbe(320f, 40f) { 0 }, viewportKey = "tool"), rig.block(output, SelectionRect(80f, 60f, 400f, 220f), probe, lineHeightPx = 50f, viewportKey = "tool"), rig.block(after, SelectionRect(0f, 490f, 400f, 520f)))
        val tool = rig.container("tool", SelectionContainerKind.TOOL_OUTPUT, SelectionRect(0f, 60f, 400f, 180f), viewportKey = "tool", order = 0)
        val snapshot = rig.snapshot(document, blocks, listOf(tool))
        assertEquals(listOf("output"), snapshot.visibleBlocks.map { it.block.key })
        val tail = SelectionEndpoint("m", "output", output.text.length)
        val head = SelectionEndpoint("m", "output", 0)
        listOf(SelectionPoint(100f, 470f), SelectionPoint(100f, 490f), SelectionPoint(100f, 520f), SelectionPoint(100f, 600f), SelectionPoint(500f, 520f)).forEach { point -> assertEquals("$point", tail, resolveFocus(snapshot, document, point)) }
        listOf(SelectionPoint(100f, -10f), SelectionPoint(500f, -10f)).forEach { point -> assertEquals("$point", head, resolveFocus(snapshot, document, point)) }
        val afterBlock = block("afterVisible", "after", messageId = "m")
        val document2 = SelectionDocument(listOf(command, output, afterBlock))
        val snapshot2 = rig.snapshot(document2, listOf(rig.block(command, SelectionRect(0f, 0f, 400f, 40f), FakeTextProbe(320f, 40f) { 0 }, viewportKey = "tool"), rig.block(output, SelectionRect(80f, 60f, 400f, 220f), probe, lineHeightPx = 50f, viewportKey = "tool"), rig.block(afterBlock, SelectionRect(0f, 300f, 400f, 330f))), listOf(tool))
        assertEquals(SelectionEndpoint("m", "afterVisible", 5), resolveFocus(snapshot2, document2, SelectionPoint(100f, 315f)))
        val missingProbeBlocks = blocks.map { input -> if (input.block.key == "output") input.copy(probe = null) else input }
        val missingProbe = rig.snapshot(document, missingProbeBlocks, listOf(tool))
        assertNull(resolveFocus(missingProbe, document, SelectionPoint(100f, 100f)))
        val hiddenTool = rig.container("tool", SelectionContainerKind.TOOL_OUTPUT, SelectionRect(0f, 300f, 400f, 360f), viewportKey = "tool", order = 0)
        val hiddenBlocks = blocks.filter { it.block.key == "output" }
        val fullyHidden = rig.snapshot(SelectionDocument(listOf(output)), hiddenBlocks, listOf(hiddenTool))
        assertNull(resolveFocus(fullyHidden, SelectionDocument(listOf(output)), SelectionPoint(100f, 330f)))
    }
    @Test
    fun `drag focus multi member uses only visible members maps outside right to row end preserves bug 1 and treats gaps deterministically`() {
        val rig = GeometryRig()
        val before = block("before", "before", messageId = "m")
        val command = rowBlock("command", "echo hi", messageId = "m")
        val output = rowBlock("output", "out0\nout1", messageId = "m")
        val probe = FakeTextProbe(320f, 120f) { p -> (if (p.y < 60f) 0 else 5) + (p.x / 20f).toInt().coerceIn(0, 4) }
        val document = SelectionDocument(listOf(before, command, output))
        val blocks = listOf(rig.block(before, SelectionRect(0f, 0f, 400f, 30f)), rig.block(command, SelectionRect(0f, 0f, 400f, 40f), FakeTextProbe(320f, 40f) { 0 }, viewportKey = "tool"), rig.block(output, SelectionRect(80f, 60f, 400f, 180f), probe, viewportKey = "tool"))
        val tool = rig.container("tool", SelectionContainerKind.TOOL_OUTPUT, SelectionRect(0f, 60f, 400f, 180f), viewportKey = "tool", order = 0)
        val snapshot = rig.snapshot(document, blocks, listOf(tool))
        val anchor = document.endpoint("before", 2)
        val outputIndex = CodeTextIndex(output.text)
        val outsideRight = resolveFocus(snapshot, document, SelectionPoint(500f, 130f), anchor)!!
        val inside = resolveFocus(snapshot, document, SelectionPoint(120f, 130f), anchor)!!
        assertEquals(listOf("output", outputIndex.rowEnd(1), "output", 7), listOf(outsideRight.blockKey, outsideRight.offset, inside.blockKey, inside.offset))
        val reverseOutside = resolveFocus(snapshot, document, SelectionPoint(500f, 80f), anchor)!!
        val reverseInside = resolveFocus(snapshot, document, SelectionPoint(120f, 80f), anchor)!!
        assertEquals(listOf(outputIndex.rowEnd(0), 2), listOf(reverseOutside.offset, reverseInside.offset))
        val m1 = rowBlock("m1", "one", messageId = "m")
        val m2 = rowBlock("m2", "two", messageId = "m")
        val gapBlocks = listOf(rig.block(m1, SelectionRect(0f, 60f, 400f, 100f), viewportKey = "gap"), rig.block(m2, SelectionRect(0f, 102f, 400f, 160f), viewportKey = "gap"))
        val gapTool = rig.container("gap", SelectionContainerKind.TOOL_OUTPUT, SelectionRect(0f, 60f, 400f, 160f), viewportKey = "gap", order = 1)
        val gapDocument = SelectionDocument(listOf(m1, m2))
        val gapSnapshot = rig.snapshot(gapDocument, gapBlocks, listOf(gapTool))
        assertEquals(SelectionEndpoint("m", "m2", 0), resolveFocus(gapSnapshot, gapDocument, SelectionPoint(100f, 101f)))
        assertEquals(SelectionEndpoint("m", "m1", 3), resolveFocus(gapSnapshot, gapDocument, SelectionPoint(100f, 100.4f)))
        val indexOf = { block: SelectionBlock -> CodeTextIndex(block.text) }
        val snapOf = { _: String, text: String, offset: Int, biasAfter: Boolean -> snapOffsetToGrapheme(text, offset, biasAfter) }
        val pinnedDown = pinnedBoundaryFocus(snapshot, "tool", ScrollDirection.DOWN, SelectionPoint(120f, 100f), indexOf, snapOf)
        val pinnedUpInside = pinnedBoundaryFocus(snapshot, "tool", ScrollDirection.UP, SelectionPoint(120f, 100f), indexOf, snapOf)
        val pinnedUpRight = pinnedBoundaryFocus(snapshot, "tool", ScrollDirection.UP, SelectionPoint(500f, 100f), indexOf, snapOf)
        assertEquals(listOf("output", 7, "output", 2, "output", outputIndex.rowEnd(0)), listOf(pinnedDown?.blockKey, pinnedDown?.offset, pinnedUpInside?.blockKey, pinnedUpInside?.offset, pinnedUpRight?.blockKey, pinnedUpRight?.offset))
        assertNull(pinnedBoundaryFocus(snapshot, "missing", ScrollDirection.DOWN, SelectionPoint(120f, 100f), indexOf, snapOf))
        assertEquals(listOf(true, true, true), listOf(outsideRight.blockKey == "output", inside.blockKey == "output", reverseOutside.blockKey == "output"))
    }
    @Test
    fun `drag focus and pinned boundary use clipped visible rect for horizontal outside points on wide rows`() {
        val rig = GeometryRig()
        val row = rowBlock("row", "abcdefghij", messageId = "m")
        val probe = FakeTextProbe(1200f, 40f) { p -> (p.x / 100f).toInt().coerceIn(0, 10) }
        val container = rig.container("row", SelectionContainerKind.TOOL_OUTPUT, SelectionRect(0f, 0f, 400f, 80f), ScrollState(0), scrollStateWithMax(0, 200), wrap = false, viewportKey = "row")
        val document = SelectionDocument(listOf(row))
        val snapshot = rig.snapshot(document, listOf(rig.block(row, SelectionRect(-300f, 40f, 900f, 80f), probe, viewportKey = "row")), listOf(container))
        val left = resolveFocus(snapshot, document, SelectionPoint(-10f, 60f))
        val right = resolveFocus(snapshot, document, SelectionPoint(500f, 60f))
        val inside = resolveFocus(snapshot, document, SelectionPoint(200f, 60f))
        assertEquals(listOf(SelectionRect(0f, 40f, 400f, 80f), 0, 10, 5), listOf(snapshot.block("row")!!.visibleRect, left?.offset, right?.offset, inside?.offset))
        val indexOf = { block: SelectionBlock -> CodeTextIndex(block.text) }
        val snapOf = { _: String, text: String, offset: Int, biasAfter: Boolean -> snapOffsetToGrapheme(text, offset, biasAfter) }
        val pinnedDown = pinnedBoundaryFocus(snapshot, "row", ScrollDirection.DOWN, SelectionPoint(500f, 60f), indexOf, snapOf)
        val pinnedUp = pinnedBoundaryFocus(snapshot, "row", ScrollDirection.UP, SelectionPoint(-10f, 60f), indexOf, snapOf)
        assertEquals(listOf(10, 0), listOf(pinnedDown?.offset, pinnedUp?.offset))
    }
    @Test
    fun `drag reverse internal anchor copy matches selected fragments and layout cancel retains selection`() {
        val controller = selectionController()
        val document = SelectionDocument(listOf(block("before", "head", messageId = "m"), rowBlock("out", "line0\nline1\nline2", messageId = "m"), block("after", "tail", messageId = "m")))
        controller.updateDocument(document)
        controller.registerBlock("before", FakeLayoutCoordinates(Rect(0f, 0f, 400f, 30f)), { null }, null, FakeTextProbe(400f, 30f) { p -> (p.x / 50f).toInt().coerceIn(0, 3) })
        val outProbe = FakeTextProbe(400f, 120f) { p -> listOf(0, 6, 12)[(p.y / 40f).toInt().coerceIn(0, 2)] + (p.x / 50f).toInt().coerceIn(0, 4) }
        controller.registerBlock("out", FakeLayoutCoordinates(Rect(0f, 40f, 400f, 160f)), { null }, "tool", outProbe)
        controller.registerBlock("after", FakeLayoutCoordinates(Rect(0f, 170f, 400f, 200f)), { null }, null, FakeTextProbe(400f, 30f) { 0 })
        registerTestScrollPort(controller, "tool-token", SelectionContainerKind.TOOL_OUTPUT, SelectionRect(0f, 40f, 400f, 160f), scrollStateWithMax(0, 100), selectionViewportKey = "tool")
        val down = controller.onPointerDown(SelectionPoint(150f, 100f), document.endpoint("out", 7), inViewport = true)
        controller.onPointerMove(SelectionPoint(100f, 15f))
        assertEquals(listOf(true, true), listOf(down, controller.dragInProgress))
        val normalized = document.normalizeRange(document.endpoint("before", 2), document.endpoint("out", 7))!!
        val contributions = listOf("before", "out", "after").associateWith { controller.selectionRanges(it) }
        assertEquals(mapOf("before" to listOf(2..4), "out" to listOf(0..11), "after" to emptyList<IntRange>()), contributions)
        val expected = "ad\n\nline0\nline1"
        assertEquals(listOf(expected, listOf("before" to (2 to 4), "out" to (0 to 11))), listOf(document.serializeSelection(normalized, contributions), document.selectedFragments(normalized, contributions).map { it.block.key to (it.start to it.end) }))
        controller.notifyLayoutChanging()
        assertEquals(listOf(false, true), listOf(controller.dragInProgress, controller.hasSelection))
        assertEquals(listOf(mapOf("before" to listOf(2..4), "out" to listOf(0..11), "after" to emptyList<IntRange>()), expected), listOf(listOf("before", "out", "after").associateWith { controller.selectionRanges(it) }, document.serializeSelection(normalized, contributions)))
        controller.dispose()
    }
    private val focusHitTest = SelectionHitTest(BlockOffsetResolver { block, point, _, bounds ->
        val index = CodeTextIndex(block.text)
        val line = ((point.y - bounds.top) / 20f).toInt().coerceIn(0, index.lineCount - 1)
        val column = ((point.x - bounds.left) / 10f).toInt().coerceAtLeast(0)
        index.offset(line, column)
    })
    private fun resolveFocus(snapshot: GeometrySnapshot, document: SelectionDocument, point: SelectionPoint, dragAnchor: SelectionEndpoint? = null): SelectionEndpoint? =
        resolveDragFocusEndpoint(snapshot, document, point, dragAnchor, focusHitTest, { CodeTextIndex(it.text) }, { _, text, offset, biasAfter -> snapOffsetToGrapheme(text, offset, biasAfter) })
    private fun SelectionSessionState.serializeCurrent(): String = selection?.let { document.serializeSelection(it) } ?: ""
    private fun selectBody(state: SelectionSessionState, start: Int, end: Int) = select(state, "u1", "u1:user:body", start, end)
    private fun select(state: SelectionSessionState, messageId: String, key: String, start: Int, end: Int) = state.setSelection(state.document.normalizeRange(SelectionEndpoint(messageId, key, start), SelectionEndpoint(messageId, key, end)))
    private fun copyText(controller: HostConversationSelectionController, document: SelectionDocument, range: SelectionRange): String {
        val normalized = document.normalizeRange(range.anchor, range.focus) ?: return ""
        val start = document.indexOfKey(normalized.anchor.blockKey) ?: return ""
        val end = document.indexOfKey(normalized.focus.blockKey) ?: return ""
        val contributions = (start..end).associate { document.blocks[it].key to controller.selectionRanges(document.blocks[it].key) }
        return document.serializeSelection(normalized, contributions)
    }
}
