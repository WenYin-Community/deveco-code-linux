package org.deveco.code.session.ui.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownInlineRenderingTest {
    @Test
    fun `renders inline code without a click handler`() {
        val rendered = buildInlineCode(
            content = "gradlew buildPlugin",
            chips = true,
            onUrlClick = null,
            theme = MarkdownTheme.default(),
        )

        assertEquals("gradlew buildPlugin", rendered.text)
        assertTrue(rendered.getLinkAnnotations(0, rendered.length).isEmpty())
    }

    @Test
    fun `uses image alt text when the image cannot be rendered`() {
        val image = MarkdownInlineNode.Image(
            source = "https://example.com/img.png",
            title = null,
            alt = listOf(MarkdownInlineNode.Text("图片说明")),
        )
        val rendered = buildImageFallback(image, onUrlClick = null, theme = MarkdownTheme.default())

        assertEquals("图片说明", rendered.text)
        assertTrue(rendered.getLinkAnnotations(0, rendered.length).isEmpty())
    }
}
