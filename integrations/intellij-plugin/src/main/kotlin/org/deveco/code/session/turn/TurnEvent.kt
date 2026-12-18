package org.deveco.code.session.turn

import com.intellij.openapi.diagnostic.Logger
import com.intellij.util.messages.MessageBus
import com.intellij.util.messages.MessageBusConnection
import com.intellij.util.messages.Topic
import org.deveco.code.session.model.conversation.ActivityResult

internal sealed interface TurnEvent {
    val sessionId: String
    val activityId: String

    data class Started(
        override val sessionId: String,
        override val activityId: String,
        /** First prompt text, used only as a local title until the backend publishes one. */
        val promptTitle: String? = null,
    ) : TurnEvent

    data class Settled(
        override val sessionId: String,
        override val activityId: String,
        val result: ActivityResult,
        val userMessageId: String?,
        val dispatched: Boolean,
        val submittedFromComposer: Boolean,
        val refined: Boolean = false,
        val turnStartedAt: Long? = null,
    ) : TurnEvent
}

internal fun interface TurnEventListener {
    fun onTurnEvent(event: TurnEvent)
}

internal val TURN_EVENT_TOPIC: Topic<TurnEventListener> = Topic.create(
    "DevEco Code Turn Events",
    TurnEventListener::class.java,
)

private val turnEventLog = Logger.getInstance(TurnEvent::class.java)

internal fun MessageBusConnection.subscribeTurnEvents(listener: TurnEventListener) {
    subscribe(
        TURN_EVENT_TOPIC,
        TurnEventListener { event ->
            try {
                listener.onTurnEvent(event)
            } catch (error: Exception) {
                turnEventLog.warn(
                    "Turn listener failed for ${listener::class.java.simpleName}, " +
                        "sessionId=${event.sessionId}, activityId=${event.activityId}",
                    error,
                )
            }
        },
    )
}

internal fun MessageBus.publishTurnEvent(event: TurnEvent) {
    try {
        syncPublisher(TURN_EVENT_TOPIC).onTurnEvent(event)
    } catch (error: Exception) {
        turnEventLog.warn("Turn event listener failed for ${event::class.java.simpleName}", error)
    }
}
