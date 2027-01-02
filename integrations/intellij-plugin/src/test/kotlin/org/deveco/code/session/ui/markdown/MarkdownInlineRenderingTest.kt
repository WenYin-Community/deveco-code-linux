package org.deveco.code.session.ui.markdown

import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownInlineRenderingTest {
    @Test
    fun `file chips keep equal annotations and route each path to the latest callback`() {
        val paths = listOf("entry/hvigorfile.ts", "entry/src/main/ets/entryability/EntryAbility.ets")
        val nodes = listOf(
            MarkdownInlineNode.Text("Open  "),
            MarkdownInlineNode.Code(paths.first()),
            MarkdownInlineNode.Text("、"),
            MarkdownInlineNode.Code(paths.last()),
        )
        val opened = mutableListOf<String>()
        val callback = mutableStateOf<((String) -> Unit)?>({ error("Stale callback") })
        lateinit var rendered: AnnotatedString
        val scene = ImageComposeScene(width = 360, height = 100) {
            val inline = buildMarkdownInline(nodes, callback.value, chips = true)
            SideEffect { rendered = inline.text }
        }
        try {
            scene.render().close()
            val first = rendered
            assertEquals("Open  ${paths.first()}\u2009、\u2009 ${paths.last()}", first.text)
            val links = first.getLinkAnnotations(0, first.length).map { it.item as LinkAnnotation.Clickable }
            assertEquals(paths, links.map { it.tag })
            assertSame(links.first().linkInteractionListener, links.last().linkInteractionListener)

            callback.value = { opened.add(it) }
            Snapshot.sendApplyNotifications()
            scene.render().close()
            assertEquals(first, rendered)
            links.forEach { it.linkInteractionListener?.onClick(it) }
            assertEquals(paths, opened)

            callback.value = null
            Snapshot.sendApplyNotifications()
            scene.render().close()
            assertTrue(rendered.getLinkAnnotations(0, rendered.length).isEmpty())
        } finally {
            scene.close()
        }
    }

    @Test
    fun `local file links keep their markdown label while linking to the file target`() {
        val markdown = "[打开报告](file:///C:/docs/report.html)"
        val inlines = (MarkdownDocumentParser.parse(markdown).single() as MarkdownBlockNode.Paragraph).inlines
        lateinit var rendered: AnnotatedString
        val scene = ImageComposeScene(width = 320, height = 80) {
            val inline = buildMarkdownInline(inlines, onUrlClick = {}, chips = true)
            SideEffect { rendered = inline.text }
        }
        try {
            scene.render().close()
            assertEquals("打开报告", rendered.text.trim())
            val links = rendered.getLinkAnnotations(0, rendered.length).map { it.item as LinkAnnotation.Clickable }
            assertEquals(listOf("file:///C:/docs/report.html"), links.map { it.tag })
            assertEquals("打开报告", plainText(inlines, display = true))
        } finally {
            scene.close()
        }
    }

    @Test
    fun `display plain text for link labels keeps inline math source searchable`() {
        val inlines = (
            MarkdownDocumentParser.parse(
                "[\$x^2\$](file:///C:/docs/report.html)",
            ).single() as MarkdownBlockNode.Paragraph
            )
            .inlines
        assertEquals("x^2", plainText(inlines, display = true))
    }

    @Test
    fun `renders inline code without a click handler`() {
        val rendered = buildInlineCode(
            content = "gradlew buildPlugin",
            chips = true,
            fileListener = null,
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

    @Test
    fun `inline math renders one placeholder offset matching selection map and full visual-end copy`() {
        val markdown = "前半 \$E=mc^2\$ 中间 \$\\frac{1}{\$ 后半行、以及 HTML 文本。"
        val inlines = (MarkdownDocumentParser.parse(markdown).single() as MarkdownBlockNode.Paragraph).inlines
        val selection = buildMarkdownInlineSelection(inlines, chips = false)
        lateinit var rendered: MarkdownInlineText
        lateinit var layout: TextLayoutResult
        val scene = ImageComposeScene(width = 800, height = 80) {
            val inline = buildMarkdownInline(inlines, onUrlClick = null, chips = false)
            SideEffect { rendered = inline }
            BasicText(
                text = inline.text,
                style = TextStyle(fontSize = 12.sp),
                softWrap = false,
                inlineContent = inline.inlineContent,
                onTextLayout = { layout = it },
            )
        }
        try {
            scene.render().close()
            assertEquals(selection.map.renderedLength, rendered.text.length)
            assertEquals(selection.map.renderedLength, layout.layoutInput.text.length)
            assertEquals(2, rendered.inlineContent.size)
            assertEquals(2, rendered.text.count { it == '\uFFFC' })
            assertEquals(2, selection.map.atoms.size)
            assertEquals(layout.layoutInput.text.length, layout.getLineEnd(0))
            assertEquals(
                selection.copyText.length,
                selection.map.copyOffsetForRenderedOffset(layout.getLineEnd(0)),
            )
            assertTrue(selection.copyText.endsWith("以及 HTML 文本。"))
        } finally {
            scene.close()
        }
    }
}
