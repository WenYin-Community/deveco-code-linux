package org.deveco.code.acp

import com.agentclientprotocol.model.StopReason
import com.agentclientprotocol.protocol.JsonRpcException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.deveco.code.session.model.conversation.ActivityError
import org.deveco.code.session.model.conversation.ActivityResult
import org.deveco.code.session.model.conversation.IncompleteReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

internal class AcpActivityResultTest {
    @Test
    fun `ACP stop reasons map to activity results`() {
        assertTrue(StopReason.END_TURN.toActivityResult() is ActivityResult.Completed)
        assertEquals(
            ActivityResult.Incomplete(IncompleteReason.MAX_TOKENS),
            StopReason.MAX_TOKENS.toActivityResult(),
        )
        assertEquals(
            ActivityResult.Incomplete(IncompleteReason.MAX_TURN_REQUESTS),
            StopReason.MAX_TURN_REQUESTS.toActivityResult(),
        )
        assertEquals(
            ActivityResult.Incomplete(IncompleteReason.REFUSED),
            StopReason.REFUSAL.toActivityResult(),
        )
        assertEquals(ActivityResult.Cancelled(), StopReason.CANCELLED.toActivityResult())
    }

    @Test
    fun `prompt errors map to terminal activity results`() {
        assertEquals(
            ActivityResult.Completed,
            promptActivityResult(error = null, stopReason = StopReason.END_TURN),
        )
        assertEquals(
            ActivityResult.Cancelled(
                ActivityError(
                    name = "CancellationException",
                    message = "stopped",
                ),
            ),
            promptActivityResult(error = CancellationException("stopped"), stopReason = null),
        )
        assertEquals(
            ActivityResult.Completed,
            promptActivityResult(
                error = IllegalStateException("closed"),
                stopReason = null,
                sessionClosed = true,
            ),
        )
        assertEquals(
            ActivityResult.Failed(ActivityError(message = "backend failed")),
            promptActivityResult(error = IllegalStateException("backend failed"), stopReason = null),
        )
    }

    @Test
    fun `structured prompt error keeps the gateway type`() {
        val error = JsonRpcException(
            code = 500,
            message = "request failed",
            data = buildJsonObject {
                putJsonObject("error") {
                    put("type", "CreditInsufficient")
                    put("code", "403")
                    put("message", "您的AI积分不足，请领取权益后重试")
                }
            },
        )

        val result = promptActivityResult(error = error, stopReason = null) as ActivityResult.Failed

        assertEquals("CreditInsufficient", result.error.type)
        assertEquals("您的AI积分不足，请领取权益后重试", result.error.message)
    }

    @Test
    fun `prompt error parses a serialized response body`() {
        val error = JsonRpcException(
            code = 500,
            message = "request failed",
            data = buildJsonObject {
                put(
                    "responseBody",
                    """{"type":"error","error":{"code":"403","type":"CreditInsufficient","message":"您的AI积分不足，请领取权益后重试"}}""",
                )
            },
        )

        val result = promptActivityResult(error = error, stopReason = null) as ActivityResult.Failed

        assertEquals("CreditInsufficient", result.error.type)
        assertEquals("您的AI积分不足，请领取权益后重试", result.error.message)
    }
}
