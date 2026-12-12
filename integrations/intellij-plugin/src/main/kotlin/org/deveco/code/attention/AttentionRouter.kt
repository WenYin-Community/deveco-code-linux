package org.deveco.code.attention

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import org.deveco.code.session.SessionControllerRegistry

private val log = logger<AttentionRouter>()

/**
 * Turns a parsed toast activation into IDE work. Runs on the EDT; every branch
 * validates against live state before touching a session.
 *
 * Completion/error toasts carry no controls, so the only actions are opening the
 * session and answering a permission prompt.
 */
internal object AttentionRouter {
    fun dispatch(target: AttentionTarget, action: AttentionAction) {
        ApplicationManager.getApplication().invokeLater {
            val project = AttentionProjectLocator.find(target.projectPath, target.sessionId)
            if (project == null) {
                log.warn("attention route ignored: project not found session=${target.sessionId}")
                return@invokeLater
            }
            when (action) {
                AttentionAction.Open -> AttentionNavigation.open(project, target.sessionId, target.title)
                is AttentionAction.Answer -> answer(project, target, action.optionId)
            }
        }
    }

    private fun answer(project: Project, target: AttentionTarget, optionId: String) {
        val requestId = target.requestId
        val controller = SessionControllerRegistry.getInstance(project).find(target.sessionId)
            ?: org.deveco.code.session.panel.SideChatControllers.getInstance(project).controller(target.sessionId)
        val answered =
            requestId != null && controller != null && controller.answerPermission(requestId, optionId)
        if (answered) {
            requestId?.let { DesktopNotifierService.getInstance().close(it) }
            return
        }
        // A stale toast is not an error: the prompt was already answered or the
        // session closed. Opening the session is the least surprising outcome.
        log.info("attention answer ignored (stale) request=$requestId session=${target.sessionId}")
        AttentionNavigation.open(project, target.sessionId, target.title)
    }
}
