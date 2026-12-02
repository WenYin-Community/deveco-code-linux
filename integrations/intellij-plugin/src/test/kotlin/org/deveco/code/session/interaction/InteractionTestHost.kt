package org.deveco.code.session.interaction

import com.agentclientprotocol.model.RequestPermissionRequest
import com.intellij.openapi.diagnostic.Logger
import com.intellij.util.messages.MessageBus
import com.intellij.util.messages.Topic
import org.deveco.code.acp.DevEcoHttpApi
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.ConversationThread
import java.lang.reflect.Proxy

internal class InteractionTestHost : SessionInteractionHost {
    override val log: Logger = Logger.getInstance(InteractionTestHost::class.java)
    override val projectName: String = "test-project"
    override val sessionId: String = "session"
    override var disposed: Boolean = false
    override var detached: Boolean = false
    override val conversation = ConversationThread(sessionId)

    // No-op bus: the interaction tests assert on conversation state, and the
    // attention events published here have no subscriber.
    override val messageBus: MessageBus = noOpMessageBus()

    val appended: List<ConversationItem> get() = conversation.items()
    var capturedPermissions: Int = 0
    var questionCompleter: ((List<List<String>>?) -> Unit)? = null
    var pendingQuestionList: List<DevEcoHttpApi.PendingQuestion> = emptyList()
    var completedQuestions: Int = 0
    var rejectedQuestions: Int = 0
    var repliedQuestions: Int = 0

    override fun updateUi(action: () -> Unit) = action()

    override fun capturePermission(request: RequestPermissionRequest) {
        capturedPermissions++
    }

    override fun appendMessage(item: ConversationItem) {
        conversation.append(item)
    }

    override fun message(id: String): ConversationItem? = conversation.message(id)

    override fun replaceMessage(item: ConversationItem) {
        conversation.replaceMessage(item)
    }

    override fun registerQuestionCompleter(sessionId: String, completer: (List<List<String>>?) -> Unit): () -> Unit {
        questionCompleter = completer
        return { questionCompleter = null }
    }

    override fun pendingQuestions(): List<DevEcoHttpApi.PendingQuestion> = pendingQuestionList

    override fun completeQuestion(sessionId: String, answers: List<List<String>>?): Boolean {
        completedQuestions++
        if (answers == null) {
            questionCompleter?.invoke(null)
        } else {
            questionCompleter?.invoke(answers)
        }
        return true
    }

    override fun rejectQuestion(questionId: String) {
        rejectedQuestions++
    }

    override fun replyQuestion(questionId: String, answers: List<List<String>>) {
        repliedQuestions++
    }
}

/**
 * No-op [MessageBus] for the interaction tests: the attention events published
 * by the handlers have no subscriber here, and asserting on conversation state
 * keeps these tests free of the platform application.
 */
private fun noOpMessageBus(): MessageBus =
    Proxy.newProxyInstance(
        MessageBus::class.java.classLoader,
        arrayOf(MessageBus::class.java),
    ) { _, method, arguments ->
        when {
            method.name == "syncPublisher" || method.name == "asyncPublisher" ->
                noOpProxy((arguments!![0] as Topic<*>).listenerClass)
            method.returnType == java.lang.Boolean.TYPE -> false
            method.returnType == java.lang.Integer.TYPE -> 0
            method.returnType.isInterface -> noOpProxy(method.returnType)
            else -> null
        }
    } as MessageBus

private fun noOpProxy(type: Class<*>): Any =
    Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ ->
        when {
            method.returnType == java.lang.Boolean.TYPE -> false
            method.returnType == java.lang.Integer.TYPE -> 0
            method.returnType.isInterface -> noOpProxy(method.returnType)
            else -> null
        }
    }
