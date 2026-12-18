package org.deveco.code.session.ui.markdown

import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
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
}
