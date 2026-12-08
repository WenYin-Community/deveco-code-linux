package org.deveco.code.session.editor

import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.impl.EditorWindow
import com.intellij.openapi.fileEditor.impl.EditorWindowHolder
import com.intellij.openapi.fileEditor.impl.FileEditorManagerImpl
import com.intellij.openapi.fileEditor.impl.FileEditorOpenOptions
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.WindowManager
import java.awt.Component
import javax.swing.SwingUtilities

/**
 * EditorWindow owning an editor's Swing component: the platform wraps every editor in an
 * EditorWindowHolder (its tabbed container), so the first such ancestor is its window.
 */
internal fun editorWindowOf(editor: FileEditor): EditorWindow? {
    var component: Component? = editor.component
    while (component != null) {
        if (component is EditorWindowHolder) return component.editorWindow
        component = component.parent
    }
    return null
}

/**
 * Window hosting [editor]: its Swing ancestry while its tab is selected, otherwise the window
 * that still lists its file. The platform detaches the component of a background tab, so the
 * ancestry alone reports "no window" for every tab that is not in front. The search covers
 * every splitters of the manager — including the floating editor containers of dragged-out
 * tabs — because a background tab can live outside the currently focused splitters.
 */
internal fun windowOf(project: Project, editor: FileEditor): EditorWindow? {
    editorWindowOf(editor)?.let { return it }
    val manager = FileEditorManager.getInstance(project) as? FileEditorManagerImpl ?: return null
    return manager.getAllSplitters().asSequence()
        .flatMap { it.windows() }
        .firstOrNull { it.getComposite(editor.file) != null }
}

/**
 * Whether [editor] currently lives in a platform-detached editor window rather
 * than the project's main editor area. A null result means the editor is still
 * being mounted or the host cannot be classified yet; callers keep their previous
 * layout until it resolves.
 *
 * The manager cannot be the criterion: the platform builds a dragged-out editor
 * window through DockableEditorContainerFactory with the project's one and only
 * FileEditorManagerImpl, so `window.manager` always equals the project manager.
 * A floating editor container has its own EditorsSplitters whose `isFloating()`
 * is true; the owning frame is used as the fallback signal while the component
 * is attached but not resolvable through the manager yet.
 */
internal fun isInDetachedEditorWindow(project: Project, editor: FileEditor): Boolean? {
    val window = windowOf(project, editor)
    if (window != null) return window.owner.isFloating
    val owner = SwingUtilities.getWindowAncestor(editor.component) ?: return null
    val mainFrame = WindowManager.getInstance().getFrame(project) ?: return null
    return owner !== mainFrame
}

/**
 * Opens the chat as the first tab of the leftmost editor group, so a split view still
 * shows it in the group read first instead of the one that happens to hold focus.
 * [window] hosts a session list (a detached editor window): reopening the chat there
 * keeps the list alive — opening it in the main frame would empty and auto-close the
 * detached window, stranding its session list.
 */
internal fun placeChatTabFirst(
    project: Project,
    file: SessionVirtualFile,
    focusEditor: Boolean,
    window: EditorWindow? = null,
) {
    val manager = FileEditorManager.getInstance(project) as? FileEditorManagerImpl ?: return
    val target = window ?: leftmostWindow(manager)
    // A null window opens in the focused group, which is the best fallback available.
    // waitForCompositeOpen = false: with the platform default (true) openFile blocks the EDT
    // in a nested event pump (runBlocking + IdeEventQueue.pumpEventsForHierarchy) until the
    // async editor-loading job finishes, freezing the UI for as long as cold provider
    // resolution plus the chat panel's first composition take — with the composition itself
    // running inside that pump. false takes the platform's async branch instead: the tab and
    // its skeleton composite are still placed synchronously, the editor materializes on its
    // own, and an empty composite is auto-closed by scheduleCloseIfEmpty.
    manager.openFile(
        file,
        target,
        FileEditorOpenOptions(index = 0, requestFocus = focusEditor, waitForCompositeOpen = false),
    )
}

// Neither the Swing tree nor the creation order of the editor groups matches their visual
// order once the area is split, so "leftmost" is decided by the screen position of each
// group's tab container: smallest x wins, ties go to the smaller y (a vertical split).
private fun leftmostWindow(manager: FileEditorManagerImpl): EditorWindow? {
    val windows = manager.splitters.getWindows()
    val visible = windows.filter { it.isShowing }
    // Nothing is laid out yet (project opening); locationOnScreen throws for a component
    // that is not showing, so fall back to the creation order.
    if (visible.isEmpty()) return windows.firstOrNull()
    return visible.minByOrNull { it.tabOrigin() }
}

private fun EditorWindow.tabOrigin(): Long = with(tabbedPane.component.locationOnScreen) {
    // Tab containers of different groups never share x, so x dominates; y breaks a tie.
    x.toLong() * 100_000 + y
}

/**
 * Selects the chat tab where it already lives. The chat is a single tab, so a caller that
 * found an open editor must reveal that editor's group instead of opening a copy in the
 * focused split. The tab's own window is used because a dragged-out chat lives in a
 * floating editor container with its own EditorsSplitters, even though the whole
 * project shares a single FileEditorManagerImpl.
 */
internal fun revealChatTab(project: Project, file: SessionVirtualFile, editor: FileEditor, focusEditor: Boolean) {
    val window = windowOf(project, editor)
    if (window == null) {
        // The tab exists but belongs to a window we cannot reach (a dock window whose manager
        // is not the project's). Opening a copy in the main frame would create a second chat tab.
        Logger.getInstance("SessionEditorWindow").warn("chat-tab: no window for the chat editor, leaving the tab as is")
        return
    }
    // A background session switch re-binds the already-selected single chat tab. Reopening that
    // tab mutates EditorTabs while it is painting and has triggered "No such child" EDT errors.
    if (!focusEditor && file in FileEditorManager.getInstance(project).selectedFiles) return
    // waitForCompositeOpen = false for the same reason as placeChatTabFirst: revealing an
    // editor whose composite is still applying must not park the EDT in the blocking pump.
    window.manager.openFile(
        file,
        window,
        FileEditorOpenOptions(requestFocus = focusEditor, waitForCompositeOpen = false),
    )
}
