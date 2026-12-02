package org.deveco.code.attention

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AttentionActivationTest {

    @Test
    fun `round trips a target with a windows project path`() {
        val target =
            AttentionTarget(
                sessionId = "ses_abc123",
                projectPath = "C:\\Users\\me\\My Project",
                title = "Fix build & test",
                requestId = "perm_1",
            )
        val parsed = AttentionActivation.parse(AttentionActivation.uri(target))
        assertEquals(target, parsed)
    }

    @Test
    fun `keeps the scheme and host stable`() {
        val uri = AttentionActivation.uri(AttentionTarget("ses_1"))
        assertTrue(uri.startsWith("deveco-attention://open?"))
    }

    @Test
    fun `rejects the wrong scheme or host`() {
        assertNull(AttentionActivation.parse("deveco-attention://other?sessionId=ses_1"))
        assertNull(AttentionActivation.parse("other://open?sessionId=ses_1"))
    }

    @Test
    fun `rejects a missing or malformed session id`() {
        assertNull(AttentionActivation.parse("deveco-attention://open?projectPath=C%3A%5Cwork"))
        assertNull(AttentionActivation.parse("deveco-attention://open?sessionId=not-a-session"))
    }

    @Test
    fun `rejects control characters in optional fields`() {
        val uri = AttentionActivation.uri(AttentionTarget("ses_1", title = "line\nbreak"))
        assertNull(AttentionActivation.parse(uri))
    }

    @Test
    fun `parses an open activation`() {
        val parsed = AttentionActivation.parseAction("deveco-attention://open?sessionId=ses_1")
        assertEquals(AttentionAction.Open, parsed?.second)
    }

    @Test
    fun `parses an answer activation`() {
        val parsed = AttentionActivation.parseAction("deveco-attention://open?sessionId=ses_1&answer=allow_once")
        assertEquals(AttentionAction.Answer("allow_once"), parsed?.second)
    }

    @Test
    fun `ignores a legacy reply activation`() {
        val parsed = AttentionActivation.parseAction("deveco-attention://open?sessionId=ses_1&reply=1")
        assertEquals(AttentionAction.Open, parsed?.second)
    }

    @Test
    fun `rejects an oversized or invalid option id`() {
        assertNull(
            AttentionActivation.parseAction(
                "deveco-attention://open?sessionId=ses_1&answer=" + "a".repeat(200),
            ),
        )
        assertNull(AttentionActivation.parseAction("deveco-attention://open?sessionId=ses_1&answer=a%20b"))
    }
}
