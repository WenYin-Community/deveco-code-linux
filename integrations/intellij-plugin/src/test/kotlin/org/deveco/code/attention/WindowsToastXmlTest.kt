package org.deveco.code.attention

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Document

class WindowsToastXmlTest {

    @Test
    fun `toast uses short duration`() {
        val xml = buildWindowsToastXml("t", "m", "done")
        assertTrue(xml.contains("duration=\"short\""))
    }

    @Test
    fun `question toast has no actions element`() {
        val xml = buildWindowsToastXml("t", "m", "question")
        assertFalse(xml.contains("<actions>"))
        assertTrue(xml.contains("ToastGeneric"))
    }

    @Test
    fun `permission buttons keep option ids and order`() {
        val xml =
            buildWindowsToastXml(
                "t",
                "m",
                "permission",
                "deveco-attention://open?sessionId=ses1",
                listOf(
                    AttentionChoice("allow_once", "允许", false),
                    AttentionChoice("reject_once", "拒绝", true),
                ),
            )
        assertTrue(xml.contains("answer=allow_once"))
        assertTrue(xml.contains("answer=reject_once"))
        assertTrue(xml.indexOf("answer=allow_once") < xml.indexOf("answer=reject_once"))
    }

    @Test
    fun `view details opens the session without answering`() {
        val xml =
            buildWindowsToastXml(
                "t",
                "m",
                "permission",
                "deveco-attention://open?sessionId=ses1",
                listOf(
                    AttentionChoice("details", "View details", false, AttentionAction.Open),
                ),
            )
        assertTrue(xml.contains("content=\"View details\""))
        assertTrue(xml.contains("arguments=\"deveco-attention://open?sessionId=ses1\""))
        assertFalse(xml.contains("answer="))
    }

    @Test
    fun `more than five choices keep a reject option`() {
        val choices =
            (1..6).map { AttentionChoice("a$it", "A$it", false) } +
                AttentionChoice("no", "拒绝", true)
        val xml = buildWindowsToastXml("t", "m", "permission", null, choices)
        assertEquals(5, Regex("activationType=\"foreground\"").findAll(xml).count())
        assertTrue(xml.contains("answer=no"))
    }

    @Test
    fun `duplicate option ids produce one button`() {
        val xml =
            buildWindowsToastXml(
                "t",
                "m",
                "permission",
                null,
                listOf(AttentionChoice("a", "A", false), AttentionChoice("a", "A again", false)),
            )
        assertEquals(1, Regex("answer=a\"").findAll(xml).count())
    }

    @Test
    fun `done and error toasts carry no input or send action`() {
        for (event in listOf("done", "error")) {
            val xml = buildWindowsToastXml("t", "m", event, "deveco-attention://open?sessionId=ses1")
            // Completion/error notifications are informational: no reply box, no
            // send button, no actions at all.
            assertFalse(xml.contains("<input"))
            assertFalse(xml.contains("hint-inputId"))
            assertFalse(xml.contains("reply=1"))
            assertFalse(xml.contains("<actions>"))
        }
    }

    @Test
    fun `xml parses and keeps the documented schema order`() {
        val xml =
            buildWindowsToastXml(
                "A&B",
                "<x>",
                "permission",
                "deveco-attention://open?a=1&b=2",
                listOf(AttentionChoice("a&b", "A&B", false)),
            )

        val toast = parseToast(xml)
        assertEquals("toast", toast.documentElement.nodeName)
        // Whitespace-free builder: visual, then audio, then actions.
        assertEquals("visual", toast.documentElement.childNodes.item(0).nodeName)
        assertEquals("audio", toast.documentElement.childNodes.item(1).nodeName)
        assertEquals("actions", toast.documentElement.childNodes.item(2).nodeName)
        // DOM decodes entities, so this fails if a value was double-escaped.
        assertEquals("A&B", toast.getElementsByTagName("text").item(0).textContent)
        assertEquals("<x>", toast.getElementsByTagName("text").item(1).textContent)
        val action = toast.getElementsByTagName("action").item(0)
        assertEquals("A&B", action.attributes.getNamedItem("content").nodeValue)
        assertEquals(
            "deveco-attention://open?a=1&b=2&answer=a%26b",
            action.attributes.getNamedItem("arguments").nodeValue,
        )
    }

    @Test
    fun `escapes xml in title body and labels`() {
        val xml =
            buildWindowsToastXml(
                "A&B",
                "<x>",
                "permission",
                "u",
                listOf(AttentionChoice("a&b", "允<许>", false)),
            )
        assertTrue(xml.contains("A&amp;B"))
        assertTrue(xml.contains("&lt;x&gt;"))
        assertTrue(xml.contains("允&lt;许&gt;"))
        assertTrue(xml.contains("answer=a%26b"))
    }

    @Test
    fun `omits a blank title`() {
        val xml = buildWindowsToastXml(null, "only body", "done")
        assertFalse(xml.contains("<text></text>"))
        assertTrue(xml.contains("<text>only body</text>"))
    }

    @Test
    fun `audio precedes actions as the toast schema requires`() {
        val xml =
            buildWindowsToastXml(
                "t",
                "m",
                "permission",
                "deveco-attention://open?sessionId=ses1",
                listOf(AttentionChoice("allow_once", "允许", false)),
            )
        // element-toast: visual, audio?, commands?, actions?, header?
        assertTrue(xml.indexOf("<audio ") < xml.indexOf("<actions>"))
    }

    @Test
    fun `strips control characters`() {
        val xml = buildWindowsToastXml("a\u0001b", "c\u0000d", "done")
        assertFalse(xml.contains('\u0001'))
        assertFalse(xml.contains('\u0000'))
        assertTrue(xml.contains("ab"))
        assertTrue(xml.contains("cd"))
    }

    @Test
    fun `secondary line becomes its own plain text block`() {
        val xml =
            buildWindowsToastXml(
                "session",
                "Permission required: bash",
                "permission",
                "deveco-attention://open?sessionId=ses1",
                secondary = "rm -rf build",
            )
        val toast = parseToast(xml)
        val texts = toast.getElementsByTagName("text")
        // Title, headline, secondary block.
        assertEquals(3, texts.length)
        // The rule title keeps the default body style: no style attribute.
        assertNull(texts.item(1).attributes.getNamedItem("hint-style"))
        assertEquals("Permission required: bash", texts.item(1).textContent)
        // Windows ignores hint-style/hint-align on top-level text, so the host
        // must not emit attributes that would never render.
        val secondary = texts.item(2)
        assertNull(secondary.attributes.getNamedItem("hint-style"))
        assertNull(secondary.attributes.getNamedItem("hint-wrap"))
        assertNull(secondary.attributes.getNamedItem("hint-align"))
        assertEquals("rm -rf build", secondary.textContent)
    }

    @Test
    fun `omits the secondary block when it is blank`() {
        val xml = buildWindowsToastXml("t", "m", "done", secondary = "   ")
        assertFalse(xml.contains("hint-style"))
        assertEquals(2, parseToast(xml).getElementsByTagName("text").length)
    }

    @Test
    fun `splits a multi-line body into headline and secondary block`() {
        val (body, secondary) =
            splitToastBody("Permission required: bash\nrm -rf build\nAlways allow covers /work/*")
        assertEquals("Permission required: bash", body)
        assertEquals("rm -rf build\nAlways allow covers /work/*", secondary)
    }

    @Test
    fun `single-line body has no secondary block`() {
        val (body, secondary) = splitToastBody("Task completed")
        assertEquals("Task completed", body)
        assertNull(secondary)
    }

    @Test
    fun `blank lines are dropped when splitting`() {
        val (body, secondary) = splitToastBody("head\n\n  \ntail")
        assertEquals("head", body)
        assertEquals("tail", secondary)
    }

    private fun parseToast(xml: String): Document = javax.xml.parsers.DocumentBuilderFactory.newInstance()
        .apply { isNamespaceAware = false }
        .newDocumentBuilder()
        .parse(xml.byteInputStream(Charsets.UTF_8))
}
