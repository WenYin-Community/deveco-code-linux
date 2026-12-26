package org.deveco.code.session.ui.selection

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SelectionHitTestTest {
    private val viewport = SelectionRect(0f, 0f, 1000f, 1000f)
    private val point = SelectionPoint(10f, 10f)

    @Test
    fun `candidate anchor resolves text offset with inclusive bounds and grapheme bias`() {
        val block = block("m:0", "0123456789")
        val hit = SelectionHitTest(BlockOffsetResolver { _, p, b, _ -> (p.y - b.top).toInt().coerceIn(0, 10) })
        val doc = doc(block)
        val visible = listOf(visible(block, SelectionRect(10f, 20f, 110f, 60f)))
        fun candidate(p: SelectionPoint) = hit.candidateAnchor(doc, visible, p, viewport)
        assertEquals(SelectionEndpoint("m", "m:0", 7), candidate(SelectionPoint(40f, 27f)))
        assertEquals(SelectionEndpoint("m", "m:0", 7), candidate(SelectionPoint(110f, 27f)))
        val emoji = block("m:0", "a😀b")
        val emojiDoc = doc(emoji)
        val emojiVisible = listOf(visible(emoji, SelectionRect(0f, 0f, 100f, 40f)))
        val const = constHit(2)
        fun emojiAnchor(p: SelectionPoint) = const.candidateAnchor(emojiDoc, emojiVisible, p, viewport)
        assertEquals(SelectionEndpoint("m", "m:0", 1), emojiAnchor(point))
        assertEquals(SelectionEndpoint("m", "m:0", 3), const.dragFocus(emojiDoc, emojiVisible, point, viewport))
    }

    @Test
    fun `inline chip and math atoms keep strictly inside offsets inside atom range and grapheme boundaries`() {
        val chip = atomBlock("m:chip", "abchipcd", InlineAtomRange(2, 6, InlineAtomKind.OBJECT_CHIP))
        val chipDoc = doc(chip)
        val chipVisible = listOf(visible(chip, SelectionRect(0f, 0f, 200f, 40f)))
        fun anchor(raw: Int) = constHit(raw).candidateAnchor(chipDoc, chipVisible, point, viewport)?.offset
        fun focus(raw: Int) = constHit(raw).dragFocus(chipDoc, chipVisible, point, viewport)?.offset
        assertEquals(listOf(3, 5, 4, 2, 6), listOf(3, 5, 4, 2, 6).map { anchor(it) })
        assertEquals(listOf(3, 5, 4), listOf(3, 5, 4).map { focus(it) })
        val math = atomBlock("m:math", "abmathzcd", InlineAtomRange(2, 7, InlineAtomKind.INLINE_MATH))
        val mathDoc = doc(math)
        val mathVisible = listOf(visible(math, SelectionRect(0f, 0f, 200f, 40f)))
        fun mathAnchor(raw: Int) = constHit(raw).candidateAnchor(mathDoc, mathVisible, point, viewport)?.offset
        fun mathFocus(raw: Int) = constHit(raw).dragFocus(mathDoc, mathVisible, point, viewport)?.offset
        assertEquals(listOf(3, 6, 2, 7), listOf(3, 6, 2, 7).map { mathAnchor(it) })
        assertEquals(listOf(4, 6), listOf(4, 6).map { mathFocus(it) })
        val text = "abe\u0301xycd"
        val graphemeBlock = atomBlock("m:atom", text, InlineAtomRange(2, 6, InlineAtomKind.OBJECT_CHIP))
        val graphemeDoc = doc(graphemeBlock)
        val graphemeVisible = listOf(visible(graphemeBlock, SelectionRect(0f, 0f, 200f, 40f)))
        val hit = constHit(3)
        val anchor = hit.candidateAnchor(graphemeDoc, graphemeVisible, point, viewport)!!
        assertEquals(4, snapOffsetToGrapheme(text, anchor.offset, false))
        val anchoredFocus = hit.dragFocus(
            graphemeDoc,
            graphemeVisible,
            point,
            viewport,
            SelectionEndpoint("m", "m:atom", 2),
        )
        assertEquals(4, anchoredFocus!!.offset)
        val surrogateAtom = atomBlock("m:atom", "😀x", InlineAtomRange(0, 2, InlineAtomKind.OBJECT_CHIP))
        val all = doc(block("m:before", "before"), surrogateAtom, block("m:after", "after"))
        val atomVisible = listOf(visible(surrogateAtom, SelectionRect(0f, 100f, 200f, 140f)))
        val atomPoint = SelectionPoint(50f, 120f)
        val surrogateHit = constHit(1)
        fun drag(anchorPoint: SelectionEndpoint) =
            surrogateHit.dragFocus(all, atomVisible, atomPoint, viewport, anchorPoint)!!
        fun dragged(offset: Int): List<SelectedFragment> {
            val endpoint = SelectionEndpoint("m", "m:atom", offset)
            return all.selectedFragments(all.normalizeRange(endpoint, drag(endpoint))!!)
        }
        listOf(0, 2, 1).forEach { offset ->
            assertEquals(listOf(SelectedFragment(surrogateAtom, 0, 2)), dragged(offset))
        }
        val atomOnly = doc(surrogateAtom)
        val candidate = surrogateHit.candidateAnchor(atomOnly, atomVisible, atomPoint, viewport)!!
        assertEquals(0, candidate.offset)
        assertEquals(2, surrogateHit.dragFocus(atomOnly, atomVisible, atomPoint, viewport)!!.offset)
        assertEquals(0, snapOffsetToGrapheme("😀x", candidate.offset, false))
    }

    @Test
    fun `atom blocks return whole endpoints and interior atom range expands in fragments`() {
        val atom = block("m:img", "formula", kind = SelectionBlockKind.ATOM)
        val hit = SelectionHitTest(BlockOffsetResolver { _, _, _, _ -> 0 })
        val atomDoc = doc(atom)
        val atomVisible = listOf(visible(atom, SelectionRect(100f, 100f, 200f, 200f)))
        fun candidate() = hit.candidateAnchor(atomDoc, atomVisible, SelectionPoint(150f, 150f), viewport)
        fun focus() = hit.dragFocus(atomDoc, atomVisible, SelectionPoint(150f, 150f), viewport)
        assertEquals(SelectionEndpoint("m", "m:img", 0, true), candidate())
        assertEquals(SelectionEndpoint("m", "m:img", 0, true), focus())
        val text = block("m:text", "0123456789")
        val both =
            listOf(visible(text, SelectionRect(0f, 0f, 300f, 40f)), visible(atom, SelectionRect(0f, 200f, 300f, 240f)))
        val bothFocus = hit.dragFocus(doc(text, atom), both, SelectionPoint(150f, 170f), viewport)
        assertEquals(SelectionEndpoint("m", "m:img", 0, true), bothFocus)
        val chip = atomBlock("m:chip", "abchipcd", InlineAtomRange(2, 6, InlineAtomKind.OBJECT_CHIP))
        val chipDoc = doc(chip)
        val range = chipDoc.normalizeRange(SelectionEndpoint("m", "m:chip", 2), SelectionEndpoint("m", "m:chip", 4))!!
        assertEquals(listOf(SelectedFragment(chip, 2, 6)), chipDoc.selectedFragments(range))
    }

    @Test
    fun `drag focus resolves gaps cards code margins empty areas and ignores clipped or offscreen regions`() {
        val a = block("m:a", "a".repeat(200))
        val b = block("m:b", "b".repeat(200))
        val document = doc(a, b)
        val visible =
            listOf(visible(a, SelectionRect(0f, 0f, 300f, 40f)), visible(b, SelectionRect(0f, 100f, 300f, 140f)))
        val hit = xHit()
        fun drag(p: SelectionPoint, d: SelectionDocument = document, v: List<VisibleSelectionBlock> = visible) =
            hit.dragFocus(d, v, p, viewport)
        assertEquals(SelectionEndpoint("m", "m:a", 200), drag(SelectionPoint(150f, 55f)))
        assertEquals(SelectionEndpoint("m", "m:b", 0), drag(SelectionPoint(150f, 85f)))
        assertEquals(SelectionEndpoint("m", "m:a", 200), drag(SelectionPoint(150f, 70f)))
        assertEquals(SelectionEndpoint("m", "m:a", 200), drag(SelectionPoint(150f, 70f), v = visible.reversed()))
        val cards =
            listOf(visible(a, SelectionRect(0f, 0f, 300f, 40f)), visible(b, SelectionRect(0f, 200f, 300f, 240f)))
        assertEquals(SelectionEndpoint("m", "m:a", 200), drag(SelectionPoint(150f, 70f), v = cards))
        assertEquals(SelectionEndpoint("m", "m:b", 0), drag(SelectionPoint(150f, 170f), v = cards))
        val code = block("m:code", "code text", kind = SelectionBlockKind.CODE)
        val codeDoc = doc(code)
        val codeVisible = listOf(visible(code, SelectionRect(100f, 100f, 400f, 140f)))
        val const = constHit(3)
        fun codeFocus(p: SelectionPoint) = const.dragFocus(codeDoc, codeVisible, p, viewport)
        assertEquals(SelectionEndpoint("m", "m:code", 0), codeFocus(SelectionPoint(200f, 40f)))
        assertEquals(SelectionEndpoint("m", "m:code", 9), codeFocus(SelectionPoint(200f, 300f)))
        val longBlock = block("m:0", "0123456789".repeat(100))
        val longDoc = doc(longBlock)
        val longVisible = listOf(visible(longBlock, SelectionRect(100f, 100f, 400f, 140f)))
        fun longFocus(p: SelectionPoint) = hit.dragFocus(longDoc, longVisible, p, viewport)
        assertEquals(SelectionEndpoint("m", "m:0", 0), longFocus(SelectionPoint(20f, 120f)))
        assertEquals(SelectionEndpoint("m", "m:0", 300), longFocus(SelectionPoint(700f, 120f)))
        val emptyBlock = block("m:0", "a".repeat(200))
        val emptyVisible = listOf(visible(emptyBlock, SelectionRect(100f, 100f, 400f, 140f)))
        val emptyFocus = drag(SelectionPoint(200f, 500f), doc(emptyBlock), emptyVisible)
        assertEquals(SelectionEndpoint("m", "m:0", 200), emptyFocus)
        val zeroDoc = doc(block("m:0", "0123456789"))
        val zeroVisible = listOf(visible(zeroDoc.blocks.single(), SelectionRect(100f, 100f, 400f, 140f)))
        assertEquals(SelectionEndpoint("m", "m:0", 0), drag(SelectionPoint(-50f, -80f), zeroDoc, zeroVisible))
        val clipped = block("m:clipped", "a".repeat(100))
        val partial = block("m:partial", "b".repeat(200))
        val offscreen = block("m:offscreen", "c".repeat(10))
        val clippedDocument = doc(clipped, partial, offscreen)
        val regions = listOf(
            visible(clipped, SelectionRect(0f, -50f, 300f, 50f), SelectionRect(0f, 0f, 300f, 50f)),
            visible(partial, SelectionRect(0f, 100f, 300f, 300f), SelectionRect(0f, 100f, 300f, 200f)),
            visible(offscreen, SelectionRect(0f, 1200f, 300f, 1240f)),
        )
        val y = yHit()
        fun clippedDrag(p: SelectionPoint) = y.dragFocus(clippedDocument, regions, p, viewport)
        fun clippedAnchor(p: SelectionPoint) = y.candidateAnchor(clippedDocument, regions, p, viewport)
        assertEquals(SelectionEndpoint("m", "m:clipped", 0), clippedDrag(SelectionPoint(100f, -10f)))
        assertEquals(SelectionEndpoint("m", "m:clipped", 25), clippedAnchor(SelectionPoint(100f, 25f)))
        assertEquals(SelectionEndpoint("m", "m:partial", 200), clippedDrag(SelectionPoint(100f, 250f)))
        assertEquals(SelectionEndpoint("m", "m:partial", 200), clippedDrag(SelectionPoint(100f, 1500f)))
    }

    @Test
    fun `drag focus clamps outside viewport rejects invisible points and handles empty blocks`() {
        val block = block("m:0", "0123456789")
        var received: SelectionPoint? = null
        val hit = SelectionHitTest(
            BlockOffsetResolver { _, p, _, _ ->
                received = p
                0
            },
        )
        val document = doc(block)
        val visible = listOf(visible(block, SelectionRect(100f, 100f, 400f, 140f)))
        fun drag(p: SelectionPoint) = hit.dragFocus(document, visible, p, viewport)
        drag(SelectionPoint(-50f, 120f))
        assertEquals(SelectionPoint(100f, 120f), received)
        drag(SelectionPoint(1500f, 120f))
        assertEquals(SelectionPoint(400f, 120f), received)
        assertEquals(SelectionEndpoint("m", "m:0", 0), drag(SelectionPoint(-50f, -80f)))
        assertEquals(SelectionEndpoint("m", "m:0", 10), drag(SelectionPoint(700f, 5000f)))
        val x = xHit()
        val xDoc = doc(block("m:0", "0123456789"))
        val fullVisible = listOf(visible(xDoc.blocks.single(), SelectionRect(0f, 0f, 1000f, 1000f)))
        val small = SelectionRect(0f, 0f, 500f, 500f)
        val xFocus = x.dragFocus(xDoc, fullVisible, SelectionPoint(700f, 200f), small)
        assertEquals(SelectionEndpoint("m", "m:0", 10), xFocus)
        val foreignVisible = listOf(visible(block("m:foreign", "0123456789"), SelectionRect(0f, 0f, 100f, 40f)))
        val offscreen = listOf(visible(block, SelectionRect(0f, 2000f, 100f, 2040f)))
        assertNull(hit.candidateAnchor(document, emptyList(), SelectionPoint(100f, 100f), viewport))
        assertNull(hit.dragFocus(document, emptyList(), SelectionPoint(100f, 100f), viewport))
        assertNull(hit.candidateAnchor(document, foreignVisible, SelectionPoint(50f, 20f), viewport))
        assertNull(hit.dragFocus(document, foreignVisible, SelectionPoint(50f, 20f), viewport))
        assertNull(hit.candidateAnchor(document, offscreen, SelectionPoint(50f, 50f), viewport))
        assertNull(hit.dragFocus(document, offscreen, SelectionPoint(50f, 50f), viewport))
    }

    @Test
    fun `classify press prioritizes outside exclusion direct neutral and clips exclusions`() {
        val block = block("m:0", "0123456789")
        val hit = yHit()
        val document = doc(block)
        val visible = listOf(visible(block, SelectionRect(10f, 20f, 110f, 60f)))
        fun press(
            p: SelectionPoint,
            exclusions: List<SelectionRect> = emptyList(),
            d: SelectionDocument = document,
            v: List<VisibleSelectionBlock> = visible,
            host: SelectionRect = viewport,
        ) = hit.classifyPress(d, v, exclusions, p, host)
        val direct = press(SelectionPoint(40f, 27f))
        assertEquals(SelectionPressKind.DIRECT, direct.kind)
        assertEquals(SelectionEndpoint("m", "m:0", 7), direct.anchor)
        val excluded = press(SelectionPoint(60f, 27f), listOf(SelectionRect(50f, 10f, 150f, 70f)))
        val farExclusion = listOf(SelectionRect(500f, 400f, 600f, 450f))
        assertEquals(SelectionPressKind.EXCLUDED, press(SelectionPoint(550f, 420f), farExclusion).kind)
        val neutral = press(SelectionPoint(500f, 500f))
        val small = SelectionRect(0f, 0f, 100f, 100f)
        val clipped = listOf(SelectionRect(80f, 10f, 140f, 40f).intersect(small)!!)
        assertEquals(SelectionPressKind.EXCLUDED, press(SelectionPoint(90f, 27f), clipped, host = small).kind)
        assertEquals(SelectionPressKind.EXCLUDED, press(SelectionPoint(100f, 40f), clipped, host = small).kind)
        assertEquals(SelectionPressKind.DIRECT, press(SelectionPoint(90f, 27f), host = small).kind)
        val outside = press(SelectionPoint(700f, 200f), listOf(SelectionRect(0f, 0f, 1000f, 1000f)), host = small)
        assertEquals(listOf(SelectionPressKind.EXCLUDED, null), listOf(excluded.kind, excluded.anchor))
        assertEquals(listOf(SelectionPressKind.NEUTRAL, null), listOf(neutral.kind, neutral.anchor))
        assertEquals(listOf(SelectionPressKind.OUTSIDE, null), listOf(outside.kind, outside.anchor))
        val clippedBlock = block("m:clipped", "a".repeat(100))
        val offscreen = block("m:offscreen", "b".repeat(100))
        val clipVisible = listOf(
            visible(clippedBlock, SelectionRect(0f, -50f, 300f, 50f), SelectionRect(0f, 0f, 300f, 50f)),
            visible(offscreen, SelectionRect(0f, 1200f, 300f, 1250f)),
        )
        val clipDoc = doc(clippedBlock, offscreen)
        fun clipPress(p: SelectionPoint) = press(p, d = clipDoc, v = clipVisible)
        assertEquals(SelectionPressKind.DIRECT, clipPress(SelectionPoint(100f, 25f)).kind)
        assertEquals(SelectionPressKind.NEUTRAL, clipPress(SelectionPoint(100f, 250f)).kind)
        assertEquals(SelectionPressKind.OUTSIDE, clipPress(SelectionPoint(100f, -10f)).kind)
    }

    @Test
    fun `nearest anchor resolves gaps boundaries margins atoms and ignores clipped offscreen blocks`() {
        val a = block("m:a", "a".repeat(200))
        val b = block("m:b", "b".repeat(200))
        val document = doc(a, b)
        val visible =
            listOf(visible(a, SelectionRect(0f, 0f, 300f, 40f)), visible(b, SelectionRect(0f, 100f, 300f, 140f)))
        val hit = SelectionHitTest(
            BlockOffsetResolver { current, p, bounds, _ ->
                (p.x - bounds.left).toInt().coerceIn(0, current.text.length)
            },
        )
        fun anchor(p: SelectionPoint, d: SelectionDocument = document, v: List<VisibleSelectionBlock> = visible) =
            hit.nearestAnchor(d, v, p, viewport)
        assertEquals(SelectionEndpoint("m", "m:a", 200), anchor(SelectionPoint(150f, 55f)))
        assertEquals(SelectionEndpoint("m", "m:b", 0), anchor(SelectionPoint(150f, 85f)))
        val single = listOf(visible(a, SelectionRect(100f, 100f, 400f, 140f)))
        assertEquals(SelectionEndpoint("m", "m:a", 0), anchor(SelectionPoint(200f, 40f), v = single))
        assertEquals(SelectionEndpoint("m", "m:a", 200), anchor(SelectionPoint(200f, 300f), v = single))
        val longBlock = block("m:0", "0123456789".repeat(100))
        val longDoc = doc(longBlock)
        val longVisible = listOf(visible(longBlock, SelectionRect(100f, 100f, 400f, 140f)))
        assertEquals(SelectionEndpoint("m", "m:0", 0), anchor(SelectionPoint(20f, 120f), longDoc, longVisible))
        assertEquals(SelectionEndpoint("m", "m:0", 300), anchor(SelectionPoint(700f, 120f), longDoc, longVisible))
        val atom = block("m:img", "formula", kind = SelectionBlockKind.ATOM)
        val atomVisible = listOf(visible(atom, SelectionRect(100f, 100f, 200f, 140f)))
        val atomAnchor = yHit().nearestAnchor(doc(atom), atomVisible, SelectionPoint(150f, 170f), viewport)
        assertEquals(SelectionEndpoint("m", "m:img", 0, true), atomAnchor)
        val clipped = block("m:clipped", "a".repeat(100))
        val offscreen = block("m:offscreen", "b".repeat(100))
        val clipVisible = listOf(
            visible(clipped, SelectionRect(0f, -50f, 300f, 50f), SelectionRect(0f, 0f, 300f, 50f)),
            visible(offscreen, SelectionRect(0f, 1200f, 300f, 1250f)),
        )
        val clipAnchor = yHit().nearestAnchor(doc(clipped, offscreen), clipVisible, SelectionPoint(100f, 25f), viewport)
        assertEquals(SelectionEndpoint("m", "m:clipped", 25), clipAnchor)
    }

    private fun doc(vararg blocks: SelectionBlock): SelectionDocument = SelectionDocument(blocks.toList())
    private fun visible(block: SelectionBlock, bounds: SelectionRect, visibleBounds: SelectionRect = bounds) =
        VisibleSelectionBlock(block, bounds, visibleBounds)
    private fun constHit(raw: Int) = SelectionHitTest(BlockOffsetResolver { _, _, _, _ -> raw })
    private fun xHit() = SelectionHitTest(
        BlockOffsetResolver { b, p, v, _ ->
            (p.x - v.left).toInt().coerceIn(0, b.text.length)
        },
    )
    private fun yHit() = SelectionHitTest(
        BlockOffsetResolver { b, p, v, _ ->
            (p.y - v.top).toInt().coerceIn(0, b.text.length)
        },
    )
    private fun atomBlock(key: String, text: String, range: InlineAtomRange): SelectionBlock {
        val segments = mutableListOf<SelectionTextSegment>()
        if (range.copyStart > 0) segments += SelectionTextSegment(0, range.copyStart, 0, range.copyStart)
        segments += SelectionTextSegment(range.copyStart, range.copyEnd, range.copyStart, range.copyEnd, range.kind)
        if (range.copyEnd <
            text.length
        ) {
            segments += SelectionTextSegment(range.copyEnd, text.length, range.copyEnd, text.length)
        }
        return block(key, text, textMap = selectionTextMap(text.length, text.length, segments))
    }
}
