package org.deveco.code.session

import com.agentclientprotocol.model.RequestPermissionRequest
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.UserDataHolderBase
import org.deveco.code.acp.AcpClientService
import org.deveco.code.session.command.SessionCommands
import org.deveco.code.session.configuration.SessionOptions
import org.deveco.code.session.interaction.SessionInteractionHost
import org.deveco.code.session.model.ChatSession
import org.deveco.code.session.model.conversation.ConversationItem
import org.deveco.code.session.turn.PromptRecovery
import org.deveco.code.session.update.SessionUpdateQueue
import org.deveco.code.util.resolveVirtualFileWithRefresh
import org.deveco.code.util.runInEdt

internal class SessionContext(
    val chatSession: ChatSession,
    val project: Project,
    val acp: AcpClientService,
    val sessionOptions: SessionOptions,
    val sessionCommands: SessionCommands,
    val sessionUpdateQueue: SessionUpdateQueue,
    private val runOnUi: (() -> Unit) -> Unit,
    private val onPermissionToolCall: (RequestPermissionRequest) -> Unit,
    /** Runs before a prompt becomes the active turn, so older snapshots can no longer commit. */
    val onPromptSubmitting: () -> Unit = {},
) : UserDataHolderBase(),
    SessionInteractionHost {
    override val log: Logger = Logger.getInstance(SessionContext::class.java)
    override val projectName: String get() = project.name
    override val sessionId: String get() = chatSession.id
    override val disposed: Boolean get() = chatSession.lifecycle.isDisposed
    override val detached: Boolean get() = chatSession.lifecycle.isHeadless
    override val conversation get() = chatSession.conversation
    lateinit var promptRecovery: PromptRecovery
    val status get() = chatSession.status
    val configuration get() = chatSession.configuration
    val lifecycle get() = chatSession.lifecycle
    override val messageBus get() = project.messageBus
    val selectedModelId get() = sessionOptions.selectedModel?.id
    val isReady get() = status.ready
    val isPrompting get() = conversation.isPrompting
    val workingDirectory get() = project.basePath.orEmpty()

    override fun updateUi(action: () -> Unit) = runOnUi(action)

    override fun capturePermission(request: RequestPermissionRequest) = onPermissionToolCall(request)

    override fun appendMessage(item: ConversationItem) {
        conversation.append(item)
    }

    override fun message(id: String): ConversationItem? = conversation.message(id)

    override fun replaceMessage(item: ConversationItem) {
        conversation.replaceMessage(item)
    }

    override fun registerQuestionCompleter(sessionId: String, completer: (List<List<String>>?) -> Unit): () -> Unit =
        acp.registerQuestionCompleter(sessionId, completer)

    override fun pendingQuestions() = acp.pendingQuestions()

    override fun completeQuestion(sessionId: String, answers: List<List<String>>?): Boolean =
        acp.completeQuestion(sessionId, answers)

    override fun rejectQuestion(questionId: String) = acp.rejectQuestion(questionId)

    override fun replyQuestion(questionId: String, answers: List<List<String>>) = acp.replyQuestion(questionId, answers)

    fun openFileAtLine(path: String, line: Int, endLine: Int? = null, column: Int = 0) {
        val rangeEnd = endLine
        ApplicationManager.getApplication().executeOnPooledThread {
            val virtualFile = project.resolveVirtualFileWithRefresh(path) ?: return@executeOnPooledThread
            project.runInEdt {
                val descriptor = OpenFileDescriptor(project, virtualFile, line, column.coerceAtLeast(0))
                val editor = if (rangeEnd != null && rangeEnd > line) {
                    FileEditorManager.getInstance(project).openTextEditor(descriptor, true)
                } else {
                    null
                }
                if (editor == null) {
                    descriptor.navigate(true)
                    return@runInEdt
                }
                val document = editor.document
                if (document.lineCount == 0) return@runInEdt
                val startLine = line.coerceIn(0, document.lineCount - 1)
                val lastLine = (rangeEnd ?: line).coerceIn(startLine, document.lineCount - 1)
                val lineStart = document.getLineStartOffset(startLine)
                val lineEnd = document.getLineEndOffset(startLine)
                val start = (lineStart + column).coerceIn(lineStart, lineEnd)
                val end = document.getLineEndOffset(lastLine)
                editor.caretModel.moveToOffset(start)
                editor.selectionModel.setSelection(start, end)
                editor.scrollingModel.scrollToCaret(ScrollType.CENTER)
            }
        }
    }
}
