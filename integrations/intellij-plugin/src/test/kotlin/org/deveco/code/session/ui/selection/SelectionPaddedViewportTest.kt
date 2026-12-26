package org.deveco.code.session.ui.selection

import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectionPaddedViewportTest {
    private val text = (1..16).joinToString("\n") { "LINE-%02d: the quick brown fox".format(it) }
    private val code = block("code", text, kind = SelectionBlockKind.CODE, messageId = "m")
    private val index = CodeTextIndex(text)
    private fun lineStart(line: Int) = index.lineStart(line)
    private fun rowEnd(line: Int) = index.rowEnd(line)
    private fun probe() = FakeTextProbe(400f, 320f) { p ->
        val line = (p.y / 20f).toInt().coerceIn(0, 15)
        val col = (p.x / 10f).toInt().coerceIn(0, index.lineLength(line))
        lineStart(line) + col
    }

    @Test
    fun `padded scrolled clip maps top and bottom padding to visible line boundaries for press focus and drag`() {
        val clip = SelectionRect(0f, 20f, 400f, 420f)
        val layout = SelectionRect(0f, 32f, 400f, 352f)
        val visible = layout.intersect(clip)!!
        val container = ContainerGeometry(
            key = "code",
            kind = SelectionContainerKind.CODE_BLOCK,
            selectionViewportKey = "code",
            layoutBounds = clip,
            clipRect = clip,
            contentRect = clip,
            vertical = null,
            horizontal = null,
            wrap = true,
            members = listOf(ContainerMember("code", 20f, true, CodeViewport(8, 13))),
            registrationOrder = 0,
        )
        val snapshot = GeometrySnapshot(
            hostViewport = SelectionRect(0f, 0f, 400f, 500f),
            outerListViewport = SelectionRect(0f, 0f, 400f, 480f),
            outerScroll = OuterScrollGeometry(0f, 480f, canScrollUp = true, canScrollDown = true),
            occlusionRects = emptyList(),
            blocks = listOf(
                BlockGeometry(
                    block = code,
                    layoutBounds = layout,
                    visibleRect = visible,
                    contentTransform = TextContentTransform(
                        layout,
                        400f,
                        320f,
                        0f,
                        0f,
                        true,
                        ViewportContentInset.Zero,
                    ),
                    textMap = code.textMap,
                    copyLength = code.text.length,
                    probe = probe(),
                    lineHeightPx = 20f,
                    containerKey = "code",
                    textIndex = index,
                ),
            ),
            containers = listOf(container),
        )
        val document = SelectionDocument(listOf(code))
        val visibleBlock = snapshot.visibleBlocks.single()
        assertEquals(
            listOf(lineStart(8), rowEnd(13)),
            listOf(visibleBlock.visibleStartOffset, visibleBlock.visibleEndOffset),
        )
        assertEquals(SelectionRect(0f, 20f, 400f, 420f), visibleBlock.pressBounds)
        val hit = SelectionHitTest(
            BlockOffsetResolver { current, point, _, _ ->
                mapPointToText(snapshot, current.key, point)?.copyOffset
            },
        )
        val topPadding = SelectionPoint(100f, 26f)
        val bottomPadding = SelectionPoint(100f, 380f)
        val topPress = hit.classifyPress(
            document,
            snapshot.visibleBlocks,
            emptyList(),
            topPadding,
            snapshot.hostViewport,
        )
        assertEquals(
            listOf(SelectionPressKind.DIRECT, lineStart(8)),
            listOf(topPress.kind, topPress.anchor?.offset),
        )
        assertEquals(
            lineStart(8),
            hit.candidateAnchor(document, snapshot.visibleBlocks, topPadding, snapshot.hostViewport)?.offset,
        )
        assertEquals(
            lineStart(8),
            hit.nearestAnchor(document, snapshot.visibleBlocks, topPadding, snapshot.hostViewport)?.offset,
        )
        assertEquals(
            lineStart(8),
            hit.dragFocus(document, snapshot.visibleBlocks, topPadding, snapshot.hostViewport)?.offset,
        )
        val bottomPress = hit.classifyPress(
            document,
            snapshot.visibleBlocks,
            emptyList(),
            bottomPadding,
            snapshot.hostViewport,
        )
        assertEquals(
            listOf(SelectionPressKind.DIRECT, rowEnd(13)),
            listOf(bottomPress.kind, bottomPress.anchor?.offset),
        )
        assertEquals(
            rowEnd(13),
            hit.candidateAnchor(document, snapshot.visibleBlocks, bottomPadding, snapshot.hostViewport)?.offset,
        )
        assertEquals(
            rowEnd(13),
            hit.nearestAnchor(document, snapshot.visibleBlocks, bottomPadding, snapshot.hostViewport)?.offset,
        )
        assertEquals(
            rowEnd(13),
            hit.dragFocus(document, snapshot.visibleBlocks, bottomPadding, snapshot.hostViewport)?.offset,
        )
        val indexOf = { block: SelectionBlock -> CodeTextIndex(block.text) }
        val snapOf = { _: String, value: String, offset: Int, biasAfter: Boolean ->
            snapOffsetToGrapheme(value, offset, biasAfter)
        }
        assertEquals(
            lineStart(8),
            resolveDragFocusEndpoint(snapshot, document, topPadding, null, hit, indexOf, snapOf)?.offset,
        )
        assertEquals(
            rowEnd(13),
            resolveDragFocusEndpoint(snapshot, document, bottomPadding, null, hit, indexOf, snapOf)?.offset,
        )
        assertEquals(
            TextPosition(lineStart(8), lineStart(8)),
            mapPointToText(snapshot, "code", SelectionPoint(100f, 32f)),
        )
    }

    @Test
    fun `scrolled controller drags from padding and reverses to padding without hidden prefix or tail`() {
        val copies = mutableListOf<String>()
        val controller = scrolledController(copies)
        val document = SelectionDocument(listOf(code))
        val snapshot = controller.geometrySnapshot()
        assertEquals(CodeViewport(8, 13), snapshot.container("code")!!.members.single().viewport)
        val visible = snapshot.visibleBlocks.single()
        assertEquals(listOf(lineStart(8), rowEnd(13)), listOf(visible.visibleStartOffset, visible.visibleEndOffset))
        val topPadding = SelectionPoint(100f, 14f)
        val press = controller.classifyPressAt(topPadding)
        assertEquals(SelectionPressKind.NEUTRAL, press.kind)
        assertNull(press.anchor)
        val topStart = lineStart(10) + 10
        controller.onPointerDown(topPadding, press.anchor, inViewport = true, neutral = true)
        controller.onPointerMove(SelectionPoint(100f, 60f))
        assertEquals(
            listOf(listOf(lineStart(8)..topStart), CopyResult.Copied),
            listOf(controller.selectionRanges("code"), controller.copySelectionSnapshot()),
        )
        assertEquals(text.substring(lineStart(8), topStart), copies.last())
        assertTrue(copies.last().startsWith("LINE-09:"))
        assertFalse(copies.contains("LINE-01:"))
        val highlight = blockHighlight(snapshot, "code", controller.selectionRanges("code"), text.length)!!
        assertEquals(snapshot.block("code")!!.localClipRect(), highlight.clip)
        assertTrue(highlight.spans.isNotEmpty() && highlight.spans.all { it.start >= lineStart(8) })
        assertEquals(lineStart(8), highlight.spans.first().start)
        controller.dispose()

        val reverseCopies = mutableListOf<String>()
        val reverse = scrolledController(reverseCopies)
        val lineAnchor = lineStart(12) + 10
        val linePress = reverse.classifyPressAt(SelectionPoint(100f, 100f))
        assertEquals(listOf(SelectionPressKind.DIRECT, lineAnchor), listOf(linePress.kind, linePress.anchor?.offset))
        reverse.onPointerDown(SelectionPoint(100f, 100f), linePress.anchor, inViewport = true)
        reverse.onPointerMove(SelectionPoint(100f, 14f))
        assertEquals(listOf(lineStart(8)..lineAnchor), reverse.selectionRanges("code"))
        assertEquals(CopyResult.Copied, reverse.copySelectionSnapshot())
        assertEquals(text.substring(lineStart(8), lineAnchor), reverseCopies.single())
        assertTrue(reverseCopies.single().startsWith("LINE-09:"))
        assertFalse(reverseCopies.single().contains("LINE-01:"))
        reverse.dispose()

        val bottomCopies = mutableListOf<String>()
        val bottom = scrolledController(bottomCopies)
        assertEquals(rowEnd(13), bottom.neutralAnchorAt(SelectionPoint(100f, 146f))?.offset)
        val bottomPress = bottom.classifyPressAt(SelectionPoint(100f, 60f))
        bottom.onPointerDown(SelectionPoint(100f, 60f), bottomPress.anchor, inViewport = true)
        bottom.onPointerMove(SelectionPoint(100f, 146f))
        assertEquals(listOf(lineStart(10) + 10..rowEnd(13)), bottom.selectionRanges("code"))
        assertEquals(CopyResult.Copied, bottom.copySelectionSnapshot())
        assertEquals(text.substring(lineStart(10) + 10, rowEnd(13)), bottomCopies.single())
        assertFalse(bottomCopies.single().contains("LINE-15:"))
        bottom.dispose()
    }

    @Test
    fun `non-scrolled whole-visible block keeps document start and end offsets`() {
        val rig = GeometryRig()
        val clip = SelectionRect(0f, 20f, 400f, 380f)
        val layout = SelectionRect(0f, 20f, 400f, 340f)
        val container = rig.container("code", SelectionContainerKind.CODE_BLOCK, clip, viewportKey = "code")
        val snapshot = rig.snapshot(
            SelectionDocument(listOf(code)),
            listOf(rig.block(code, layout, probe(), viewportKey = "code")),
            listOf(container),
        )
        assertEquals(
            listOf(0, text.length),
            snapshot.visibleBlocks.single().let {
                it.visibleStartOffset to
                    it.visibleEndOffset
            }.toList(),
        )
        val document = SelectionDocument(listOf(code))
        val hit = SelectionHitTest(
            BlockOffsetResolver { current, point, _, _ ->
                mapPointToText(snapshot, current.key, point)?.copyOffset
            },
        )
        assertEquals(
            0,
            hit.nearestAnchor(
                document,
                snapshot.visibleBlocks,
                SelectionPoint(100f, 14f),
                snapshot.hostViewport,
            )?.offset,
        )
        assertEquals(
            text.length,
            hit.nearestAnchor(
                document,
                snapshot.visibleBlocks,
                SelectionPoint(100f, 360f),
                snapshot.hostViewport,
            )?.offset,
        )
        assertEquals(
            text.length,
            hit.dragFocus(document, snapshot.visibleBlocks, SelectionPoint(100f, 420f), snapshot.hostViewport)?.offset,
        )
    }

    private fun scrolledController(copies: MutableList<String>): HostConversationSelectionController {
        val controller = selectionController(clipboard = PlainTextClipboard { copies += it })
        controller.updateDocument(SelectionDocument(listOf(code)))
        controller.registerBlock("code", FakeLayoutCoordinates(Rect(0f, -140f, 400f, 180f)), { null }, "code", probe())
        registerTestScrollPort(
            controller,
            "code-token",
            SelectionContainerKind.CODE_BLOCK,
            SelectionRect(0f, 20f, 400f, 140f),
            scrollStateWithMax(0, 100),
            selectionViewportKey = "code",
        )
        return controller
    }
}
