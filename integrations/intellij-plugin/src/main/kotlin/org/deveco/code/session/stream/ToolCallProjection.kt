package org.deveco.code.session.stream

import com.agentclientprotocol.model.SessionUpdate
import com.intellij.openapi.diagnostic.Logger
import org.deveco.code.session.model.conversation.ConversationThread
import org.deveco.code.session.model.conversation.ToolBusEvent
import org.deveco.code.session.model.conversation.ToolChange
import org.deveco.code.session.model.conversation.callId

internal interface ToolCallHost {
    fun currentSessionId(): String
    fun replay(): Boolean
    fun activityId(): String?
    fun publish(event: ToolBusEvent)
    fun dispatchUi(action: () -> Unit)
}

internal class ToolCallProjection(
    private val conversation: ConversationThread,
    private val host: ToolCallHost,
    private val onApplied: (ToolChange) -> Unit = {},
    private val log: Logger = Logger.getInstance(ToolCallProjection::class.java),
) {
    fun apply(update: SessionUpdate) {
        val change = conversation.applyToolCall(update)
        if (change == null) {
            log.debug("Ignored late tool update for a settled background card")
            return
        }
        onApplied(change)
        host.publish(
            ToolBusEvent.Updated(
                sessionId = host.currentSessionId(),
                activityId = host.activityId(),
                toolCallId = change.current.callId(),
                before = change.previous,
                after = change.current,
                replay = host.replay(),
            ),
        )
    }

    fun onToolBusEvent(event: ToolBusEvent) {
        if (event.sessionId != host.currentSessionId()) return
        try {
            when (event) {
                is ToolBusEvent.SubagentLinked -> {
                    host.dispatchUi {
                        conversation.addSubagent(event.link)
                    }
                }

                else -> Unit
            }
        } catch (e: Exception) {
            log.warn("Session tool message handler failed", e)
        }
    }
}
