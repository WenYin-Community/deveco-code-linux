package org.deveco.code.session.editor

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowManager

/**
 * Tracks the live chat editors of a project. The chat is a single tab, but splitting the
 * editor area or docking the chat makes the platform open a second editor for the same
 * file; the registry spots that second editor the moment it is constructed, without
 * depending on which file editor manager (main frame, dock window) created it.
 */
@Service(Service.Level.PROJECT)
class SessionEditorRegistry(private val project: Project) {
    private val live = LinkedHashSet<SessionFileEditor>()
    private val detached = LinkedHashSet<SessionFileEditor>()
    private var mainWindowWasVisible = false

    /** Returns true when [editor] is a clone and another chat editor is already open. */
    @Synchronized
    fun register(editor: SessionFileEditor): Boolean {
        // Moving a tab between windows can build a replacement without disposing the
        // predecessor; a dropped editor can never come back, so forget it here.
        live.removeIf { !it.isValid }
        val clone = live.isNotEmpty()
        live.add(editor)
        return clone
    }

    @Synchronized
    fun unregister(editor: SessionFileEditor) {
        live.remove(editor)
        detached.remove(editor)
        syncMainWindowAvailability()
    }

    /** Marks the editor's current host; the main window entry follows the detached state. */
    @Synchronized
    fun setDetached(editor: SessionFileEditor, isDetached: Boolean) {
        val changed = if (isDetached) detached.add(editor) else detached.remove(editor)
        if (changed) syncMainWindowAvailability()
    }

    /** Live chat editors, oldest first, without editors the platform already dropped. */
    @Synchronized
    fun editors(): List<SessionFileEditor> = live.filter { it.isValid }

    /**
     * The live chat editor; the chat is open whenever this is non-null. It does not require a
     * resolvable window: the component of a background tab is detached from the tabbed pane.
     */
    fun chatEditor(): SessionFileEditor? = editors().lastOrNull()

    /** The live chat editor that can be revealed, i.e. one that still belongs to a window. */
    fun attachedChatEditor(): SessionFileEditor? =
        SessionTabPolicy.revealTarget(editors()) { windowOf(project, it) != null }

    /** True while a chat editor still belongs to a window; a real close removes it from the window. */
    fun hasAttachedEditor(): Boolean = editors().any { windowOf(project, it) != null }

    /** A live chat editor hosted by a floating (dragged-out) editor window. */
    fun detachedChatEditor(): SessionFileEditor? =
        editors().lastOrNull { windowOf(project, it)?.owner?.isFloating == true }

    /** Chat editors other than [editor]; the newest one takes the chat over from them. */
    @Synchronized
    fun others(editor: SessionFileEditor): List<SessionFileEditor> = live.filter { it !== editor && it.isValid }

    init {
        // isAvailable = false is persisted with the tool window layout. A detached
        // window that dies with a crash (or an IDE exit while detached) would leave
        // the entry hidden forever; a fresh project open recomputes it from the
        // (still empty) detached set. Recomputing through the same call a drag-out
        // uses keeps the two orders equivalent — a plain `isAvailable = true` here
        // could land after setDetached and un-hide a window that really is detached.
        syncMainWindowAvailability()
    }

    /**
     * A dragged-out editor already owns the complete session list on the same
     * side as the tool window anchor, so the main tool window is unavailable
     * until the tab docks again. Covers the whole native out-of-main-frame
     * editor window rather than the tab.
     */
    private fun syncMainWindowAvailability() {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            val hide = synchronized(this) { detached.isNotEmpty() }
            val toolWindow = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID) ?: return@invokeLater
            if (hide) {
                if (toolWindow.isAvailable) mainWindowWasVisible = toolWindow.isVisible
                toolWindow.hide(null)
                toolWindow.isAvailable = false
            } else {
                toolWindow.isAvailable = true
                if (mainWindowWasVisible) toolWindow.activate(null, true, false)
                mainWindowWasVisible = false
            }
        }
    }
    companion object {
        const val TOOL_WINDOW_ID = "DevEco Code"

        fun getInstance(project: Project): SessionEditorRegistry = project.getService(SessionEditorRegistry::class.java)
    }
}
