package org.deveco.code.session.interaction

import com.agentclientprotocol.model.RequestPermissionRequest
import com.intellij.openapi.diagnostic.Logger
import org.deveco.code.acp.DevEcoHttpApi
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.ConversationThread

internal class InteractionTestHost : SessionInteractionHost {
    override val log: Logger = Logger.getInstance(InteractionTestHost::class.java)
    override val projectName: String = "test-project"
    override val sessionId: String = "session"
    override var disposed: Boolean = false
    override var detached: Boolean = false
    override val conversation = ConversationThread(sessionId)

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
