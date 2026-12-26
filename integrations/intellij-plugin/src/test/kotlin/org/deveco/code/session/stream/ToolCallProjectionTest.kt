package org.deveco.code.session.stream

import com.agentclientprotocol.model.SessionUpdate
import com.agentclientprotocol.model.ToolCallId
import com.agentclientprotocol.model.ToolCallStatus
import com.agentclientprotocol.model.ToolKind
import org.deveco.code.session.model.conversation.ConversationThread
import org.deveco.code.session.model.conversation.ToolBusEvent
import org.junit.Assert.assertEquals
import org.junit.Test

internal class ToolCallProjectionTest {
    @Test
    fun `tool event keeps the turn resolved when the update was applied`() {
        val conversation = ConversationThread("session")
        val published = mutableListOf<ToolBusEvent>()
        var resolveTurn = true
        val host = object : ToolCallHost {
            override fun currentSessionId() = "session"
            override fun replay() = false
            override fun activityId() = "activity"
            override fun turnIdFor(itemId: String) = "msg_turn".takeIf { resolveTurn }
            override fun publish(event: ToolBusEvent) {
                published += event
            }
            override fun dispatchUi(action: () -> Unit) = action()
        }
        val projection = ToolCallProjection(conversation, host)

        projection.apply(
            SessionUpdate.ToolCall(
                toolCallId = ToolCallId("call"),
                title = "write",
                kind = ToolKind.EDIT,
                status = ToolCallStatus.IN_PROGRESS,
            ),
        )
        resolveTurn = false

        val event = published.single() as ToolBusEvent.Updated
        assertEquals("msg_turn", event.turnId)
        assertEquals("call", event.toolCallId)
    }
}
