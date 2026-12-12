package org.deveco.code.attention

import org.junit.Assert.assertEquals
import org.junit.Test

class AttentionRouterTest {

    @Test
    fun `a body click maps to open and no reply action exists`() {
        val parsed = AttentionActivation.parseAction("deveco-attention://open?sessionId=ses1")

        assertEquals(AttentionAction.Open, parsed?.second)
    }

    @Test
    fun `a legacy reply argument no longer produces an action`() {
        val parsed = AttentionActivation.parseAction("deveco-attention://open?sessionId=ses1&reply=1")

        assertEquals(AttentionAction.Open, parsed?.second)
    }

    @Test
    fun `round trips a permission button through the parser`() {
        val xml =
            buildWindowsToastXml(
                "t",
                "m",
                "permission",
                "deveco-attention://open?sessionId=ses1&requestId=permission-1",
                listOf(AttentionChoice("allow_once", "允许", false)),
            )
        val arguments =
            Regex("arguments=\"([^\"]*answer=allow_once[^\"]*)\"").find(xml)!!.groupValues[1]
        val parsed = AttentionActivation.parseAction(arguments.replace("&amp;", "&"))

        assertEquals("ses1", parsed?.first?.sessionId)
        assertEquals("permission-1", parsed?.first?.requestId)
        assertEquals(AttentionAction.Answer("allow_once"), parsed?.second)
    }

    @Test
    fun `view details button opens without answering`() {
        val xml =
            buildWindowsToastXml(
                "t",
                "m",
                "permission",
                "deveco-attention://open?sessionId=ses1&requestId=permission-1",
                listOf(AttentionChoice("details", "View details", false, AttentionAction.Open)),
            )
        val arguments = Regex("arguments=\"([^\"]*)\"").find(xml)!!.groupValues[1]
        val parsed = AttentionActivation.parseAction(arguments.replace("&amp;", "&"))

        assertEquals("permission-1", parsed?.first?.requestId)
        assertEquals(AttentionAction.Open, parsed?.second)
    }
}
