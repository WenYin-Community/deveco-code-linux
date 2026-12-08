package org.deveco.code.session.ui

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

internal class SubagentModelMetaTest {

    private fun metaOf(raw: String) = subagentModelMetaOf(Json.parseToJsonElement(raw))

    @Test
    fun `parses provider and model id from real completed task state metadata`() {
        // Exact state JSON shape observed in the runtime session DB.
        val state = """
            {"status":"completed","input":{},"output":"x","title":"t",
             "metadata":{"parentSessionId":"ses_p","sessionId":"ses_c",
                         "model":{"modelID":"GLM-5.3","providerID":"deveco"},"truncated":false},
             "time":{"start":1,"end":2}}
        """.trimIndent()

        assertEquals("deveco" to "GLM-5.3", metaOf(state))
    }

    @Test
    fun `tolerates modelId key variant and missing metadata`() {
        assertEquals(
            "p" to "m",
            metaOf("""{"metadata":{"model":{"modelId":"m","providerID":"p"}}}"""),
        )
        assertNull(metaOf("""{"metadata":{}}"""))
        assertNull(metaOf("""{"status":"error","input":{},"error":"boom"}"""))
    }
}
