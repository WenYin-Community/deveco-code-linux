package org.deveco.code.session.lifecycle

import com.intellij.openapi.diagnostic.Logger
import com.intellij.util.messages.MessageBusConnection
import com.intellij.util.messages.Topic
import org.deveco.code.session.SessionContext
import org.deveco.code.session.model.SessionLifecycleState
import org.deveco.code.session.model.SessionPhase
import org.deveco.code.session.model.claimIdleCallback
import org.deveco.code.session.model.conversation.TOOL_BUS_TOPIC
import org.deveco.code.session.model.conversation.ToolBusEvent
import org.deveco.code.session.model.conversation.ToolBusListener
import org.deveco.code.session.turn.TURN_EVENT_TOPIC
import org.deveco.code.session.turn.TurnEvent
import org.deveco.code.session.turn.TurnEventListener

internal class SessionLifecycle(
    private val context: SessionContext,
    private val onToolEvent: (ToolBusEvent) -> Unit,
    private val log: Logger = Logger.getInstance(SessionLifecycle::class.java),
) {
    sealed interface Event {
        val sessionId: String
        val phase: SessionPhase
        val headless: Boolean

        data class Started(
            override val sessionId: String,
            override val phase: SessionPhase,
            override val headless: Boolean,
        ) : Event

        data class Loaded(
            override val sessionId: String,
            override val phase: SessionPhase,
            override val headless: Boolean,
        ) : Event

        data class LoadFailed(
            override val sessionId: String,
            override val phase: SessionPhase,
            override val headless: Boolean,
        ) : Event

        data class Attached(
            override val sessionId: String,
            override val phase: SessionPhase,
            override val headless: Boolean,
        ) : Event

        data class Reattached(
            override val sessionId: String,
            override val phase: SessionPhase,
            override val headless: Boolean,
        ) : Event

        data class Detached(
            override val sessionId: String,
            override val phase: SessionPhase,
            override val headless: Boolean,
        ) : Event

        data class Disposed(
            override val sessionId: String,
            override val phase: SessionPhase,
            override val headless: Boolean,
            val wasStarted: Boolean,
        ) : Event
    }

    fun interface Listener {
        fun onLifecycleEvent(event: Event)
    }

    private val lifecycle get() = context.chatSession.lifecycle
    private var messageBusConnection: MessageBusConnection? = null
    private val turnSettledListener = TurnEventListener { event ->
        if (event is TurnEvent.Settled && event.sessionId == context.sessionId && !event.refined) {
            onTurnSettled()
        }
    }

    /** 启动会话运行时：订阅生命周期所需事件并广播 Started。重复调用无效果。 */
    fun start() {
        updateState {
            if (it.isStarted || it.isDisposed) {
                it
            } else {
                it.copy(started = true, phase = SessionPhase.LOADING)
            }
        } ?: return
        messageBusConnection = context.messageBus.connect().also {
            it.subscribe(TURN_EVENT_TOPIC, turnSettledListener)
            it.subscribe(TOOL_BUS_TOPIC, ToolBusListener(onToolEvent))
        }
        publish(
            Event.Started(
                sessionId = context.sessionId,
                phase = lifecycle.phase,
                headless = lifecycle.isHeadless,
            ),
        )
    }

    /**
     * 将会话运行时附着到可见编辑器。
     *
     * 首次附着发生在会话启动前，只声明编辑器的归属；已经启动过的会话重新附着时，会刷新命令和模型、
     * 重新认领后端路由并恢复等待中的 elicitation。重复附着无效果。
     */
    fun attach() {
        var reattached = false
        updateState {
            if (it.isDisposed || it.hasAttachedEditor) {
                it
            } else {
                reattached = it.isStarted
                it.copy(hasAttachedEditor = true, onIdle = null)
            }
        } ?: return
        publish(
            if (reattached) {
                Event.Reattached(
                    sessionId = context.sessionId,
                    phase = lifecycle.phase,
                    headless = lifecycle.isHeadless,
                )
            } else {
                Event.Attached(
                    sessionId = context.sessionId,
                    phase = lifecycle.phase,
                    headless = lifecycle.isHeadless,
                )
            },
        )
    }

    /**
     * 将最后一个可见编辑器与会话运行时分离，使控制器进入 headless 状态。
     *
     * [onIdle] 会在后续 turn 首次完成时触发，供 Registry 判断后台控制器是否可以保留或销毁。
     * 再次附着会清除该回调。
     */
    fun detach(onIdle: () -> Unit) {
        val detached = updateState {
            if (it.isDisposed) it else it.copy(hasAttachedEditor = false, onIdle = onIdle)
        } ?: return
        publish(
            Event.Detached(
                sessionId = context.sessionId,
                phase = detached.phase,
                headless = detached.isHeadless,
            ),
        )
    }

    /** 接收当前会话普通 turn 已完成的通知，并在 headless 状态下执行延迟的空闲回调。 */
    fun onTurnSettled() {
        var callback: (() -> Unit)? = null
        updateState { state ->
            val claim = state.claimIdleCallback()
            callback = claim.callback
            claim.state
        }
        // Run outside the lifecycle lock: the callback may dispose this controller.
        callback?.invoke()
    }

    /** 接收会话加载结果，将运行阶段切换为就绪或失败；销毁后的结果会被忽略。 */
    fun onLoadFinished(succeeded: Boolean) {
        val loaded = updateState {
            if (it.isDisposed) {
                it
            } else {
                it.copy(phase = if (succeeded) SessionPhase.READY else SessionPhase.FAILED)
            }
        } ?: return
        publish(
            if (succeeded) {
                Event.Loaded(
                    sessionId = context.sessionId,
                    phase = loaded.phase,
                    headless = loaded.isHeadless,
                )
            } else {
                Event.LoadFailed(
                    sessionId = context.sessionId,
                    phase = loaded.phase,
                    headless = loaded.isHeadless,
                )
            },
        )
    }

    /** 最终销毁会话生命周期：广播销毁事件并断开本对象的订阅。 */
    fun dispose() {
        val disposed = updateState {
            if (it.isDisposed) it else it.copy(phase = SessionPhase.DISPOSED, onIdle = null)
        } ?: return
        publish(
            Event.Disposed(
                sessionId = context.sessionId,
                phase = disposed.phase,
                headless = disposed.isHeadless,
                wasStarted = disposed.isStarted,
            ),
        )
        messageBusConnection?.disconnect()
        messageBusConnection = null
    }

    private fun publish(event: Event) {
        try {
            context.messageBus.syncPublisher(SESSION_LIFECYCLE_TOPIC).onLifecycleEvent(event)
        } catch (error: Exception) {
            log.warn(
                "Session lifecycle listener failed for ${event::class.java.simpleName}, " +
                    "sessionId=${event.sessionId}",
                error,
            )
        }
    }

    private fun updateState(transform: (SessionLifecycleState) -> SessionLifecycleState) =
        context.chatSession.updateLifecycle(transform)
}

internal val SESSION_LIFECYCLE_TOPIC: Topic<SessionLifecycle.Listener> = Topic.create(
    "DevEco Session Lifecycle",
    SessionLifecycle.Listener::class.java,
)
