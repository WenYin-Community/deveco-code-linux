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
            if (exchange.requestURI.path.endsWith("/vcs/diff/summary") &&
                query.contains("sourceOid=") != query.contains("targetOid=")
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
            } else if (exchange.requestURI.path.endsWith("/vcs/commits")) {
                """{"headOid":"${"a".repeat(
                    40,
                )}","commits":[{"oid":"${"a".repeat(
                    40,
                )}","shortOid":"aaaaaaa","subject":"fix","author":"dev","authoredAt":1,"parentCount":1,"isHead":true}],"nextCursor":"${"a".repeat(
                    40,
                )}:30"}"""
            } else if (exchange.requestURI.path.endsWith("/vcs/branches")) {
                """{"currentRef":"refs/heads/feature","headOid":"${"a".repeat(
                    40,
                )}","branches":[{"name":"feature","ref":"refs/heads/feature","oid":"${"a".repeat(
                    40,
                )}","kind":"local","isCurrent":true}],"truncated":false}"""
            } else if (exchange.requestURI.path.endsWith("/vcs/diff/summary")) {
                when {
                    query.contains("commitOid=") ->
                        """{"base":{"state":"ok"},"resolution":{"kind":"committed","commitOid":"${"a".repeat(
                            40,
                        )}","parentCount":1,"subject":"fix"},"files":[{"file":"a b.kt","additions":2,"deletions":1}]}"""

                    query.contains("counts=deferred") ->
                        """{"base":{"state":"ok","name":"develop"},"counts":"deferred","files":[{"file":"a b.kt","additions":-1,"deletions":-1,"status":"modified"}]}"""

                    query.contains("counts=only") ->
                        """{"base":{"state":"ok","name":"develop"},"counts":"complete","files":[{"file":"a b.kt","additions":2,"deletions":1}]}"""

                    query.contains("mode=unstaged") ->
                        """{"base":{"state":"ok"},"files":[{"file":"a b.kt","additions":2,"deletions":1,"status":"modified"},{"file":"z.kt","additions":1,"deletions":0,"status":"added"}]}"""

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
    fun `session diff uses only an explicit message query`() {
        api.sessionDiff("s-1", "/dir")
        assertEquals("directory=%2Fdir", queries.last())

        api.sessionDiff("s-1", "/dir", messageId = "m-1")
        assertEquals("directory=%2Fdir&messageID=m-1", queries.last())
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
    fun `vcs summary sends explicit OIDs and parses the response`() {
        val source = "b".repeat(40)
        val target = "c".repeat(40)
        val summary =
            api.vcsDiffSummary("/dir", "branch", commitOid = null, sourceOid = source, targetOid = target)

        assertEquals("GET /vcs/diff/summary", requests.last())
        assertTrue(queries.last().contains("sourceOid=$source"))
        assertTrue(queries.last().contains("targetOid=$target"))
        assertFalse(queries.last().contains("base="))
        assertEquals("ok", summary?.base?.state)
        assertEquals("develop", summary?.base?.name)
        assertEquals(2, summary?.files?.first()?.additions)
        assertEquals(null, summary?.files?.first()?.beforeText)
        assertEquals(null, summary?.counts)
    }

    @Test
    fun `vcs summary exposes split markers and does not retry failed requests`() {
        val metadata =
            api.vcsDiffSummary(
                "/dir",
                "branch",
                counts = "deferred",
                sourceOid = "b".repeat(40),
                targetOid = "c".repeat(40),
            )
        assertEquals("deferred", metadata?.counts)
        assertEquals(-1, metadata?.files?.single()?.additions)

        val counts =
            api.vcsDiffSummary(
                "/dir",
                "branch",
                counts = "only",
                sourceOid = "b".repeat(40),
                targetOid = "c".repeat(40),
            )
        assertEquals("complete", counts?.counts)
        assertEquals(2, counts?.files?.single()?.additions)

        val requestsBeforeFailure = requests.size
        val failed = api.vcsDiffSummary("/dir", "legacy", counts = "deferred")
        assertEquals(null, failed)
        assertEquals(requestsBeforeFailure + 1, requests.size)
        assertTrue(queries.last().contains("counts=deferred"))
    }

    @Test
    fun `vcs file detail sends the selected path as a query parameter`() {
        val source = "b".repeat(40)
        val target = "c".repeat(40)
        val detail = api.vcsFileDiff("/dir", "branch", "a b.kt", sourceOid = source, targetOid = target)

        assertTrue(queries.last().contains("file=a+b.kt"))
        assertTrue(queries.last().contains("sourceOid=$source"))
        assertTrue(queries.last().contains("targetOid=$target"))
        assertFalse(queries.last().contains("base="))
        assertEquals(1, detail?.size)
        assertTrue(detail?.first()?.afterText?.contains("new") == true)
    }

    @Test
    fun `vcs file detail carries the no-text-diff terminal flag`() {
        val detail = api.vcsFileDiff("/dir", "git", "empty.txt")

        assertEquals(true, detail?.single()?.noTextDiff)
    }

    @Test
    fun `vcs picker routes round-trip pagination and branch metadata`() {
        val page = api.vcsCommits("/dir", 30, "a".repeat(40) + ":30")
        assertEquals("GET /vcs/commits", requests.last())
        assertTrue(queries.last().contains("limit=30"))
        assertTrue(queries.last().contains("cursor=${"a".repeat(40)}%3A30"))
        assertEquals("a".repeat(40), page?.headOid)
        assertEquals("aaaaaaa", page?.commits?.single()?.shortOid)
        assertEquals("${"a".repeat(40)}:30", page?.nextCursor)

        val branches = api.vcsBranches("/dir")
        assertEquals("GET /vcs/branches", requests.last())
        assertEquals("refs/heads/feature", branches?.currentRef)
        assertEquals("feature", branches?.branches?.single()?.name)
        assertEquals(true, branches?.branches?.single()?.isCurrent)
    }

    @Test
    fun `explicit selections are sent intact and a partial pair is not retried without selection`() {
        val source = "b".repeat(40)
        val partial = api.vcsDiffSummary("/dir", "branch", counts = "deferred", sourceOid = source)

        assertEquals(null, partial)
        assertTrue(queries.last().contains("sourceOid=$source"))
        assertFalse(queries.last().contains("targetOid="))
        val requestsAfterPartial = requests.size

        val commit = api.vcsDiffSummary("/dir", "committed", commitOid = "a".repeat(40))
        assertEquals(requestsAfterPartial + 1, requests.size)
        assertTrue(queries.last().contains("commitOid=${"a".repeat(40)}"))
        assertEquals("fix", commit?.resolution?.subject)
    }

    @Test
    fun `vcs summary keeps the complete returned file list`() {
        val summary = api.vcsDiffSummary("/dir", "unstaged")

        assertEquals(listOf("a b.kt", "z.kt"), summary?.files?.map { it.path })
    }
}
