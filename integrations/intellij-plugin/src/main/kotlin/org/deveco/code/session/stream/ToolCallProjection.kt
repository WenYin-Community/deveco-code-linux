package org.deveco.code.session.stream

import com.agentclientprotocol.model.SessionUpdate
import com.intellij.openapi.diagnostic.Logger
import org.deveco.code.session.ledger.ChangeCardLog
import org.deveco.code.session.model.conversation.ConversationThread
import org.deveco.code.session.model.conversation.ToolBusEvent
import org.deveco.code.session.model.conversation.ToolChange
import org.deveco.code.session.model.conversation.callId
import org.deveco.code.session.model.conversation.isFileEdit
import org.deveco.code.session.model.conversation.status

internal interface ToolCallHost {
    fun currentSessionId(): String
    fun replay(): Boolean
    fun activityId(): String?
    fun turnIdFor(itemId: String): String?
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
        val activityId = host.activityId()
        val turnId = host.turnIdFor(change.current.id)
        if (change.current.isFileEdit() && ChangeCardLog.enabled()) {
            log.info(
                "[change-card] tool-event session=${host.currentSessionId()} replay=${host.replay()} " +
                    "call=${change.current.callId()} status=${change.current.status()} " +
                    "activity=$activityId turn=$turnId",
            )
        }
        host.publish(
            ToolBusEvent.Updated(
                sessionId = host.currentSessionId(),
                activityId = activityId,
                turnId = turnId,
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
