package org.deveco.code.session

import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.notification.Notifications
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.WindowManager
import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.AcpClientService
import org.deveco.code.session.editor.SessionVirtualFile
import java.util.concurrent.ConcurrentHashMap

/**
 * Surfaces a turn that completed while its conversation had no visible tab.
 *
 * A headless controller still persists the response, but without a notification
 * the completion is easy to miss. Keep one notification per session (the same
 * turn cannot notify twice), expire it when the conversation is reopened or the
 * notification is clicked, and leave it alive if the headless controller is
 * disposed after the turn settles.
 */
class SessionCompletionNotifier(private val project: Project) : Disposable {
    private companion object {
        private const val NOTIFICATION_GROUP = "DevEco Code Sessions"
    }

    private val notifications = ConcurrentHashMap<String, Notification>()
    private val notifiedTurns = ConcurrentHashMap<String, String>()

    fun notifyCompleted(sessionId: String, activityId: String) {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            // The user may have reopened the conversation before this EDT turn
            // ran; never show a "finished while you were away" notice afterwards.
            if (isSessionOpen(sessionId)) return@invokeLater
            if (notifiedTurns[sessionId] == activityId) return@invokeLater
            notifiedTurns[sessionId] = activityId
            notifications.remove(sessionId)?.expire()
            val label = sessionLabel(sessionId)
            val notification = NotificationGroupManager.getInstance()
                .getNotificationGroup(NOTIFICATION_GROUP)
                .createNotification(
                    MyMessageBundle.message("session.completion.title"),
                    MyMessageBundle.message("session.completion.body", label),
                    NotificationType.INFORMATION,
                )
                .setDisplayId("deveco-session-completed-$sessionId")
                .addAction(
                    NotificationAction.createSimpleExpiring(
                        MyMessageBundle.message("session.completion.open"),
                    ) {
                        reveal(sessionId)
                        clear(sessionId)
                    },
                )
            notifications[sessionId] = notification
            Notifications.Bus.notify(notification, project)
        }
    }

    /** The conversation is visible again: drop its pending completion notice. */
    fun clear(sessionId: String) {
        val expire: () -> Unit = {
            notifications.remove(sessionId)?.expire()
            notifiedTurns.remove(sessionId)
        }
        if (ApplicationManager.getApplication().isDispatchThread) {
            expire()
            return
        }
        ApplicationManager.getApplication().invokeLater(expire)
    }

    private fun reveal(sessionId: String) {
        if (project.isDisposed) return
        // A side chat belongs to its owner's panel tab, never to a root chat
        // file: open the owner conversation and activate that side-chat tab.
        val sideChats = project.getService(org.deveco.code.session.panel.SideChatControllers::class.java)
        val ownerId = sideChats?.ownerOf(sessionId)
        if (ownerId != null) {
            if (org.deveco.code.attention.AttentionNavigation.revealSideChat(project, sessionId, ownerId)) {
                WindowManager.getInstance().getFrame(project)?.toFront()
            } else {
                log.warn(
                    "completion notification ignored: side chat tab not found session=$sessionId owner=$ownerId",
                )
            }
            return
        }
        val manager = FileEditorManager.getInstance(project)
        val file = manager.openFiles
            .filterIsInstance<SessionVirtualFile>()
            .firstOrNull { it.sessionId == sessionId && it.isValid }
            ?: SessionVirtualFile(sessionId, sessionLabel(sessionId), project)
        manager.openFile(file, true)
        WindowManager.getInstance().getFrame(project)?.toFront()
    }

    private fun isSessionOpen(sessionId: String): Boolean {
        if (FileEditorManager.getInstance(project).openFiles.any {
                it is SessionVirtualFile && it.sessionId == sessionId
            }
        ) {
            return true
        }
        // A side chat is open when its tab is the active tab of the chat editor
        // showing its owning conversation.
        val sideChats =
            project.getService(org.deveco.code.session.panel.SideChatControllers::class.java) ?: return false
        val ownerId = sideChats.ownerOf(sessionId) ?: return false
        return org.deveco.code.session.editor.SessionEditorRegistry.getInstance(project).editors().any { editor ->
            editor.boundSession == ownerId && editor.activeSideChatSessionId() == sessionId
        }
    }

    private fun sessionLabel(sessionId: String): String = project.getService(AcpClientService::class.java)
        .sessionTitle(sessionId)
        ?.takeIf { !SessionTitlePolicy.isUntitled(it) }
        ?: SessionStorage.customTitle(project, sessionId)
            ?.takeIf { !SessionTitlePolicy.isUntitled(it) }
        ?: MyMessageBundle.message("session.new.title")

    override fun dispose() {
        notifications.values.forEach(Notification::expire)
        notifications.clear()
        notifiedTurns.clear()
    }
}

private val log = logger<SessionCompletionNotifier>()
