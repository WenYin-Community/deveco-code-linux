package org.deveco.code.session.status

import com.intellij.openapi.project.Project
import com.intellij.util.messages.MessageBusConnection
import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.AcpClientService
import org.deveco.code.acp.SessionStatusInfo
import org.deveco.code.session.lifecycle.SESSION_LIFECYCLE_TOPIC
import org.deveco.code.session.lifecycle.SessionLifecycle
import org.deveco.code.session.model.ChatSession

/** Converts retry, queue, and concurrent-connection status into session notices. */
internal class RetryNoticeListener(
    private val chatSession: ChatSession,
    private val runEdt: ((() -> Unit) -> Unit),
    project: Project,
    private val acp: AcpClientService,
    private val onIdle: () -> Unit,
) {
    companion object {
        private val QUEUE_POSITION_REGEX =
            Regex("position\\s+(\\d+)\\s+of\\s+the\\s+queue", RegexOption.IGNORE_CASE)
    }

    val listener: (String, SessionStatusInfo) -> Unit = { sid, status ->
        if (sid == chatSession.id) {
            if (status.type == "idle" &&
                !chatSession.status.sessionLoading &&
                !chatSession.conversation.isPrompting
            ) {
                onIdle()
            }
            if (chatSession.conversation.isPrompting) {
                runEdt {
                    if (!chatSession.conversation.isPrompting) return@runEdt
                    when (status.type) {
                        "retry" -> chatSession.status.retryNoticeChanged(localize(status.message), status.next)
                        "busy" -> Unit
                        else -> chatSession.status.clearRetryNotice()
                    }
                }
            }
        }
    }

    private val connection: MessageBusConnection = project.messageBus.connect()

    init {
        connection.subscribe(
            SESSION_LIFECYCLE_TOPIC,
            SessionLifecycle.Listener { event ->
                if (event.sessionId != chatSession.id) return@Listener
                when (event) {
                    is SessionLifecycle.Event.Started ->
                        acp.addQueuePositionListener(listener)

                    is SessionLifecycle.Event.Disposed ->
                        acp.removeQueuePositionListener(listener)

                    else -> Unit
                }
            },
        )
    }

    fun dispose() {
        connection.disconnect()
    }

    private fun localize(message: String?): String? {
        if (message == null) return null
        QUEUE_POSITION_REGEX.find(message)?.let {
            return MyMessageBundle.message("session.retry.queue.notice", it.groupValues[1])
        }
        if (message.contains("concurrent connections", ignoreCase = true) ||
            message.contains("has reached its limit", ignoreCase = true)
        ) {
            return MyMessageBundle.message("session.retry.concurrent.limit")
        }
        return message
    }
}
