package org.deveco.code.acp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** parseLastAssistantError: the plugin's read-back of a turn's terminal error. */
class LastAssistantErrorParserTest {
    @Test
    fun `extracts error message from newest assistant message`() {
        val body = """
            [{"info":{"id":"msg_2","role":"assistant",
                      "error":{"name":"APIError","data":{"message":"积分已耗尽，请充值后继续使用 (insufficient_credit)"}}},
              "parts":[]}]
        """.trimIndent()
        assertEquals(
            DevEcoHttpApi.Companion.ParsedAssistantError("积分已耗尽，请充值后继续使用 (insufficient_credit)", null),
            DevEcoHttpApi.parseLastAssistantError(body),
        )
    }

    @Test
    fun `extracts the real cloud error type and message`() {
        val body = """
            [{"info":{"id":"msg_2","role":"assistant",
                      "error":{"name":"APIError","data":{"message":"积分不足，请领取后重试",
                      "responseBody":"{\"type\":\"error\",\"error\":{\"code\":\"403\",\"type\":\"CreditInsufficient\",\"message\":\"积分不足，请领取后重试\"}}"}}},
              "parts":[]}]
        """.trimIndent()
        val parsed = DevEcoHttpApi.parseLastAssistantError(body)!!
        assertEquals("积分不足，请领取后重试", parsed.message)
        assertEquals("CreditInsufficient", DevEcoHttpApi.gatewayErrorType(parsed.responseBody!!))
    }

    @Test
    fun `keeps the assistant parent message id for turn validation`() {
        val body = """
            [{"info":{"id":"msg_2","role":"assistant","parentID":"msg_1",
                      "error":{"name":"APIError","data":{"message":"积分不足，请领取后重试"}}},
              "parts":[]}]
        """.trimIndent()

        assertEquals("msg_1", DevEcoHttpApi.parseLastAssistantError(body)?.parentID)
    }

    @Test
    fun `returns null when newest message is not an assistant message`() {
        val body = """[{"info":{"id":"msg_2","role":"user"},"parts":[]}]"""
        assertNull(DevEcoHttpApi.parseLastAssistantError(body))
    }

    @Test
    fun `returns null when the assistant message has no error`() {
        val body = """[{"info":{"id":"msg_2","role":"assistant","time":{"created":1,"completed":2}},"parts":[]}]"""
        assertNull(DevEcoHttpApi.parseLastAssistantError(body))
    }

    @Test
    fun `returns null for an empty message page`() {
        assertNull(DevEcoHttpApi.parseLastAssistantError("[]"))
    }

    @Test
    fun `returns null when the body is not a JSON array`() {
        assertNull(DevEcoHttpApi.parseLastAssistantError("""{"error":"nope"}"""))
    }

    @Test
    fun `returns null when the body is not JSON at all`() {
        assertNull(DevEcoHttpApi.parseLastAssistantError("<html>gateway error page</html>"))
    }

    @Test
    fun `normalizes a code-only credit failure to the canonical type`() {
        // The gateway moved some credit failures onto `error.code`; without the fallback
        // the IDE shows a generic failure while the TUI shows the credit card.
        assertEquals(
            "CreditInsufficient",
            DevEcoHttpApi.gatewayErrorType("""{"error":{"code":"insufficient_credit","message":"积分不足"}}"""),
        )
        assertEquals(
            "CreditInsufficient",
            DevEcoHttpApi.gatewayErrorType("""{"error":{"code":"CreditExhausted"}}"""),
        )
    }

    @Test
    fun `keeps the error type when both type and code are present`() {
        assertEquals(
            "CreditAccountUnavailable",
            DevEcoHttpApi.gatewayErrorType(
                """{"error":{"code":"insufficient_credit","type":"CreditAccountUnavailable"}}""",
            ),
        )
    }

    @Test
    fun `leaves a non-credit code untouched`() {
        // `code` is often the HTTP status; it must not be mistaken for a credit type.
        assertEquals("403", DevEcoHttpApi.gatewayErrorType("""{"error":{"code":"403"}}"""))
        assertNull(DevEcoHttpApi.gatewayErrorType("""{"error":{"message":"nope"}}"""))
    }

    @Test
    fun `returns null when error has no data message`() {
        val body = """[{"info":{"id":"msg_2","role":"assistant","error":{"name":"APIError"}},"parts":[]}]"""
        assertNull(DevEcoHttpApi.parseLastAssistantError(body))
    }
}
