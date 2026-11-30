package org.deveco.code.acp

import com.agentclientprotocol.model.StopReason
import kotlinx.coroutines.CancellationException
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
}
