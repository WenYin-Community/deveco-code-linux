package org.deveco.code.notification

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

class NotificationTest {
    private val first = Notification("one", "新功能上线", "欢迎体验", 1763059200000)
    private fun cachedItem(item: Notification) = CachedNotification(
        item.publishTime,
        item.read,
        mapOf("en" to NotificationTranslation(item.title, item.content)),
    )
    private fun payload(item: Notification) = JsonObject().apply {
        addProperty("notificationId", item.notificationId)
        addProperty("title", item.title)
        addProperty("content", item.content)
        addProperty("publishTime", item.publishTime)
    }.toString()
    private fun response(body: String) = NotificationResponse.parse("""{"code":200,"body":$body}""")

    @Test fun `concurrent language queries persist one notificationId without redundant fields`() {
        val directory = Files.createTempDirectory("notification-languages")
        val store = NotificationStore(directory)
        assertTrue(store.load().items.isEmpty())
        store.save(NotificationResponse(listOf(first)), "zh")
        val english = first.copy(title = "English title", content = "English body")
        val pool = Executors.newFixedThreadPool(3)
        try {
            listOf(
                pool.submit { store.save(NotificationResponse(listOf(english)), "en") },
                pool.submit { store.save(NotificationResponse(listOf(first)), "zh") },
                pool.submit { store.markRead(first.notificationId) },
            ).forEach { it.get() }
            val saved = JsonParser.parseString(Files.readString(directory.resolve("notifications.json"))).asJsonObject
            assertEquals(setOf(first.notificationId), saved.keySet())
            assertEquals(
                setOf("publishTime", "read", "translations"),
                saved.getAsJsonObject(first.notificationId).keySet(),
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

    @Test fun `different notification IDs with identical titles and timestamps remain separate`() {
        val second = first.copy(notificationId = "two")
        val repeated = first.copy(content = "Last response wins")
        val merged = response("[${payload(first)},${payload(second)},${payload(repeated)}]").merge(emptyMap(), "en")
        assertEquals(
            mapOf(first.notificationId to cachedItem(repeated), second.notificationId to cachedItem(second)),
            merged,
        )
        assertEquals(merged, response("[]").merge(merged, "en"))
    }

    @Test fun `notificationId is required without a title and time fallback`() {
        for (notificationId in listOf("null", "1", "true", "\"\"", "\"  \"")) {
            val obj = JsonParser.parseString(payload(first)).asJsonObject
            obj.add("notificationId", JsonParser.parseString(notificationId))
            assertThrows(Exception::class.java) { response("[$obj]") }
        }
        val missing = JsonParser.parseString(payload(first)).asJsonObject.apply {
            remove("notificationId")
        }
        assertThrows(Exception::class.java) { response("[${payload(first)},$missing]") }
    }

    @Test fun `cache retains the newest 100 complete notification IDs regardless of language or read state`() {
        val directory = Files.createTempDirectory("notification-limit")
        val store = NotificationStore(directory)
        val items = (0..99).map { first.copy(notificationId = "id-$it", publishTime = it.toLong(), read = it == 99) }
        store.save(NotificationResponse(items.reversed()), "en")
        store.save(NotificationResponse(items.map { it.copy(title = "中文标题") }), "zh")
        val newest = first.copy(notificationId = "newest", publishTime = 100)
        store.save(NotificationResponse(listOf(newest)), "en")
        val saved = store.load()
        assertEquals(100, saved.items.size)
        assertFalse(saved.items.containsKey("id-0"))
        assertTrue(saved.items.getValue("id-99").read)
        assertEquals(setOf("en", "zh"), saved.items.getValue("id-1").translations.keys)
        val json = JsonParser.parseString(Files.readString(directory.resolve("notifications.json"))).asJsonObject
        assertEquals(100, json.size())
        assertFalse(json.has("id-0"))
        assertEquals(saved, store.save(NotificationResponse(listOf(items.first())), "en"))
        assertEquals(saved, store.markRead("id-0"))
    }

    @Test fun `empty queries preserve cached notifications and unknown read notification IDs create no records`() {
        val store = NotificationStore(Files.createTempDirectory("notification-empty"))
        val second = first.copy(notificationId = "two", publishTime = first.publishTime + 1)
        store.save(NotificationResponse(listOf(first, second)), "en")
        store.save(response("[]"), "en")
        store.markRead(first.notificationId)
        val loaded = store.load()
        assertEquals(listOf(second, first.copy(read = true)), loaded.forLanguage("en").items)
        assertEquals(setOf(second.notificationId), loaded.forLanguage("en").unread.keys)
        assertEquals(loaded, store.markRead("missing"))
    }

    @Test fun `HTTP sends an unauthenticated GET with the installed client version`() {
        assertEquals(
            URI.create("https://cn.devecostudio.huawei.com/sse/codeGenie/notification"),
            NotificationHttp.endpoint(),
        )
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var query = emptyList<String>()
        var method: String? = null
        var authorization: String? = null
        var language: String? = null
        server.createContext("/sse/codeGenie/notification") { exchange ->
            query = exchange.requestURI.rawQuery.orEmpty().split('&').map { URLDecoder.decode(it, Charsets.UTF_8) }
            method = exchange.requestMethod
            authorization = exchange.requestHeaders.getFirst("Authorization")
            language = exchange.requestHeaders.getFirst("lang")
            val bytes = """{"code":200,"body":[${payload(first)}]}""".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val http = NotificationHttp(
            { URI.create("http://127.0.0.1:${server.address.port}/sse/codeGenie/notification") },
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
        val directory = Files.createTempDirectory("notification-test")
        val store = NotificationStore(directory)
        store.save(NotificationResponse(listOf(first)), "en")
        store.markRead(first.notificationId)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var status = 200
        var response = "{"
        server.createContext("/") { exchange ->
            val bytes = response.toByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val http = NotificationHttp({ URI.create("http://127.0.0.1:${server.address.port}/") }, { "1.2.3" })
        try {
            listOf(200 to "{", 500 to "{}", 200 to """{"code":500,"body":[]}""", 200 to """{"code":200}""").forEach {
                status = it.first
                response = it.second
                assertThrows(Exception::class.java) { store.save(http.fetch("en"), "en") }
                assertEquals(
                    mapOf(first.notificationId to cachedItem(first.copy(read = true))),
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
            val html = notificationBalloonHtml("""<$tag style="color:red">Update &amp; news</$tag>""")
            val editor = HTMLEditorKit()
            val document = editor.createDefaultDocument() as HTMLDocument
            editor.read(StringReader(html), document, 0)
            assertEquals(tag, "Update & news", document.getText(0, document.length).trim())
            assertFalse(tag, html.contains("style="))
        }
    }

    @Test
    fun `balloon keeps HTML table rows and cells distinct`() {
        val html = notificationBalloonHtml(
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
            content = "<p><strong>通知</strong> <em>本地验证</em></p>" +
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
