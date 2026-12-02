package org.deveco.code.session.turn

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.messages.MessageBusConnection
import org.deveco.code.session.SessionContext
import org.deveco.code.session.lifecycle.SESSION_LIFECYCLE_TOPIC
import org.deveco.code.session.lifecycle.SessionLifecycle
import org.deveco.code.session.model.conversation.ConversationActivity
import java.util.concurrent.TimeUnit

/**
 * Guards the active prompt turn against a backend that remains connected but stops
 * producing a terminal response. The watchdog owns only the deadline; the turn remains
 * responsible for committing its terminal result.
 */
internal class TurnWatchdog(
    private val context: SessionContext,
    connection: MessageBusConnection,
    private val onTimeout: (activityId: String, message: String) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    private val schedule: (delayMs: Long, action: () -> Unit) -> (() -> Unit) = { delayMs, action ->
        val future = AppExecutorUtil.getAppScheduledExecutorService().schedule(
            action,
            delayMs,
            TimeUnit.MILLISECONDS,
        )
        val cancel = {
            future.cancel(false)
            Unit
        }
        cancel
    },
    private val dispatch: ((() -> Unit) -> Unit) = { action ->
        ApplicationManager.getApplication().executeOnPooledThread(action)
    },
    private val log: Logger = Logger.getInstance(TurnWatchdog::class.java),
) : TurnEventListener {
    private val lock = Any()
    private var generation = 0L
    private var activityId: String? = null
    private var activity: ConversationActivity? = null
    private var cancelScheduled: (() -> Unit)? = null
    private var timedOut = false

    init {
        connection.subscribeTurnEvents(this)
        connection.subscribe(
            SESSION_LIFECYCLE_TOPIC,
            SessionLifecycle.Listener { event ->
                if (event.sessionId == context.sessionId && event is SessionLifecycle.Event.Disposed) {
                    stop()
                }
            },
        )
    }

    override fun onTurnEvent(event: TurnEvent) {
        if (event.sessionId != context.sessionId) return
        when (event) {
            is TurnEvent.Started -> start(event.activityId)

            is TurnEvent.Settled -> {
                val currentActivityId = synchronized(lock) { activityId }
                if (currentActivityId == event.activityId) stop()
            }
        }
    }

    fun stop() {
        val cancel = synchronized(lock) {
            val current = cancelScheduled
            cancelScheduled = null
            generation += 1
            activityId = null
            activity = null
            timedOut = false
            current
        }
        cancel?.invoke()
    }

    private fun start(nextActivityId: String) {
        val nextActivity = context.conversation.activity(nextActivityId)
        if (nextActivity == null) {
            log.warn(
                "Turn watchdog not started: activity missing, " +
                    "sessionId=${context.sessionId}, activityId=$nextActivityId",
            )
            return
        }
        stop()
        nextActivity.beginResponseWait(now())
        val expectedGeneration = synchronized(lock) {
            generation += 1
            activityId = nextActivityId
            activity = nextActivity
            timedOut = false
            generation
        }
        scheduleCheck(expectedGeneration)
    }

    private fun scheduleCheck(expectedGeneration: Long) {
        val (currentActivity, delayMs) = synchronized(lock) {
            if (expectedGeneration != generation || timedOut || activity == null) {
                return
            }
            val currentActivity = activity!!
            val delay = if (currentActivity.pendingUserInteractions.get() > 0) {
                TURN_IDLE_TIMEOUT_MS
            } else {
                val remaining = currentActivity.lastActivityAt + TURN_IDLE_TIMEOUT_MS - now()
                remaining.coerceAtLeast(0)
            }
            currentActivity to delay
        }
        val cancel = schedule(delayMs) { check(expectedGeneration, currentActivity) }
        synchronized(lock) {
            if (expectedGeneration == generation && !timedOut) {
                cancelScheduled = cancel
            } else {
                cancel()
            }
        }
    }

    private fun check(expectedGeneration: Long, currentActivity: ConversationActivity) {
        if (synchronized(lock) { expectedGeneration != generation || timedOut }) return
        if (currentActivity.pendingUserInteractions.get() > 0) {
            scheduleCheck(expectedGeneration)
            return
        }
        val sinceActivity = now() - currentActivity.lastActivityAt
        if (sinceActivity < TURN_IDLE_TIMEOUT_MS) {
            scheduleCheck(expectedGeneration)
            return
        }
        val claimed = synchronized(lock) {
            if (expectedGeneration != generation || timedOut) {
                false
            } else {
                timedOut = true
                true
            }
        }
        if (!claimed) return
        val message = "Session prompt timed out after ${sinceActivity}ms without agent activity"
        log.warn(
            "Prompt turn idle timeout after ${sinceActivity}ms, " +
                "sessionId=${context.sessionId}, activityId=${currentActivity.id}",
        )
        dispatch {
            runCatching { context.acp.cancelSession(context.sessionId) }
                .onFailure {
                    log.warn(
                        "session/cancel dispatch failed after idle timeout, " +
                            "sessionId=${context.sessionId}",
                        it,
                    )
                }
        }
        onTimeout(currentActivity.id, message)
    }

    private companion object {
        const val TURN_IDLE_TIMEOUT_MS = 2 * 60 * 60 * 1000L
    }
}
