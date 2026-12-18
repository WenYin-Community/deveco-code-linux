package org.deveco.code.acp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class DevEcoHttpApiTranscriptTest {

    private val api = DevEcoHttpApi("http://127.0.0.1:9", null, null)

    private fun message(
        id: String,
        role: String,
        parts: String,
        error: String? = null,
        created: Long = 1,
        completed: Long? = null,
    ): String = buildString {
        append("""{"info":{"id":"$id","role":"$role","time":{"created":$created""")
        if (completed != null) append(""","completed":$completed""")
        append("}")
        if (error != null) append(""","error":$error""")
        append("},\"parts\":[$parts]}")
    }

    @Test
    fun `orders messages by creation time regardless of response order`() {
        val response = "[" +
            message("m2", "assistant", """{"id":"p2","type":"text","text":"second"}""", created = 2) + "," +
            message("m1", "user", """{"id":"p1","type":"text","text":"first"}""", created = 1) +
            "]"

        val result = api.parseTranscript(response)

        assertEquals(2, result.messageCount)
        assertFalse(result.truncated)
        assertEquals(
            listOf("first" to "user", "second" to "assistant"),
            result.entries.map { it.text to it.role },
        )
    }

    @Test
    fun `parses text, reasoning, and tool parts and skips the rest`() {
        val parts = listOf(
            """{"id":"p1","type":"step-start"}""",
            """{"id":"p2","type":"text","text":"answer"}""",
            """{"id":"p3","type":"text","text":"injected","ignored":true}""",
            """{"id":"p4","type":"reasoning","text":"thinking"}""",
            """{"id":"p5","type":"tool","tool":"grep","state":{"status":"completed","title":"grep x","input":{"pattern":"x"},"output":"hit"}}""",
            """{"id":"p6","type":"text","text":""}""",
        ).joinToString(",")
        val response = "[${message("m1", "assistant", parts)}]"

        val result = api.parseTranscript(response)

        assertEquals(
            listOf(
                DevEcoHttpApi.TranscriptKind.TEXT,
                DevEcoHttpApi.TranscriptKind.REASONING,
                DevEcoHttpApi.TranscriptKind.TOOL,
            ),
            result.entries.map { it.kind },
        )
        val tool = result.entries.last().tool
        assertEquals("grep", tool?.name)
        assertEquals("completed", tool?.status)
        assertEquals("grep x", tool?.title)
        assertEquals("hit", tool?.output)
        assertTrue(tool?.input?.contains("\"pattern\"") == true)
    }

    @Test
    fun `error tool state surfaces the error text as output`() {
        val parts = """{"id":"p1","type":"tool","tool":"bash","state":{"status":"error","input":{"command":"false"},"error":"exit 1"}}"""
        val result = api.parseTranscript("[${message("m1", "assistant", parts)}]")

        assertEquals("exit 1", result.entries.single().tool?.output)
    }

    @Test
    fun `preserves shell exit code from tool metadata`() {
        val parts = """{"id":"p1","type":"tool","tool":"bash","state":{"status":"completed","input":{"command":"true"},"output":"","metadata":{"exit":7}}}"""
        val result = api.parseTranscript("[${message("m1", "assistant", parts)}]")

        assertEquals(7, result.entries.single().tool?.exitCode)
    }

    @Test
    fun `message-level error appends an error entry`() {
        val response = "[${
            message(
                "m1",
                "assistant",
                """{"id":"p1","type":"text","text":"partial"}""",
                error = """{"name":"ProviderError","data":{"message":"quota exceeded"}}""",
            )
        }]"

        val result = api.parseTranscript(response)

        assertEquals(2, result.entries.size)
        assertEquals(DevEcoHttpApi.TranscriptKind.ERROR, result.entries.last().kind)
        assertEquals("quota exceeded", result.entries.last().text)
    }

    @Test
    fun `carries message stamps onto every entry`() {
        val response = "[${
            message(
                "m1",
                "assistant",
                """{"id":"p1","type":"text","text":"a"},{"id":"p2","type":"reasoning","text":"b"}""",
                created = 100,
                completed = 250,
            )
        }]"

        val result = api.parseTranscript(response)

        assertTrue(result.entries.isNotEmpty())
        assertTrue(result.entries.all { it.createdAt == 100L && it.completedAt == 250L })
    }

    @Test
    fun `error entry inherits the message end time`() {
        val response = "[${
            message(
                "m1",
                "assistant",
                """{"id":"p1","type":"text","text":"partial"}""",
                error = """{"name":"MessageAbortedError","data":{"message":"Aborted"}}""",
                created = 100,
                completed = 250,
            )
        }]"

        val result = api.parseTranscript(response)
        val error = result.entries.last()

        assertEquals(DevEcoHttpApi.TranscriptKind.ERROR, error.kind)
        assertEquals(250L, error.completedAt)
        assertEquals(100L, error.createdAt)
    }

    @Test
    fun `caps long tool fields`() {
        val long = "x".repeat(5000)
        val parts = """{"id":"p1","type":"tool","tool":"read","state":{"status":"completed","input":{},"output":"$long"}}"""
        val result = api.parseTranscript("[${message("m1", "assistant", parts)}]")

        val output = result.entries.single().tool?.output
        assertEquals(4001, output?.length)
        assertTrue(output?.endsWith("…") == true)
    }

    @Test
    fun `flags truncation at the message page cap`() {
        val small = (1..199).joinToString(",") { message("m$it", "user", """{"id":"p$it","type":"text","text":"t"}""") }
        assertFalse(api.parseTranscript("[$small]").truncated)

        val full = (1..200).joinToString(",") { message("m$it", "user", """{"id":"p$it","type":"text","text":"t"}""") }
        assertTrue(api.parseTranscript("[$full]").truncated)
    }

    @Test
    fun `tolerates malformed payloads`() {
        val result = api.parseTranscript("not json")

        assertTrue(result.entries.isEmpty())
        assertEquals(0, result.messageCount)
        assertFalse(result.truncated)
    }

    @Test
    fun `skips non-chat roles and part-only ids fall back to the message id`() {
        val response = "[" +
            message("m1", "synthetic", """{"id":"p1","type":"text","text":"ignored role"}""") + "," +
            message("m2", "user", """{"type":"text","text":"no part id"}""") +
            "]"

        val result = api.parseTranscript(response)

        assertEquals(2, result.messageCount)
        assertEquals(1, result.entries.size)
        assertEquals("m2", result.entries.single().id)
    }

    @Test
    fun `parses child sessions oldest-first with model ids`() {
        val response = "[" +
            """{"id":"ses_b","title":"b (@general subagent)","time":{"created":2},"model":{"id":"M2","providerID":"P2"}}""" + "," +
            """{"id":"ses_a","title":"a (@general subagent)","time":{"created":1},"model":{"modelID":"M1","providerID":"P1"}}""" +
            "]"

        val children = api.parseChildren(response)

        assertEquals(listOf("ses_a" to "M1", "ses_b" to "M2"), children.map { it.id to it.modelId })
        assertEquals(listOf("P1", "P2"), children.map { it.providerId })
        assertEquals("a (@general subagent)", children[0].title)
    }

    @Test
    fun `tolerates malformed child payloads`() {
        assertEquals(0, api.parseChildren("not json").size)
        assertEquals(0, api.parseChildren("[{\"title\":\"no id\"}]").size)
    }
}
