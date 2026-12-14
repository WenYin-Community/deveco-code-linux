package org.deveco.code.session.ui.markdown

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownMathTest {
    @Test
    fun `parses inline and block math`() {
        val blocks = MarkdownDocumentParser.parse(
            """
            行内公式 ${'$'}E = mc^2${'$'}，块级公式：

            ${'$'}${'$'} \sum_{i=1}^{n} i = \frac{n(n+1)}{2} ${'$'}${'$'}
            """.trimIndent(),
        )

        val paragraph = blocks[0] as MarkdownBlockNode.Paragraph
        assertEquals("E = mc^2", (paragraph.inlines[1] as MarkdownInlineNode.Math).content)
        assertEquals(
            "\u005Csum_{i=1}^{n} i = \u005Cfrac{n(n+1)}{2}",
            (blocks[1] as MarkdownBlockNode.MathBlock).content.trim(),
        )
    }

    @Test
    fun `does not parse currency or escaped dollars as math`() {
        val blocks = MarkdownDocumentParser.parse("Costs ${'$'}5 and ${'$'}10. Escaped \\${'$'}x\\${'$'}.\n")
        val inlines = (blocks.single() as MarkdownBlockNode.Paragraph).inlines

        assertTrue(inlines.none { it is MarkdownInlineNode.Math })
    }

    @Test
    fun `renders latex to a bitmap`() {
        val image = renderMarkdownMath(
            latex = "\u005Csum_{i=1}^{n} i = \u005Cfrac{n(n+1)}{2}",
            display = true,
            sizePx = 20f,
            color = Color.White,
        )

        assertNotNull(image)
        assertTrue(image!!.widthPx > 0)
        assertTrue(image.heightPx > 0)
    }
}
