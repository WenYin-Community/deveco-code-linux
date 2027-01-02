package org.deveco.code.session.ui.markdown

import org.deveco.code.session.ui.selection.InlineAtomKind
import org.deveco.code.session.ui.selection.InlineAtomRange
import org.deveco.code.session.ui.selection.markdownInlines
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownInlineSelectionTest {
    @Test
    fun `strong emphasis inline code and links keep character precise copy text without markdown syntax`() {
        val selection =
            buildMarkdownInlineSelection(markdownInlines("a *e* **b** ~~s~~ `code()` [link](https://x)"), chips = false)
        assertEquals("a e b s code() link", selection.copyText)
        val map = selection.map
        assertEquals(selection.copyText.length, map.renderedLength)
        assertEquals(
            (0..selection.copyText.length).toList(),
            (0..selection.copyText.length).map(map::copyOffsetForRenderedOffset),
        )
        assertEquals(
            listOf(3..9, 3..9),
            listOf(map.copyRangeForRenderedRange(3, 9), map.renderedRangeForCopyRange(3, 9)),
        )
    }

    @Test
    fun `local file chip is an object atom that strips icon slot and gap placeholders from copy`() {
        val selection =
            buildMarkdownInlineSelection(markdownInlines("see [Main.kt](/repo/src/Main.kt) now"), chips = true)
        assertEquals("see Main.kt now", selection.copyText)
        val map = selection.map
        assertEquals(16, map.renderedLength)
        val start = selection.copyText.indexOf("Main.kt")
        val end = start + "Main.kt".length
        assertEquals(listOf(InlineAtomRange(start, end, InlineAtomKind.OBJECT_CHIP)), map.atoms)
        assertEquals(
            listOf(3, start, start, end, end + 1),
            listOf(3, 4, 5, 12, 13).map(map::copyOffsetForRenderedOffset),
        )
        assertEquals(
            listOf(5..12, start..end, start..end, 5..12),
            listOf(
                map.renderedRangeForCopyRange(start, end),
                map.copyRangeForRenderedRange(5, 12),
                map.copyRangeForRenderedRange(6, 7),
                map.renderedRangeForCopyRange(start + 1, start + 2),
            ),
        )
        assertEquals(
            listOf(0, selection.copyText.length, 0..selection.copyText.length, 0..map.renderedLength),
            listOf(
                map.copyOffsetForRenderedOffset(-10),
                map.copyOffsetForRenderedOffset(999),
                map.copyRangeForRenderedRange(-10, 999),
                map.renderedRangeForCopyRange(-10, 999),
            ),
        )
    }

    @Test
    fun `custom label on a local file chip stays the selection and copy text`() {
        val selection =
            buildMarkdownInlineSelection(markdownInlines("[打开报告](file:///C:/docs/report.html)"), chips = true)
        assertEquals("打开报告", selection.copyText)
        assertEquals("打开报告".length + CHIP_ICON_SLOT_TEXT.length, selection.map.renderedLength)
        assertEquals(
            listOf(InlineAtomRange(0, "打开报告".length, InlineAtomKind.OBJECT_CHIP)),
            selection.map.atoms,
        )
        val plain = buildMarkdownInlineSelection(
            markdownInlines("[打开报告](file:///C:/docs/report.html)"),
            chips = false,
        )
        assertEquals("打开报告", plain.copyText)
    }

    @Test
    fun `remote link labels keep inline math placeholders and failed source`() {
        val inlines = markdownInlines("[公式 \$E=mc^2\$](https://example.com)")
        val rendered = buildMarkdownInlineSelection(inlines, chips = true)
        assertEquals("公式 E=mc^2", rendered.copyText)
        assertEquals("公式 ".length + INLINE_MATH_PLACEHOLDER_TEXT.length, rendered.map.renderedLength)
        assertEquals(
            listOf(InlineAtomRange("公式 ".length, "公式 E=mc^2".length, InlineAtomKind.INLINE_MATH)),
            rendered.map.atoms,
        )
        val failed = buildMarkdownInlineSelection(inlines, chips = true) { it == "E=mc^2" }
        assertEquals("公式 \$E=mc^2\$", failed.copyText)
        assertEquals(failed.copyText.length, failed.map.renderedLength)
        assertTrue(failed.map.atoms.isEmpty())
    }

    @Test
    fun `remote link labels keep image fallback text and omit html comments`() {
        val image = buildMarkdownInlineSelection(markdownInlines("[![](badge.svg)](https://example.com)"), chips = true)
        assertEquals("badge.svg", image.copyText)
        assertEquals("badge.svg".length, image.map.renderedLength)

        val comment =
            buildMarkdownInlineSelection(markdownInlines("[a <!-- c --> b](https://example.com)"), chips = true)
        assertEquals("a  b", comment.copyText)
        assertEquals("a  b".length, comment.map.renderedLength)
    }

    @Test
    fun `local file chip rich labels match rendered length copy text and fallback`() {
        val math = markdownInlines("[\$x^2\$](file:///C:/docs/report.html)")
        val mathChip = buildMarkdownInlineSelection(math, chips = true)
        assertEquals("x^2", mathChip.copyText)
        assertEquals(
            CHIP_ICON_SLOT_TEXT.length + INLINE_MATH_PLACEHOLDER_TEXT.length,
            mathChip.map.renderedLength,
        )
        assertEquals(
            listOf(InlineAtomRange(0, "x^2".length, InlineAtomKind.OBJECT_CHIP)),
            mathChip.map.atoms,
        )

        val mathFailed = buildMarkdownInlineSelection(math, chips = true) { it == "x^2" }
        assertEquals("\$x^2\$", mathFailed.copyText)
        assertEquals(CHIP_ICON_SLOT_TEXT.length + "\$x^2\$".length, mathFailed.map.renderedLength)

        val mathPlain = buildMarkdownInlineSelection(math, chips = false)
        assertEquals("x^2", mathPlain.copyText)
        assertEquals(INLINE_MATH_PLACEHOLDER_TEXT.length, mathPlain.map.renderedLength)
        assertEquals(
            listOf(InlineAtomRange(0, "x^2".length, InlineAtomKind.INLINE_MATH)),
            mathPlain.map.atoms,
        )

        val image = buildMarkdownInlineSelection(
            markdownInlines("[![](pic.png)](file:///C:/docs/report.html)"),
            chips = true,
        )
        assertEquals("pic.png", image.copyText)
        assertEquals(CHIP_ICON_SLOT_TEXT.length + "pic.png".length, image.map.renderedLength)

        val fallback = buildMarkdownInlineSelection(
            markdownInlines("[ ](file:///C:/docs/report.html)"),
            chips = true,
        )
        assertEquals("report.html", fallback.copyText)
        assertEquals(
            listOf(InlineAtomRange(0, "report.html".length, InlineAtomKind.OBJECT_CHIP)),
            fallback.map.atoms,
        )
    }

    @Test
    fun `local file label stays plain text without chips and remote link or inline code stay character selectable`() {
        val plain = buildMarkdownInlineSelection(markdownInlines("[Main.kt](/repo/src/Main.kt)"), chips = false)
        assertEquals(
            listOf("Main.kt", "Main.kt".length, true),
            listOf(plain.copyText, plain.map.renderedLength, plain.map.atoms.isEmpty()),
        )
        assertEquals(0.."Main.kt".length, plain.map.renderedRangeForCopyRange(0, "Main.kt".length))
        val styled = buildMarkdownInlineSelection(markdownInlines("[site](https://example.com) `code()`"), chips = true)
        assertEquals(listOf("site code()", true), listOf(styled.copyText, styled.map.atoms.isEmpty()))
        assertEquals(
            listOf(0..4, 5..11),
            listOf(styled.map.renderedRangeForCopyRange(0, 4), styled.map.renderedRangeForCopyRange(5, 11)),
        )
    }

    @Test
    fun `inline math is one atom whose copy text is raw latex`() {
        val selection = buildMarkdownInlineSelection(markdownInlines("Before \$x+1\$ after"), chips = false)
        val start = selection.copyText.indexOf("x+1")
        val end = start + "x+1".length
        val renderedStart = "Before ".length
        assertEquals(
            listOf(
                "Before x+1 after",
                14,
                listOf(InlineAtomRange(start, end, InlineAtomKind.INLINE_MATH)),
            ),
            listOf(selection.copyText, selection.map.renderedLength, selection.map.atoms),
        )
        assertEquals(
            listOf(
                renderedStart..renderedStart + 1,
                start..end,
                renderedStart..renderedStart + 1,
                0..selection.copyText.length,
            ),
            listOf(
                selection.map.renderedRangeForCopyRange(start, end),
                selection.map.copyRangeForRenderedRange(renderedStart, renderedStart + 1),
                selection.map.renderedRangeForCopyRange(start + 1, start + 2),
                selection.map.copyRangeForRenderedRange(0, selection.map.renderedLength),
            ),
        )
        assertEquals(
            listOf(0, 1, 2, 3, 4, 5, 6, 7, 10, 11, 12, 13, 14, 15, 16),
            (0..selection.map.renderedLength).map(selection.map::copyOffsetForRenderedOffset),
        )
        assertEquals(
            selection.copyText.length,
            selection.map.copyOffsetForRenderedOffset(selection.map.renderedLength),
        )
    }

    @Test
    fun `mixed inline math placeholders compress rendered offsets while copying complete tail`() {
        val markdown =
            "一行包含 **粗体**、*斜体*、`inline code`、[远程链接](https://example.com)、" +
                "行内公式 \$E=mc^2\$、行内坏公式 \$\\frac{1}{\$、以及 <span>HTML 文本。</span>"
        val inlines = markdownInlines(markdown)
        val selection = buildMarkdownInlineSelection(inlines, chips = false)
        val copy = "一行包含 粗体、斜体、inline code、远程链接、行内公式 E=mc^2、行内坏公式 \\frac{1}{、以及 HTML 文本。"
        assertEquals(copy, selection.copyText)
        assertEquals(copy.length - 13, selection.map.renderedLength)
        val firstStart = copy.indexOf("E=mc^2")
        val secondStart = copy.indexOf("\\frac{1}{")
        assertEquals(
            listOf(
                InlineAtomRange(firstStart, firstStart + 6, InlineAtomKind.INLINE_MATH),
                InlineAtomRange(secondStart, secondStart + 9, InlineAtomKind.INLINE_MATH),
            ),
            selection.map.atoms,
        )
        assertEquals(
            copy.length,
            selection.map.copyOffsetForRenderedOffset(selection.map.renderedLength),
        )
        val full = selection.map.copyRangeForRenderedRange(0, selection.map.renderedLength)
        assertEquals(0..copy.length, full)
        assertEquals(copy, selection.copyText.substring(full.first, full.last))
        assertTrue(copy.endsWith("、以及 HTML 文本。"))
        val failed = buildMarkdownInlineSelection(inlines, chips = false) { it == "\\frac{1}{" }
        assertEquals(copy.replace("\\frac{1}{", "\$\\frac{1}{\$"), failed.copyText)
        assertEquals(failed.copyText.length - 5, failed.map.renderedLength)
        assertEquals(
            listOf(InlineAtomRange(firstStart, firstStart + 6, InlineAtomKind.INLINE_MATH)),
            failed.map.atoms,
        )
        assertEquals(
            failed.copyText.length,
            failed.map.copyOffsetForRenderedOffset(failed.map.renderedLength),
        )
    }

    @Test
    fun `failed inline math copies displayed source as ordinary text without an atom`() {
        val selection =
            buildMarkdownInlineSelection(markdownInlines("Before \$x+1\$ after"), chips = false, mathRenderFailed = {
                true
            })
        assertEquals(
            listOf("Before \$x+1\$ after", selection.copyText.length, true),
            listOf(selection.copyText, selection.map.renderedLength, selection.map.atoms.isEmpty()),
        )
        assertEquals(
            (0..selection.copyText.length).toList(),
            (0..selection.copyText.length).map(selection.map::copyOffsetForRenderedOffset),
        )
    }

    @Test
    fun `soft break copies as space hard break as newline and html emits nothing`() {
        val selection = buildMarkdownInlineSelection(
            listOf(
                MarkdownInlineNode.Text("a"),
                MarkdownInlineNode.SoftBreak,
                MarkdownInlineNode.Text("b"),
                MarkdownInlineNode.HardBreak,
                MarkdownInlineNode.Text("c"),
                MarkdownInlineNode.Html("<span>"),
                MarkdownInlineNode.Text("d"),
            ),
            chips = false,
        )
        assertEquals(
            listOf("a b\ncd", selection.copyText.length, true),
            listOf(selection.copyText, selection.map.renderedLength, selection.map.atoms.isEmpty()),
        )
    }
}
