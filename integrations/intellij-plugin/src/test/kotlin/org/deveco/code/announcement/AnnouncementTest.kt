package org.deveco.code.announcement

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.StringReader
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.nio.file.Files
import java.util.concurrent.Executors
import javax.swing.text.html.HTML
import javax.swing.text.html.HTMLDocument
import javax.swing.text.html.HTMLEditorKit

class AnnouncementTest {
    private val first = Announcement("one", "新功能上线", "欢迎体验", 1763059200000)
    private fun cachedItem(item: Announcement) = CachedAnnouncement(
        item.publishTime,
        item.read,
        mapOf("en" to AnnouncementTranslation(item.title, item.content)),
    )
    private fun payload(item: Announcement) = JsonObject().apply {
        addProperty("announcementId", item.announcementId)
        addProperty("title", item.title)
        addProperty("content", item.content)
        addProperty("publishTime", item.publishTime)
    }.toString()
    private fun response(body: String) = AnnouncementResponse.parse("""{"code":200,"body":$body}""")

    @Test fun `concurrent language queries persist one announcementId without redundant fields`() {
        val directory = Files.createTempDirectory("announcement-languages")
        val store = AnnouncementStore(directory)
        assertTrue(store.load().items.isEmpty())
        store.save(AnnouncementResponse(listOf(first)), "zh")
        val english = first.copy(title = "English title", content = "English body")
        val pool = Executors.newFixedThreadPool(3)
        try {
            listOf(
                pool.submit { store.save(AnnouncementResponse(listOf(english)), "en") },
                pool.submit { store.save(AnnouncementResponse(listOf(first)), "zh") },
                pool.submit { store.markRead(first.announcementId) },
            ).forEach { it.get() }
            val saved = JsonParser.parseString(Files.readString(directory.resolve("announcements.json"))).asJsonObject
            assertEquals(setOf(first.announcementId), saved.keySet())
            assertEquals(
                setOf("publishTime", "read", "translations"),
                saved.getAsJsonObject(first.announcementId).keySet(),
            )
            val cached = store.load()
            assertEquals(listOf(english.copy(read = true)), cached.forLanguage("en").items)
            assertEquals(listOf(first.copy(read = true)), cached.forLanguage("zh").items)
            assertTrue(cached.forLanguage("fr").items.isEmpty())
            assertTrue(cached.forLanguage("en").unread.isEmpty())
            assertTrue(cached.forLanguage("zh").unread.isEmpty())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun `different announcement IDs with identical titles and timestamps remain separate`() {
        val second = first.copy(announcementId = "two")
        val repeated = first.copy(content = "Last response wins")
        val merged = response("[${payload(first)},${payload(second)},${payload(repeated)}]").merge(emptyMap(), "en")
        assertEquals(
            mapOf(first.announcementId to cachedItem(repeated), second.announcementId to cachedItem(second)),
            merged,
        )
        assertEquals(merged, response("[]").merge(merged, "en"))
    }

    @Test fun `announcementId is required without a title and time fallback`() {
        for (announcementId in listOf("null", "1", "true", "\"\"", "\"  \"")) {
            val obj = JsonParser.parseString(payload(first)).asJsonObject
            obj.add("announcementId", JsonParser.parseString(announcementId))
            assertThrows(Exception::class.java) { response("[$obj]") }
        }
        val missing = JsonParser.parseString(payload(first)).asJsonObject.apply {
            remove("announcementId")
        }
        assertThrows(Exception::class.java) { response("[${payload(first)},$missing]") }
    }

    @Test fun `cache retains the newest 100 complete announcement IDs regardless of language or read state`() {
        val directory = Files.createTempDirectory("announcement-limit")
        val store = AnnouncementStore(directory)
        val items = (0..99).map { first.copy(announcementId = "id-$it", publishTime = it.toLong(), read = it == 99) }
        store.save(AnnouncementResponse(items.reversed()), "en")
        store.save(AnnouncementResponse(items.map { it.copy(title = "中文标题") }), "zh")
        val newest = first.copy(announcementId = "newest", publishTime = 100)
        store.save(AnnouncementResponse(listOf(newest)), "en")
        val saved = store.load()
        assertEquals(100, saved.items.size)
        assertFalse(saved.items.containsKey("id-0"))
        assertTrue(saved.items.getValue("id-99").read)
        assertEquals(setOf("en", "zh"), saved.items.getValue("id-1").translations.keys)
        val json = JsonParser.parseString(Files.readString(directory.resolve("announcements.json"))).asJsonObject
        assertEquals(100, json.size())
        assertFalse(json.has("id-0"))
        assertEquals(saved, store.save(AnnouncementResponse(listOf(items.first())), "en"))
        assertEquals(saved, store.markRead("id-0"))
    }

    @Test fun `empty queries preserve cached announcements and unknown read announcement IDs create no records`() {
        val store = AnnouncementStore(Files.createTempDirectory("announcement-empty"))
        val second = first.copy(announcementId = "two", publishTime = first.publishTime + 1)
        store.save(AnnouncementResponse(listOf(first, second)), "en")
        store.save(response("[]"), "en")
        store.markRead(first.announcementId)
        val loaded = store.load()
        assertEquals(listOf(second, first.copy(read = true)), loaded.forLanguage("en").items)
        assertEquals(setOf(second.announcementId), loaded.forLanguage("en").unread.keys)
        assertEquals(loaded, store.markRead("missing"))
    }

    @Test fun `HTTP sends an unauthenticated GET with the installed client version`() {
        assertEquals(
            URI.create("https://cn.devecostudio.huawei.com/sse/codeGenie/announcement"),
            AnnouncementHttp.endpoint(),
        )
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var query = emptyList<String>()
        var method: String? = null
        var authorization: String? = null
        var language: String? = null
        server.createContext("/sse/codeGenie/announcement") { exchange ->
            query = exchange.requestURI.rawQuery.orEmpty().split('&').map { URLDecoder.decode(it, Charsets.UTF_8) }
            method = exchange.requestMethod
            authorization = exchange.requestHeaders.getFirst("Authorization")
            language = exchange.requestHeaders.getFirst("lang")
            val bytes = """{"code":200,"body":[${payload(first)}]}""".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val http = AnnouncementHttp(
            { URI.create("http://127.0.0.1:${server.address.port}/sse/codeGenie/announcement") },
            { "1.2.3+test" },
        )
        try {
            assertEquals(listOf(first), http.fetch("zh").items)
            assertEquals("zh", language)
            assertEquals("GET", method)
            assertEquals(listOf("clientName=deveco-code", "clientVersion=1.2.3+test"), query.sorted())
            assertNull(authorization)
        } finally {
            http.cancel()
            server.stop(0)
        }
    }

    @Test fun `failed HTTP and invalid responses are rejected before a cache write`() {
        val directory = Files.createTempDirectory("announcement-test")
        val store = AnnouncementStore(directory)
        store.save(AnnouncementResponse(listOf(first)), "en")
        store.markRead(first.announcementId)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var status = 200
        var response = "{"
        server.createContext("/") { exchange ->
            val bytes = response.toByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val http = AnnouncementHttp({ URI.create("http://127.0.0.1:${server.address.port}/") }, { "1.2.3" })
        try {
            listOf(200 to "{", 500 to "{}", 200 to """{"code":500,"body":[]}""", 200 to """{"code":200}""").forEach {
                status = it.first
                response = it.second
                assertThrows(Exception::class.java) { store.save(http.fetch("en"), "en") }
                assertEquals(
                    mapOf(first.announcementId to cachedItem(first.copy(read = true))),
                    store.load().items,
                )
                assertTrue(store.load().forLanguage("en").unread.isEmpty())
            }
        } finally {
            http.cancel()
            server.stop(0)
        }
    }

    @Test
    fun `balloon renders HTML that uses only wrapper tags`() {
        for (tag in listOf("div", "span", "font")) {
            val html = announcementBalloonHtml("""<$tag style="color:red">Update &amp; news</$tag>""")
            val editor = HTMLEditorKit()
            val document = editor.createDefaultDocument() as HTMLDocument
            editor.read(StringReader(html), document, 0)
            assertEquals(tag, "Update & news", document.getText(0, document.length).trim())
            assertFalse(tag, html.contains("style="))
        }
    }

    @Test
    fun `balloon keeps HTML table rows and cells distinct`() {
        val html = announcementBalloonHtml(
            """<table style="width:900px"><thead><tr><th>Title</th><th>Status</th></tr></thead>""" +
                "<tbody><tr><td>Release</td><td>Ready</td></tr></tbody></table>",
        )
        assertTrue(html.contains("<table>"))
        assertTrue(html.contains("<tr><th>Title</th><th>Status</th></tr>"))
        assertTrue(html.contains("<tr><td>Release</td><td>Ready</td></tr>"))
        assertFalse(html.contains("style="))
    }

    @Test
    fun `balloon markup keeps emphasis code lists and quotes`() {
        val html = first.copy(
            content = "<p><strong>公告</strong> <em>本地验证</em></p>" +
                "<ol><li><code>GUI</code></li><li>检查换行</li></ol><blockquote>引用</blockquote>",
        ).balloonHtml
        assertTrue(html.contains("<ol><li><code>GUI</code></li><li>检查换行</li></ol>"))
        assertTrue(html.contains("<blockquote>引用</blockquote>"))
        val editor = HTMLEditorKit()
        val document = editor.createDefaultDocument() as HTMLDocument
        editor.read(StringReader(html), document, 0)
        assertTrue(document.getIterator(HTML.Tag.STRONG).isValid)
        assertTrue(document.getIterator(HTML.Tag.EM).isValid)
        assertTrue(document.getIterator(HTML.Tag.CODE).isValid)
        assertFalse(document.getText(0, document.length).contains("<strong>"))
    }

    @Test
    fun `balloon markup keeps web links and strips other attributes scripts and remote resources`() {
        val html = first.copy(
            content = """<p style="font-size: 80pt"><b onclick="blocked">A &amp; B</b>""" +
                """<img src="https://example.invalid/image.png">""" +
                """<a href="https://example.invalid/?a=1&amp;b=2" onclick="blocked">链接文字</a>""" +
                """<a href="jav&#x61;script:alert(1)">脚本</a><a href="file:///tmp/a">文件</a>""" +
                """<a href="//example.invalid">相对地址</a><a href="https://user@example.invalid">凭据</a>""" +
                "<script>script body</script></p>",
        ).balloonHtml
        assertTrue(html.contains("<b>A &amp; B</b>"))
        assertTrue(html.contains("""<a href="https://example.invalid/?a=1&amp;b=2">链接文字</a>"""))
        assertTrue(html.contains("脚本文件相对地址凭据"))
        for (blocked in listOf("style=", "onclick=", "<img", "javascript:", "file:", "user@", "script body")) {
            assertFalse(blocked, html.contains(blocked))
        }
        val editor = HTMLEditorKit()
        val document = editor.createDefaultDocument() as HTMLDocument
        editor.read(StringReader(html), document, 0)
        val links = document.getIterator(HTML.Tag.A)
        assertEquals("https://example.invalid/?a=1&b=2", links.attributes.getAttribute(HTML.Attribute.HREF))
        links.next()
        assertFalse(links.isValid)
    }

    @Test
    fun `balloon converts Markdown formatting to native HTML`() {
        val html = first.copy(
            content = "## Markdown 标题\n\n**加粗** 和 *斜体*，以及 `<strong>`。\n\n" +
                "1. 第一项\n2. 第二项\n\n> [引用](http://example.invalid/doc)",
        ).balloonHtml
        assertTrue(html.contains("<h2>Markdown 标题</h2>"))
        assertTrue(html.contains("<strong>加粗</strong>"))
        assertTrue(html.contains("<em>斜体</em>"))
        assertTrue(html.contains("<code>&lt;strong&gt;</code>"))
        assertTrue(html.contains("<ol>"))
        assertTrue(html.contains("<li>第一项</li>"))
        assertTrue(html.contains("<blockquote>"))
        assertTrue(html.contains("""<a href="http://example.invalid/doc">引用</a>"""))
    }

    @Test
    fun `balloon plain text preserves line breaks and angle brackets`() {
        val html = first.copy(content = "第一行 < 10\r\n第二行 List<String>\r末行 & 正文").balloonHtml
        assertEquals("第一行 &lt; 10<br>第二行 List&lt;String&gt;<br>末行 &amp; 正文", html)
    }
}
