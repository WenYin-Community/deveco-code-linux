package org.deveco.code.attention

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.IdeFocusManager
import com.intellij.openapi.wm.WindowManager
import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.AcpClientService
import org.deveco.code.action.DevEcoSessionActions
import org.deveco.code.session.SessionStorage
import org.deveco.code.session.editor.SessionEditorRegistry
import java.awt.Frame
import javax.swing.SwingUtilities

private val log = logger<AttentionNavigation>()

/**
 * Opens a session on behalf of a notification click.
 *
 * This is the navigation path used by the toast activation router, so every
 * body/button click reopens the session the same way.
 *
 * Two paths:
 * - a chat tab that is already open is rebound locally; no backend round-trip, so
 *   a recycled backend cannot swallow the click;
 * - otherwise the backend is woken (`connect`) and asked whether the session is
 *   still listed, because a notification can outlive its session.
 */
internal object AttentionNavigation {
    fun open(project: Project, sessionId: String, title: String? = null) {
        log.info(
            "attention navigation start session=$sessionId project=${project.name} " +
                "disposed=${project.isDisposed} titleChars=${title?.length ?: 0}",
        )
        log.debug("attention navigation project path=${project.basePath}")
        if (project.isDisposed) {
            log.warn("attention navigation ignored: project is disposed session=$sessionId")
            return
        }
        // A side chat lives in its owner's panel, not in the session list: the
        // list probe below would always miss it. Route to the owning tab first.
        val sideChats = org.deveco.code.session.panel.SideChatControllers.getInstance(project)
        val ownerId = sideChats.ownerOf(sessionId)
        if (ownerId != null) {
            ApplicationManager.getApplication().invokeLater {
                if (!revealSideChat(project, sessionId, ownerId)) {
                    log.warn("attention navigation ignored: side chat tab not found session=$sessionId")
                }
            }
            return
        }
        // Fast path: the chat tab is already open. Binding it is a local editor
        // operation; asking the backend first would fail whenever the shared
        // connection was recycled, even though the tab is right there.
        if (SessionEditorRegistry.getInstance(project).chatEditor() != null) {
            log.info("attention navigation reusing the open chat tab session=$sessionId")
            ApplicationManager.getApplication().invokeLater { openInIde(project, sessionId, title) }
            return
        }
        val acp = project.getService(AcpClientService::class.java)
        ApplicationManager.getApplication().executeOnPooledThread {
            val probe = runCatching {
                // The connection is lazy: a recycled backend must be woken before
                // listSessions can answer. Same pattern as the sidebar's jump path.
                acp.isConnected() || acp.connect()
                acp.listSessions().any { it.sessionId.value == sessionId }
            }
            probe.onFailure { log.warn("attention navigation session probe failed session=$sessionId", it) }
            val alive = probe.getOrDefault(false)
            log.info("attention navigation session=$sessionId alive=$alive")
            if (!alive) {
                log.warn("attention navigation ignored: session $sessionId is not available")
                return@executeOnPooledThread
            }
            ApplicationManager.getApplication().invokeLater { openInIde(project, sessionId, title) }
        }
    }

    /**
     * Reveals a side chat through its owning conversation: bind the chat tab to
     * the owner (the normal open path, so drafts/viewport persist), then activate
     * the side-chat tab that renders [sessionId]. EDT-only; false when the owner
     * no longer keeps a tab for it (deleted branch or closed tab).
     */
    internal fun revealSideChat(project: Project, sessionId: String, ownerId: String): Boolean {
        if (project.isDisposed) return false
        val store = project.getService(org.deveco.code.session.SessionViewStateStore::class.java)
        val ownerState = store.get(ownerId) ?: return false
        val tabId = ownerState.panel?.tabs?.firstOrNull { tab ->
            tab.type == org.deveco.code.session.panel.PanelTabType.SIDE_CHAT &&
                ownerState.panel?.tabState(tab.id)?.sideChatSessionId == sessionId
        }?.id ?: return false
        val title = project.getService(AcpClientService::class.java).sessionTitle(ownerId)
            ?: SessionStorage.customTitle(project, ownerId)
            ?: MyMessageBundle.message("attention.title")
        DevEcoSessionActions.forProject(project).ops.openSession(ownerId, title, focusEditor = true)
        val editor = SessionEditorRegistry.getInstance(project).editors()
            .firstOrNull { it.boundSession == ownerId } ?: return false
        editor.activateSideChatTab(tabId)
        val frame = WindowManager.getInstance().getIdeFrame(project) ?: return true
        val window = SwingUtilities.getWindowAncestor(frame.component)
        if (window is Frame && (window.extendedState and Frame.ICONIFIED) != 0) {
            window.extendedState = window.extendedState and Frame.ICONIFIED.inv()
        }
        window?.toFront()
        return true
    }

    /** Runs on the EDT. */
    private fun openInIde(project: Project, sessionId: String, title: String?) {
        if (project.isDisposed) {
            log.warn("attention navigation ignored on EDT: project disposed session=$sessionId")
            return
        }
        val resolvedTitle =
            title?.takeIf { it.isNotBlank() }
                ?: project.getService(AcpClientService::class.java).sessionTitle(sessionId)
                ?: SessionStorage.customTitle(project, sessionId)
                ?: MyMessageBundle.message("attention.title")
        log.info("attention navigation opening session=$sessionId titleChars=${resolvedTitle.length}")
        runCatching {
            DevEcoSessionActions.forProject(project)
                .ops
                .openSession(sessionId, resolvedTitle, focusEditor = true)
        }.onFailure {
            log.warn("attention navigation openSession failed session=$sessionId", it)
        }
        val frame = WindowManager.getInstance().getIdeFrame(project)
        if (frame == null) {
            log.warn("attention navigation has no IDE frame session=$sessionId")
            return
        }
        val window = SwingUtilities.getWindowAncestor(frame.component)
        // A minimized window is not restored by toFront() itself. Clear only the
        // ICONIFIED bit so a maximized frame keeps its maximized state.
        if (window is Frame) {
            val state = window.extendedState
            if ((state and Frame.ICONIFIED) != 0) {
                window.extendedState = state and Frame.ICONIFIED.inv()
            }
        }
        window?.toFront()
        IdeFocusManager.getGlobalInstance().requestFocus(frame.component, true)
        // Only non-content window facts reach INFO: the title can carry the file
        // name and, when the IDE shows full paths in the title, the project path.
        val iconified = window is Frame && (window.extendedState and Frame.ICONIFIED) != 0
        log.info(
            "attention navigation focus requested session=$sessionId " +
                "window=${window?.javaClass?.simpleName ?: "none"} " +
                "iconified=$iconified visible=${window?.isVisible ?: false}",
        )
    }
}
