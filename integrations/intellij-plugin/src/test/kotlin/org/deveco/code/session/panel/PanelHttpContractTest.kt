package org.deveco.code.session.panel

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.deveco.code.acp.DevEcoHttpApi
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

/** Core panel wire contract: diff scope precedence and side-chat fork boundary. */
internal class PanelHttpContractTest {
    private lateinit var server: HttpServer
    private lateinit var api: DevEcoHttpApi
    private val queries = CopyOnWriteArrayList<String>()
    private val requests = CopyOnWriteArrayList<String>()
    private val bodies = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            queries.add(exchange.requestURI.rawQuery.orEmpty())
            requests.add("${exchange.requestMethod} ${exchange.requestURI.rawPath}")
            bodies.add(exchange.requestBody.bufferedReader().readText())
            val query = exchange.requestURI.rawQuery.orEmpty()
            if (exchange.requestURI.path.endsWith("/vcs/diff/summary") &&
                query.contains("mode=legacy") &&
                query.contains("counts=")
            ) {
                val bytes = """{"name":"VcsDiffQueryError"}""".toByteArray()
                exchange.sendResponseHeaders(400, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
                return@createContext
            }
            val body = if (exchange.requestURI.path.endsWith("/fork")) {
                """{"id":"ses_forked","metadata":{"sideChat":{"inheritedMessages":2}}}"""
            } else if (exchange.requestURI.path.endsWith("/ses_forked")) {
                """{"id":"ses_forked","metadata":{"sideChat":{"inheritedMessages":2}}}"""
            } else if (exchange.requestURI.path.endsWith("/vcs/bases")) {
                """[{"name":"develop","ref":"refs/heads/develop","kind":"local","isDefault":true}]"""
            } else if (exchange.requestURI.path.endsWith("/vcs/diff/summary")) {
                when {
                    query.contains("counts=deferred") ->
                        """{"base":{"state":"ok","name":"develop"},"counts":"deferred","files":[{"file":"a b.kt","additions":-1,"deletions":-1,"status":"modified"}]}"""

                    query.contains("counts=only") ->
                        """{"base":{"state":"ok","name":"develop"},"counts":"complete","files":[{"file":"a b.kt","additions":2,"deletions":1}]}"""

                    else ->
                        """{"base":{"state":"ok","name":"develop"},"files":[{"file":"a b.kt","additions":2,"deletions":1,"status":"modified"}]}"""
                }
            } else if (query.contains("file=empty.txt")) {
                """[{"file":"empty.txt","additions":0,"deletions":0,"status":"added","noTextDiff":true}]"""
            } else if (query.contains("file=")) {
                """[{"file":"a b.kt","additions":2,"deletions":1,"status":"modified","patch":"@@ -1 +1,2 @@\n-old\n+new\n"}]"""
            } else {
                """[{"file":"a.kt","additions":2,"deletions":1,"status":"added","patch":"@@ -1 +1,2 @@\n-old\n+new\n+extra\n"}]"""
            }
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        api = DevEcoHttpApi("http://127.0.0.1:${server.address.port}/", "user", "pass")
    }

    @After
    fun tearDown() {
        server.stop(0)
    }

    @Test
    fun `session scope adds the query and the legacy call does not`() {
        api.sessionDiff("s-1", "/dir", sessionScope = true)
        assertTrue(queries.last().contains("scope=session"))

        api.sessionDiff("s-1", "/dir")
        assertFalse(queries.last().contains("scope="))
        assertFalse(queries.last().contains("messageID="))

        api.sessionDiff("s-1", "/dir", messageId = "m-1", sessionScope = true)
        assertTrue(queries.last().contains("messageID=m-1"))
        assertFalse(queries.last().contains("scope=session"))
    }

    @Test
    fun `side chat forks the source session and reloads its boundary`() {
        assertEquals("ses_forked", api.forkSession("ses source", "/dir").id)
        assertEquals(2, api.forkSession("ses source", "/dir").inheritedMessages)
        assertEquals(2, api.sideChatInheritedMessages("ses_forked", "/dir"))

        assertEquals("POST /session/ses%20source/fork", requests.first())
        assertEquals("directory=%2Fdir", queries.first())
        assertTrue(bodies.first().contains("\"sideChat\":true"))
        assertEquals("GET /session/ses_forked", requests.last())
    }

    @Test
    fun `steer uses the legacy session route and carries the active turn options`() {
        api.steerSession(
            sessionId = "ses 1",
            directory = "/work dir",
            messageId = "msg_steer_1",
            parts = buildJsonArray {
                add(
                    buildJsonObject {
                        put("type", "text")
                        put("text", "continue")
                    },
                )
            },
            agent = "build",
            providerId = "provider",
            modelId = "model",
            variant = "high",
        )

        assertEquals("POST /session/ses%201/steer", requests.last())
        assertEquals("directory=%2Fwork+dir", queries.last())
        val body = bodies.last()
        assertTrue(body.contains("\"messageID\":\"msg_steer_1\""))
        assertTrue(body.contains("\"agent\":\"build\""))
        assertTrue(body.contains("\"providerID\":\"provider\""))
        assertTrue(body.contains("\"modelID\":\"model\""))
        assertTrue(body.contains("\"variant\":\"high\""))
        assertTrue(body.contains("\"text\":\"continue\""))
    }

    @Test
    fun `vcs summary asks for counts only and parses the base`() {
        val summary = api.vcsDiffSummary("/dir", "branch", "refs/heads/develop")

        assertEquals("GET /vcs/diff/summary", requests.last())
        assertTrue(queries.last().contains("base=refs%2Fheads%2Fdevelop"))
        assertEquals("ok", summary?.base?.state)
        assertEquals("develop", summary?.base?.name)
        assertEquals(2, summary?.files?.first()?.additions)
        assertEquals(null, summary?.files?.first()?.beforeText)
        assertEquals(null, summary?.counts)
    }

    @Test
    fun `vcs summary exposes explicit split markers and falls back only for unsupported requests`() {
        val metadata = api.vcsDiffSummary("/dir", "branch", counts = "deferred")
        assertEquals("deferred", metadata?.counts)
        assertEquals(-1, metadata?.files?.single()?.additions)

        val counts = api.vcsDiffSummary("/dir", "branch", counts = "only")
        assertEquals("complete", counts?.counts)
        assertEquals(2, counts?.files?.single()?.additions)

        val legacy = api.vcsDiffSummary("/dir", "legacy", counts = "deferred")
        assertEquals(null, legacy?.counts)
        assertEquals(2, legacy?.files?.single()?.additions)
        assertFalse(queries.last().contains("counts="))
    }

    @Test
    fun `vcs file detail sends the selected path as a query parameter`() {
        val detail = api.vcsFileDiff("/dir", "branch", "a b.kt", "refs/heads/develop")

        assertTrue(queries.last().contains("file=a+b.kt"))
        assertTrue(queries.last().contains("base=refs%2Fheads%2Fdevelop"))
        assertEquals(1, detail?.size)
        assertTrue(detail?.first()?.afterText?.contains("new") == true)
    }

    @Test
    fun `vcs file detail carries the no-text-diff terminal flag`() {
        val detail = api.vcsFileDiff("/dir", "git", "empty.txt")

        assertEquals(true, detail?.single()?.noTextDiff)
    }

    @Test
    fun `vcs base options include local and remote refs`() {
        val options = api.vcsBaseOptions("/dir")

        assertEquals("GET /vcs/bases", requests.last())
        assertEquals("refs/heads/develop", options?.single()?.ref)
        assertEquals(true, options?.single()?.isDefault)
    }
}
