package org.deveco.code.session.panel

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import org.deveco.code.acp.AcpClientService
import org.deveco.code.session.SessionController
import org.deveco.code.session.SessionModelStore

/**
 * Owns the side chats' [SessionController]s (§13.3).
 *
 * They deliberately live outside [org.deveco.code.session.SessionControllerRegistry]:
 * that cache serves the single main chat tab, and putting a side conversation in
 * it would let a tab close dispose a controller the panel still renders (and vice
 * versa). Keeping a separate owner also keeps the side chat out of the main tab's
 * re-bind path, which is the single-tab invariant of §13.2.
 *
 * A controller survives tab switches and a collapsed panel, so an in-flight turn
 * keeps running; [close] is the only path that tears one down, and it goes through
 * the same "detach, then dispose once idle" rule the main chat uses so a response
 * tail is still persisted.
 */
internal class SideChatControllers(private val project: Project) : Disposable {
    private val controllers = LinkedHashMap<String, SessionController>()
    private var disposed = false

    /** EDT-only, like every other controller lifecycle call in the plugin. */
    fun acquire(sessionId: String, inheritedMessages: Int?): SessionController {
        controllers[sessionId]?.let {
            it.start()
            it.markAttached()
            if (it.canReloadForReattachment()) {
                ApplicationManager.getApplication().executeOnPooledThread { it.reloadForReattachment() }
            }
            return it
        }
        val created = SessionController(
            sessionId,
            project.getService(AcpClientService::class.java),
            SessionModelStore.getInstance(project),
            null,
            project,
            inheritedMessages,
        ) { }
        controllers[sessionId] = created
        created.start()
        created.markAttached()
        return created
    }

    /** The tab stopped rendering this conversation; the turn itself keeps going. */
    fun detach(sessionId: String) {
        controllers[sessionId]?.markDetached { }
    }

    /** Live controller of an open side chat, for panels owned by it. */
    fun controller(sessionId: String?): SessionController? = sessionId?.let { controllers[it] }

    /**
     * Closing the tab: stop the turn and release the controller (§13.3).
     * [cancel] offloads `session/cancel` like the main chat's stop button does:
     * the ACP cancel blocks, and the controller's listeners are gone by the
     * time it lands, so nothing needs to observe the cancel's echo.
     */
    fun close(sessionId: String) {
        val controller = controllers.remove(sessionId) ?: return
        ApplicationManager.getApplication().executeOnPooledThread {
            runCatching { project.getService(AcpClientService::class.java).cancelSession(sessionId) }
        }
        controller.markDetached { }
        controller.dispose()
    }

    override fun dispose() {
        if (disposed) return
        disposed = true
        // Switching the main session tears the side chats down exactly like
        // closing their tab: a running turn must be cancelled, not left alive
        // with nobody listening to it (§13.3).
        controllers.keys.toList().forEach { runCatching { close(it) } }
    }
}
