package org.deveco.code.session.interaction

import com.agentclientprotocol.model.RequestPermissionRequest
import com.intellij.openapi.diagnostic.Logger
import com.intellij.util.messages.MessageBus
import org.deveco.code.acp.DevEcoHttpApi
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.model.conversation.ConversationThread

internal interface SessionInteractionHost {
    val log: Logger
    val projectName: String
    val sessionId: String
    val disposed: Boolean
    val detached: Boolean
    val conversation: ConversationThread

    val messageBus: MessageBus

    fun updateUi(action: () -> Unit)

    fun capturePermission(request: RequestPermissionRequest)

    fun appendMessage(item: ConversationItem)

    fun message(id: String): ConversationItem?

    fun replaceMessage(item: ConversationItem)

    fun registerQuestionCompleter(sessionId: String, completer: (List<List<String>>?) -> Unit): () -> Unit

    fun pendingQuestions(): List<DevEcoHttpApi.PendingQuestion>

    fun completeQuestion(sessionId: String, answers: List<List<String>>?): Boolean

    fun rejectQuestion(questionId: String)

    fun replyQuestion(questionId: String, answers: List<List<String>>)
}
