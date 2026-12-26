package org.deveco.code.session.ui.selection

import androidx.compose.foundation.ScrollState
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectionGeometryCacheTest {
    @Test
    fun `geometry cache reuses snapshot and invalidates on document registration host and revision`() {
        val rig = GeometryRig()
        val oldBlock = block("b", "aa\nbb\ncc", kind = SelectionBlockKind.CODE)
        val blockRect = SelectionRect(0f, 0f, 200f, 60f)
        val coords = rig.coords(blockRect)
        val probe = MutableProbe(200f, 60f) { 0 }
        val container = rig.container("vp", SelectionContainerKind.CODE_BLOCK, blockRect, viewportKey = "vp")
        val oldDoc = SelectionDocument(listOf(oldBlock))
        val cache = GeometrySnapshotCache()
        fun source(
            host: SelectionRect = rig.host,
            blocks: List<BlockGeometryInput> =
                listOf(rig.block(oldBlock, blockRect, probe, viewportKey = "vp", coordinates = coords)),
            containers: List<ContainerGeometryInput> = listOf(container),
        ) = FakeGeometrySource(
            host,
            OuterListGeometryInput(rig.outerCoords, 0f, rig.outer.height, false, true),
            null,
            blocks,
            containers,
            emptyList(),
            rig.bounds,
        )
        val first = cache.snapshot(source(), oldDoc)
        assertSame(first, cache.snapshot(source(), oldDoc))
        assertEquals(3, first.block("b")!!.textIndex.lineCount)
        assertEquals(1, first.container("vp")!!.members.size)

        val revised = cache.snapshot(source(), oldDoc, revision = 1L)
        assertNotSame(first, revised)
        assertEquals(listOf("b"), revised.blocks.map { it.blockKey })

        val updatedBlock = block("b", "xx\nbb\ncc\ndd", kind = SelectionBlockKind.CODE)
        val updatedDoc = SelectionDocument(listOf(updatedBlock, block("c", "cc", messageId = "m")))
        val updatedCoords = rig.coords(SelectionRect(0f, 100f, 200f, 120f))
        val updatedSource = source(
            blocks = listOf(
                rig.block(updatedBlock, blockRect, probe, viewportKey = "vp", coordinates = coords),
                rig.block(updatedDoc.block("c")!!, SelectionRect(0f, 100f, 200f, 120f), coordinates = updatedCoords),
            ),
        )
        val updated = cache.snapshot(updatedSource, updatedDoc)
        assertNotSame(revised, updated)
        assertEquals("xx\nbb\ncc\ndd", updated.block("b")!!.block.text)
        assertEquals(4, updated.block("b")!!.textIndex.lineCount)
        assertEquals(listOf("b", "c"), updated.blocks.map { it.blockKey })

        val removed = cache.snapshot(source(), oldDoc)
        assertNotSame(updated, removed)
        assertNull(removed.block("c"))

        val resized = cache.snapshot(source(host = SelectionRect(0f, 0f, 300f, 400f)), oldDoc)
        assertNotSame(removed, resized)
        assertEquals(SelectionRect(0f, 0f, 300f, 400f), resized.hostViewport)

        val hostCoordinates = FakeLayoutCoordinates(Rect(0f, 0f, 300f, 400f))
        val withHost = cache.snapshot(
            source(host = SelectionRect(0f, 0f, 300f, 400f)),
            oldDoc,
            hostCoordinates = hostCoordinates,
        )
        assertNotSame(resized, withHost)
        assertSame(
            withHost,
            cache.snapshot(source(host = SelectionRect(0f, 0f, 300f, 400f)), oldDoc, hostCoordinates = hostCoordinates),
        )
        val detachedHost = cache.snapshot(
            source(host = SelectionRect(0f, 0f, 300f, 400f)),
            oldDoc,
            hostCoordinates = FakeLayoutCoordinates(Rect(0f, 0f, 300f, 400f), attached = false),
        )
        assertNotSame(withHost, detachedHost)
    }

    @Test
    fun `geometry cache invalidates on block bounds probe and line height inputs`() {
        val rig = GeometryRig()
        val code = block("code", "aa\nbb\ncc", kind = SelectionBlockKind.CODE)
        val rect = SelectionRect(0f, 0f, 200f, 60f)
        val coords = rig.coords(rect)
        val probe = MutableProbe(200f, 60f) { 0 }
        val container = rig.container("code", SelectionContainerKind.CODE_BLOCK, rect, viewportKey = "code")
        val doc = SelectionDocument(listOf(code))
        val input = rig.block(code, rect, probe, viewportKey = "code", coordinates = coords)
        fun source(blocks: List<BlockGeometryInput> = listOf(input)) = FakeGeometrySource(
            rig.host,
            OuterListGeometryInput(rig.outerCoords, 0f, rig.outer.height, false, true),
            null,
            blocks,
            listOf(container),
            emptyList(),
            rig.bounds,
        )
        val cache = GeometrySnapshotCache()
        val first = cache.snapshot(source(), doc)
        assertSame(first, cache.snapshot(source(), doc))
        assertEquals(TextPosition(0, 0), mapPointToText(first, "code", SelectionPoint(20f, 50f)))

        probe.widthPx = 240f
        val wider = cache.snapshot(source(), doc)
        assertNotSame(first, wider)
        assertEquals(240f, wider.block("code")!!.contentTransform!!.textWidthPx)

        val replacementProbe = MutableProbe(240f, 60f) { 0 }
        val replaced = cache.snapshot(source(listOf(input.copy(probe = replacementProbe))), doc)
        assertNotSame(wider, replaced)
        assertSame(replacementProbe, replaced.block("code")!!.probe)

        coords.bounds = Rect(0f, 0f, 200f, 40f)
        rig.bounds[coords] = SelectionRect(0f, 0f, 200f, 40f)
        val shrunk = cache.snapshot(source(listOf(input.copy(probe = replacementProbe))), doc)
        assertNotSame(replaced, shrunk)
        assertEquals(SelectionRect(0f, 0f, 200f, 40f), shrunk.block("code")!!.layoutBounds)
        assertNull(mapPointToText(shrunk, "code", SelectionPoint(20f, 50f)))

        val lineHeight = cache.snapshot(source(listOf(input.copy(probe = replacementProbe, lineHeightPx = 30f))), doc)
        assertNotSame(shrunk, lineHeight)
        assertEquals(30f, lineHeight.block("code")!!.lineHeightPx)

        coords.attached = false
        val detached = cache.snapshot(source(listOf(input.copy(probe = replacementProbe, lineHeightPx = 30f))), doc)
        assertNotSame(lineHeight, detached)
        assertNull(detached.block("code")!!.layoutBounds)
        assertNull(detached.block("code")!!.visibleRect)
    }

    @Test
    fun `geometry cache invalidates on container scroll inset wrap order bounds and presence`() {
        val rig = GeometryRig()
        val code = block("code", "aa\nbb\ncc", kind = SelectionBlockKind.CODE)
        val rect = SelectionRect(0f, 0f, 200f, 60f)
        val blockCoords = rig.coords(rect)
        val containerCoords = rig.coords(rect)
        val vertical = scrollStateWithMax(0, 200)
        val horizontal = scrollStateWithMax(0, 100)
        val initial = rig.container(
            "code",
            SelectionContainerKind.CODE_BLOCK,
            rect,
            vertical,
            horizontal,
            wrap = false,
            viewportKey = "code",
            coordinates = containerCoords,
        )
        val input = rig.block(
            code,
            rect,
            MutableProbe(200f, 60f) {
                0
            },
            viewportKey = "code",
            coordinates = blockCoords,
        )
        val doc = SelectionDocument(listOf(code))
        fun source(containers: List<ContainerGeometryInput> = listOf(initial)) = FakeGeometrySource(
            rig.host,
            OuterListGeometryInput(rig.outerCoords, 0f, rig.outer.height, false, true),
            null,
            listOf(input),
            containers,
            emptyList(),
            rig.bounds,
        )
        val cache = GeometrySnapshotCache()
        val first = cache.snapshot(source(), doc)
        assertSame(first, cache.snapshot(source(), doc))
        assertEquals(0f, first.container("code")!!.vertical!!.offsetPx)

        vertical.dispatchRawDelta(45f)
        val scrolled = cache.snapshot(source(), doc)
        assertNotSame(first, scrolled)
        assertEquals(45f, scrolled.container("code")!!.vertical!!.offsetPx)
        assertTrue(scrolled.container("code")!!.vertical!!.canScrollNegative)

        setScrollMax(vertical, 300)
        val remaxed = cache.snapshot(source(), doc)
        assertNotSame(scrolled, remaxed)
        assertEquals(300f, remaxed.container("code")!!.vertical!!.maxValuePx)
        assertTrue(remaxed.container("code")!!.vertical!!.canScrollPositive)

        horizontal.dispatchRawDelta(20f)
        val horizontalScrolled = cache.snapshot(source(), doc)
        assertNotSame(remaxed, horizontalScrolled)
        assertEquals(20f, horizontalScrolled.container("code")!!.horizontal!!.offsetPx)

        val inset = ViewportContentInset(5f, 6f, 7f, 8f)
        val insetInput = initial.copy(contentInset = inset)
        val insetSnapshot = cache.snapshot(source(listOf(insetInput)), doc)
        assertNotSame(horizontalScrolled, insetSnapshot)
        assertEquals(SelectionRect(5f, 6f, 193f, 52f), insetSnapshot.container("code")!!.contentRect)
        assertEquals(inset, insetSnapshot.block("code")!!.contentTransform!!.contentInset)

        val wrappedInput = insetInput.copy(wrap = true)
        val wrapped = cache.snapshot(source(listOf(wrappedInput)), doc)
        assertNotSame(insetSnapshot, wrapped)
        assertNull(wrapped.container("code")!!.horizontal)
        assertTrue(wrapped.block("code")!!.contentTransform!!.wrapped)

        val reordered = cache.snapshot(source(listOf(wrappedInput.copy(registrationOrder = 4))), doc)
        assertNotSame(wrapped, reordered)
        assertEquals(4, reordered.container("code")!!.registrationOrder)

        containerCoords.bounds = Rect(10f, 10f, 150f, 50f)
        rig.bounds[containerCoords] = SelectionRect(10f, 10f, 150f, 50f)
        val moved = cache.snapshot(source(listOf(wrappedInput.copy(registrationOrder = 4))), doc)
        assertNotSame(reordered, moved)
        assertEquals(SelectionRect(10f, 10f, 150f, 50f), moved.container("code")!!.layoutBounds)

        val second =
            ContainerGeometryInput(
                "extra",
                SelectionContainerKind.COMPOSER,
                coordinates = rig.coords(SelectionRect(0f, 200f, 100f, 260f)),
            )
        val added = cache.snapshot(source(listOf(wrappedInput.copy(registrationOrder = 4), second)), doc)
        assertNotSame(moved, added)
        assertTrue(added.container("extra") != null)
        val removed = cache.snapshot(source(listOf(wrappedInput.copy(registrationOrder = 4))), doc)
        assertNotSame(added, removed)
        assertNull(removed.container("extra"))
    }

    @Test
    fun `geometry cache invalidates on outer list wheel region occlusions and host coordinates`() {
        val rig = GeometryRig(wheelRegion = SelectionRect(0f, 0f, 400f, 400f))
        val composer = rig.container("composer", SelectionContainerKind.COMPOSER, SelectionRect(0f, 300f, 400f, 360f))
        val doc = SelectionDocument(emptyList())
        fun source(
            host: SelectionRect = rig.host,
            outerList: OuterListGeometryInput? =
                OuterListGeometryInput(rig.outerCoords, 0f, rig.outer.height, false, true),
            wheelRegion: SelectionRect? = rig.wheelRegion,
            occlusions: List<SelectionRect> = emptyList(),
        ) = FakeGeometrySource(host, outerList, wheelRegion, emptyList(), listOf(composer), occlusions, rig.bounds)
        val cache = GeometrySnapshotCache()
        val first = cache.snapshot(source(), doc)
        assertSame(first, cache.snapshot(source(), doc))
        assertEquals(SelectionRect(0f, 300f, 400f, 360f), first.container("composer")!!.clipRect)

        val offset = cache.snapshot(
            source(outerList = OuterListGeometryInput(rig.outerCoords, 12f, rig.outer.height, false, true)),
            doc,
        )
        assertNotSame(first, offset)
        assertEquals(OuterScrollGeometry(12f, 480f, false, true), offset.outerScroll)
        assertEquals(12f, offset.outerContainer()!!.vertical!!.offsetPx)

        val viewport = cache.snapshot(
            source(outerList = OuterListGeometryInput(rig.outerCoords, 12f, 300f, false, true)),
            doc,
        )
        assertNotSame(offset, viewport)
        assertEquals(300f, viewport.outerScroll!!.viewportSizePx)

        val flags = cache.snapshot(
            source(outerList = OuterListGeometryInput(rig.outerCoords, 12f, 300f, true, false)),
            doc,
        )
        assertNotSame(viewport, flags)
        assertEquals(OuterScrollGeometry(12f, 300f, true, false), flags.outerScroll)

        rig.outerCoords.bounds = Rect(0f, 10f, 350f, 400f)
        rig.bounds[rig.outerCoords] = SelectionRect(0f, 10f, 350f, 400f)
        val movedOuter = cache.snapshot(
            source(outerList = OuterListGeometryInput(rig.outerCoords, 12f, 300f, true, false)),
            doc,
        )
        assertNotSame(flags, movedOuter)
        assertEquals(SelectionRect(0f, 10f, 350f, 400f), movedOuter.outerListViewport)

        val replacementOuter = rig.coords(SelectionRect(0f, 10f, 350f, 400f))
        val replacedOuter = cache.snapshot(
            source(outerList = OuterListGeometryInput(replacementOuter, 12f, 300f, true, false)),
            doc,
        )
        assertNotSame(movedOuter, replacedOuter)
        assertEquals(SelectionRect(0f, 10f, 350f, 400f), replacedOuter.outerListViewport)

        val widerHost = cache.snapshot(
            source(
                host = SelectionRect(0f, 0f, 500f, 600f),
                outerList = OuterListGeometryInput(replacementOuter, 12f, 300f, true, false),
            ),
            doc,
        )
        assertNotSame(replacedOuter, widerHost)
        assertEquals(SelectionRect(0f, 0f, 500f, 600f), widerHost.hostViewport)

        val narrowerWheel = cache.snapshot(
            source(
                host = SelectionRect(0f, 0f, 500f, 600f),
                outerList = OuterListGeometryInput(replacementOuter, 12f, 300f, true, false),
                wheelRegion = SelectionRect(0f, 0f, 300f, 400f),
            ),
            doc,
        )
        assertNotSame(widerHost, narrowerWheel)
        assertEquals(SelectionRect(0f, 300f, 300f, 360f), narrowerWheel.container("composer")!!.clipRect)

        val occlusion = SelectionRect(10f, 10f, 50f, 50f)
        val occluded = cache.snapshot(
            source(
                host = SelectionRect(0f, 0f, 500f, 600f),
                outerList = OuterListGeometryInput(replacementOuter, 12f, 300f, true, false),
                wheelRegion = SelectionRect(0f, 0f, 300f, 400f),
                occlusions = listOf(occlusion),
            ),
            doc,
        )
        assertNotSame(narrowerWheel, occluded)
        assertEquals(listOf(occlusion), occluded.occlusionRects)

        val changedOcclusion = cache.snapshot(
            source(
                host = SelectionRect(0f, 0f, 500f, 600f),
                outerList = OuterListGeometryInput(replacementOuter, 12f, 300f, true, false),
                wheelRegion = SelectionRect(0f, 0f, 300f, 400f),
                occlusions = listOf(SelectionRect(10f, 10f, 70f, 50f)),
            ),
            doc,
        )
        assertNotSame(occluded, changedOcclusion)
        assertEquals(listOf(SelectionRect(10f, 10f, 70f, 50f)), changedOcclusion.occlusionRects)

        val hostCoordinates = FakeLayoutCoordinates(Rect(0f, 0f, 500f, 600f))
        val withHost = cache.snapshot(
            source(
                host = SelectionRect(0f, 0f, 500f, 600f),
                outerList = OuterListGeometryInput(replacementOuter, 12f, 300f, true, false),
                wheelRegion = SelectionRect(0f, 0f, 300f, 400f),
                occlusions = listOf(occlusion),
            ),
            doc,
            hostCoordinates = hostCoordinates,
        )
        assertNotSame(changedOcclusion, withHost)
        assertSame(
            withHost,
            cache.snapshot(
                source(
                    host = SelectionRect(0f, 0f, 500f, 600f),
                    outerList = OuterListGeometryInput(replacementOuter, 12f, 300f, true, false),
                    wheelRegion = SelectionRect(0f, 0f, 300f, 400f),
                    occlusions = listOf(occlusion),
                ),
                doc,
                hostCoordinates = hostCoordinates,
            ),
        )
    }

    @Test
    fun `controller geometry cache survives selection moves and invalidates live inputs`() {
        val controller = selectionController()
        val doc = SelectionDocument(listOf(block("b", "aa\nbb", messageId = "m"), block("c", "cc", messageId = "m")))
        controller.updateDocument(doc)
        val coords = FakeLayoutCoordinates(Rect(0f, 0f, 200f, 60f))
        val probe = MutableProbe(200f, 60f) { 0 }
        controller.registerBlock("b", coords, { null }, "vp", probe)
        val cCoords = FakeLayoutCoordinates(Rect(0f, 100f, 200f, 120f))
        controller.registerBlock("c", cCoords, { null }, null, FakeTextProbe(200f, 20f) { 0 })
        var inset = ViewportContentInset.Zero
        var wrap = false
        val vertical = scrollStateWithMax(0, 200)
        val horizontal = scrollStateWithMax(0, 100)
        val portCoords = FakeLayoutCoordinates(Rect(0f, 0f, 200f, 60f))
        controller.registerScrollPort(
            "vp-token",
            SelectionContainerKind.CODE_BLOCK,
            portCoords,
            vertical,
            horizontal,
            { inset },
            { wrap },
            "vp",
        )
        val wheelCoords = FakeLayoutCoordinates(Rect(0f, 0f, 400f, 400f))
        controller.registerWheelRegion(wheelCoords)
        val exclusionCoords = FakeLayoutCoordinates(Rect(10f, 10f, 50f, 50f))
        val exclusionKey = Any()
        controller.registerExclusion(exclusionKey, exclusionCoords)

        val first = controller.geometrySnapshot()
        assertSame(first, controller.geometrySnapshot())
        assertTrue(controller.onPointerDown(SelectionPoint(10f, 10f), doc.endpoint("b", 0), inViewport = true))
        controller.onPointerMove(SelectionPoint(100f, 40f))
        assertSame(first, controller.geometrySnapshot())
        controller.onPointerUp(SelectionPoint(100f, 40f))
        assertSame(first, controller.geometrySnapshot())

        controller.notifyLayoutChanging()
        val laidOut = controller.geometrySnapshot()
        assertNotSame(first, laidOut)
        assertEquals(first.hostViewport, laidOut.hostViewport)
        assertEquals(first.blocks.map { it.blockKey }, laidOut.blocks.map { it.blockKey })

        controller.onHostSizeChanged(500, 620)
        val resized = controller.geometrySnapshot()
        assertNotSame(laidOut, resized)
        assertEquals(SelectionRect(0f, 0f, 500f, 620f), resized.hostViewport)

        controller.onHostCoordinates(FakeLayoutCoordinates(Rect(0f, 0f, 500f, 620f)))
        val movedHost = controller.geometrySnapshot()
        assertNotSame(resized, movedHost)

        coords.bounds = Rect(0f, 0f, 200f, 40f)
        val movedBlock = controller.geometrySnapshot()
        assertNotSame(movedHost, movedBlock)
        assertEquals(SelectionRect(0f, 0f, 200f, 40f), movedBlock.block("b")!!.layoutBounds)

        vertical.dispatchRawDelta(30f)
        val scrolled = controller.geometrySnapshot()
        assertNotSame(movedBlock, scrolled)
        assertEquals(30f, scrolled.container("vp")!!.vertical!!.offsetPx)

        inset = ViewportContentInset(2f, 3f, 4f, 5f)
        val insetSnapshot = controller.geometrySnapshot()
        assertNotSame(scrolled, insetSnapshot)
        assertEquals(inset, insetSnapshot.block("b")!!.contentTransform!!.contentInset)
        wrap = true
        val wrapped = controller.geometrySnapshot()
        assertNotSame(insetSnapshot, wrapped)
        assertTrue(wrapped.block("b")!!.contentTransform!!.wrapped)

        exclusionCoords.bounds = Rect(10f, 10f, 90f, 50f)
        val excluded = controller.geometrySnapshot()
        assertNotSame(wrapped, excluded)
        assertEquals(listOf(SelectionRect(10f, 10f, 90f, 50f)), excluded.occlusionRects)

        wheelCoords.bounds = Rect(0f, 0f, 300f, 400f)
        val narrowed = controller.geometrySnapshot()
        assertNotSame(excluded, narrowed)
    }

    @Test
    fun `controller geometry cache update refreshes hit copy highlight and selection ranges`() {
        val writes = mutableListOf<String>()
        val controller = selectionController(clipboard = PlainTextClipboard { writes += it })
        val oldText = "aa\nbb\ncc"
        val doc = SelectionDocument(listOf(block("b", oldText, messageId = "m")))
        controller.updateDocument(doc)
        val coords = FakeLayoutCoordinates(Rect(0f, 0f, 200f, 80f))
        val probe = MutableProbe(200f, 80f) { p ->
            val line = (p.y / 20f).toInt().coerceIn(0, 3)
            val column = (p.x / 20f).toInt().coerceIn(0, 2)
            line * 3 + column
        }
        controller.registerBlock("b", coords, { null }, "vp", probe)
        registerTestScrollPort(
            controller,
            "vp-token",
            SelectionContainerKind.TOOL_OUTPUT,
            SelectionRect(0f, 0f, 200f, 80f),
            scrollStateWithMax(0, 0),
            selectionViewportKey = "vp",
        )
        val first = controller.geometrySnapshot()
        val beforeHit = mapPointToText(first, "b", SelectionPoint(20f, 70f))
        val beforeHighlight = blockHighlight(first, "b", listOf(0..oldText.length), oldText.length)
        assertEquals(TextPosition(oldText.length, oldText.length), beforeHit)
        assertTrue(controller.onPointerDown(SelectionPoint(20f, 10f), doc.endpoint("b", 2), inViewport = true))
        controller.onPointerMove(SelectionPoint(40f, 70f))
        assertEquals(CopyResult.Copied, controller.copySelectionSnapshot())
        assertEquals("\nbb\ncc", writes.single())
        assertSame(first, controller.geometrySnapshot())

        val newText = "aa\nbb\ncc\ndd"
        val updatedDoc = SelectionDocument(listOf(block("b", newText, messageId = "m")))
        controller.updateDocument(updatedDoc)
        val updated = controller.geometrySnapshot()
        assertNotSame(first, updated)
        assertEquals(newText, updated.block("b")!!.block.text)
        assertEquals(TextPosition(10, 10), mapPointToText(updated, "b", SelectionPoint(20f, 70f)))
        assertTrue(beforeHighlight != blockHighlight(updated, "b", listOf(0..newText.length), newText.length))
        assertEquals(listOf(2..8), controller.selectionRanges("b"))

        controller.onPointerMove(SelectionPoint(40f, 70f))
        assertSame(updated, controller.geometrySnapshot())
        assertEquals(listOf(2..11), controller.selectionRanges("b"))
        assertEquals(CopyResult.Copied, controller.copySelectionSnapshot())
        assertEquals("\nbb\ncc\ndd", writes.last())
        assertTrue(writes.last() != writes.first())
        controller.dispose()
    }

    @Test
    fun `resolver injected index provider reuses memo and refreshes on text identity change`() {
        val memo = CodeTextMemo()
        val seen = mutableListOf<CodeTextIndex>()
        val resolver = SelectionIntervalResolver { block -> memo.index(block.key, block.text).also { seen += it } }
        val rowText = "row0\nrow1"
        val doc =
            SelectionDocument(
                listOf(
                    block("before", "head", messageId = "m"),
                    rowBlock("row", rowText, messageId = "m"),
                    block("after", "tail", messageId = "m"),
                ),
            )
        val range = doc.normalizeRange(doc.endpoint("before", 0), doc.endpoint("after", 2))!!
        val first = resolver.resolve(doc, range, interaction = true)
        assertEquals(listOf(0..rowText.length), first["row"])
        val firstIndex = seen.single()
        assertSame(firstIndex, memo.index("row", rowText))
        assertEquals(first, SelectionIntervalResolver().resolve(doc, range, interaction = true))

        seen.clear()
        assertEquals(first, resolver.resolve(doc, range, interaction = true))
        assertSame(firstIndex, seen.single())

        val grownText = "$rowText\nrow2"
        val grown =
            SelectionDocument(
                listOf(
                    block("before", "head", messageId = "m"),
                    rowBlock("row", grownText, messageId = "m"),
                    block("after", "tail", messageId = "m"),
                ),
            )
        val grownRange = grown.normalizeRange(grown.endpoint("before", 0), grown.endpoint("after", 2))!!
        seen.clear()
        val grownResult = resolver.resolve(grown, grownRange, interaction = true)
        assertEquals(listOf(rowExpandedRange(grownText, 0, grownText.length)), listOf(grownResult["row"]!!.single()))
        val grownIndex = seen.single()
        assertNotSame(firstIndex, grownIndex)
        assertEquals(3, grownIndex.lineCount)

        val replacedText = "other\nnext"
        val replaced =
            SelectionDocument(
                listOf(
                    block("before", "head", messageId = "m"),
                    rowBlock("row", replacedText, messageId = "m"),
                    block("after", "tail", messageId = "m"),
                ),
            )
        val replacedRange = replaced.normalizeRange(replaced.endpoint("before", 0), replaced.endpoint("after", 2))!!
        seen.clear()
        val replacedResult = resolver.resolve(replaced, replacedRange, interaction = true)
        assertEquals(
            listOf(rowExpandedRange(replacedText, 0, replacedText.length)),
            listOf(replacedResult["row"]!!.single()),
        )
        val replacedIndex = seen.single()
        assertNotSame(grownIndex, replacedIndex)

        val copyText = String(grownText.toCharArray())
        val copyDoc =
            SelectionDocument(
                listOf(
                    block("before", "head", messageId = "m"),
                    rowBlock("row", copyText, messageId = "m"),
                    block("after", "tail", messageId = "m"),
                ),
            )
        val copyRange = copyDoc.normalizeRange(copyDoc.endpoint("before", 0), copyDoc.endpoint("after", 2))!!
        seen.clear()
        val copyResult = resolver.resolve(copyDoc, copyRange, interaction = true)
        assertEquals(listOf(rowExpandedRange(grownText, 0, grownText.length)), listOf(copyResult["row"]!!.single()))
        val copyIndex = seen.single()
        assertNotSame(grownIndex, copyIndex)
        assertSame(copyIndex, memo.index("row", copyText))
    }

    @Test
    fun `geometry snapshot carries memo text index for member viewport and highlight`() {
        val memo = CodeTextMemo()
        val text = "line0\nline1\nline2"
        val code = block("code", text, kind = SelectionBlockKind.CODE)
        val index = memo.index(code.key, text)
        var indexCalls = 0
        val rig = GeometryRig()
        val rect = SelectionRect(0f, 0f, 400f, 60f)
        val probe = FakeTextProbe(400f, 60f) { 0 }
        val container = rig.container(
            "code",
            SelectionContainerKind.CODE_BLOCK,
            rect,
            ScrollState(0),
            viewportKey = "code",
        )
        val input = rig.block(code, rect, probe, viewportKey = "code")
        fun source(textIndex: CodeTextIndex): GeometrySource = object : GeometrySource {
            override val hostViewport: SelectionRect = rig.host
            override val outerList = OuterListGeometryInput(rig.outerCoords, 0f, rig.outer.height, false, true)
            override val wheelRegion: SelectionRect? = null
            override fun blocks(): List<BlockGeometryInput> = listOf(input)
            override fun containers(): List<ContainerGeometryInput> = listOf(container)
            override fun occlusionRects(): List<SelectionRect> = emptyList()
            override fun boundsInHost(coordinates: LayoutCoordinates): SelectionRect? = rig.bounds[coordinates]
            override fun textIndex(block: SelectionBlock): CodeTextIndex = textIndex.also { indexCalls += 1 }
        }
        val snapshot = buildGeometrySnapshot(source(index), SelectionDocument(listOf(code)))
        assertEquals(1, indexCalls)
        val geometry = snapshot.block("code")!!
        assertSame(index, geometry.textIndex)
        assertEquals(CodeViewport(0, 2), snapshot.container("code")!!.members.single().viewport)
        val highlight = blockHighlight(snapshot, "code", listOf(0..text.length), text.length)
        assertEquals(1, indexCalls)
        val lineSpans = listOf(HighlightSpan(0, 5, false), HighlightSpan(6, 11, false), HighlightSpan(12, 17, false))
        assertEquals(BlockHighlight(SelectionRect(0f, 0f, 400f, 60f), lineSpans), highlight)

        val customIndex = CodeTextIndex("x\ny\nz\nw")
        val tallerRect = SelectionRect(0f, 0f, 400f, 80f)
        val tallContainer = rig.container(
            "code",
            SelectionContainerKind.CODE_BLOCK,
            tallerRect,
            ScrollState(0),
            viewportKey = "code",
        )
        val tallInput = rig.block(code, tallerRect, FakeTextProbe(400f, 80f) { 0 }, viewportKey = "code")
        val customSource = object : GeometrySource {
            override val hostViewport: SelectionRect = rig.host
            override val outerList = OuterListGeometryInput(rig.outerCoords, 0f, rig.outer.height, false, true)
            override val wheelRegion: SelectionRect? = null
            override fun blocks(): List<BlockGeometryInput> = listOf(tallInput)
            override fun containers(): List<ContainerGeometryInput> = listOf(tallContainer)
            override fun occlusionRects(): List<SelectionRect> = emptyList()
            override fun boundsInHost(coordinates: LayoutCoordinates): SelectionRect? = rig.bounds[coordinates]
            override fun textIndex(block: SelectionBlock): CodeTextIndex? = customIndex
        }
        val reused = buildGeometrySnapshot(customSource, SelectionDocument(listOf(code)))
        assertSame(customIndex, reused.block("code")!!.textIndex)
        assertEquals(CodeViewport(0, 3), reused.container("code")!!.members.single().viewport)
        val customSpans = listOf(
            HighlightSpan(0, 1, false),
            HighlightSpan(2, 3, false),
            HighlightSpan(4, 5, false),
            HighlightSpan(6, 7, false),
        )
        assertEquals(
            BlockHighlight(SelectionRect(0f, 0f, 400f, 80f), customSpans),
            blockHighlight(reused, "code", listOf(0..text.length), text.length),
        )
    }

    private class MutableProbe(
        override var widthPx: Float,
        override var heightPx: Float,
        private val hit: (SelectionPoint) -> Int,
    ) : TextGeometryProbe {
        override fun renderedOffsetAt(localPoint: SelectionPoint): Int = hit(localPoint)
    }

    private fun setScrollMax(state: ScrollState, maxValue: Int) {
        ScrollState::class.java.getMethod(
            "setMaxValue\$foundation",
            Int::class.javaPrimitiveType,
        ).invoke(state, maxValue)
    }
}
