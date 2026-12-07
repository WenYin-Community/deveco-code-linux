package org.deveco.code.acp

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.project.ProjectManagerListener
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.ui.Messages
import org.deveco.code.MyMessageBundle

/**
 * Vetoes IDE exit and project close while conversations are still running.
 * A running turn is a real loss at close: the project teardown cancels every
 * in-flight session and kills the shared ACP backend ([SharedAcpBackend]), so
 * this guard asks before the platform proceeds.
 *
 * The platform consults [ApplicationListener.canExitApplication] before any
 * project is disposed on exit, and [ProjectManagerListener.canCloseProject]
 * before a project closes; both run on the EDT and a `false` answer aborts
 * the action. The project-level veto stays silent while an application exit is
 * already in progress — the exit dialog already asked once for all projects.
 *
 * Registered as an application service and instantiated by
 * [ConversationExitGuardRegistrar] on the first project open; a plugin unload
 * disposes the service, which drops the listener registrations.
 */
// Both veto hooks live on legacy platform interfaces that ApplicationImpl and
// ProjectManagerImpl still consult on every exit/close attempt.
@Suppress("OVERRIDE_DEPRECATION")
class ConversationExitGuard :
    Disposable,
    ApplicationListener,
    ProjectManagerListener {

    private val shared = ApplicationManager.getApplication().getService(SharedAcpBackend::class.java)

    init {
        ApplicationManager.getApplication().addApplicationListener(this, this)
    }

    override fun canExitApplication(): Boolean {
        val running = shared.attachedFacades().sumOf { it.runningConversationCount() }
        if (running == 0) return true
        return confirmInterrupt(
            MyMessageBundle.message("exit.guard.app.message", running),
            MyMessageBundle.message("exit.guard.exit"),
        )
    }

    override fun canCloseProject(project: Project): Boolean {
        // The app-exit dialog already asked; do not ask again per project.
        if (ApplicationManager.getApplication().isExitInProgress()) return true
        val service = shared.attachedFacades().find { it.project === project } ?: return true
        val running = service.runningConversationCount()
        if (running == 0) return true
        return confirmInterrupt(
            MyMessageBundle.message("exit.guard.project.message", running),
            MyMessageBundle.message("exit.guard.close"),
        )
    }

    override fun dispose() {
        // The ApplicationListener is dropped with this service (parent
        // disposable); the per-project listener lists need manual cleanup.
        runCatching {
            val manager = ProjectManager.getInstance()
            manager.openProjects.forEach { manager.removeProjectManagerListener(it, this) }
        }
    }

    private fun confirmInterrupt(message: String, yesText: String): Boolean =
        // Cancel (index 1) is the default selection and primary button so the
        // destructive action never fires on Enter/space by accident; the return
        // value is the chosen option index.
        Messages.showDialog(
            message,
            MyMessageBundle.message("exit.guard.title"),
            arrayOf(yesText, MyMessageBundle.message("exit.guard.cancel")),
            1,
            Messages.getQuestionIcon(),
        ) == 0
}

/**
 * Application services are created on first access, which the exit guard can
 * never trigger by itself — a running conversation implies a project has been
 * opened, so the first project open instantiates it and joins the per-project
 * listener list.
 */
class ConversationExitGuardRegistrar : ProjectActivity {
    override suspend fun execute(project: Project) {
        val guard = ApplicationManager.getApplication().getService(ConversationExitGuard::class.java)
        ProjectManager.getInstance().addProjectManagerListener(project, guard)
    }
}
