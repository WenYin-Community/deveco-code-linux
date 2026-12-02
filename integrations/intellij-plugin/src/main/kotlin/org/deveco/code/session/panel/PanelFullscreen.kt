package org.deveco.code.session.panel

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowManager

/**
 * Full-view layout (§7.6): the panel takes the conversation area
 * plus the right-hand history tool window; the left project tree stays. Hiding
 * the "DevEco Code" tool window lets the editor area expand into its space, and
 * the splitter animation collapses the conversation half. Exiting reverses both
 * steps and restores the tool window only if it was visible before.
 */
internal class PanelFullscreen(private val project: Project) {
    private var historyWasVisible = false
    private var applied = false

    fun enter() {
        if (applied || project.isDisposed) return
        val window = ToolWindowManager.getInstance(project).getToolWindow(HISTORY_TOOL_WINDOW_ID)
        historyWasVisible = window?.isVisible == true
        applied = true
        if (historyWasVisible) window?.hide()
    }

    fun exit() {
        if (!applied) return
        applied = false
        if (!historyWasVisible || project.isDisposed) return
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            ToolWindowManager.getInstance(project).getToolWindow(HISTORY_TOOL_WINDOW_ID)?.show()
        }
    }

    companion object {
        const val HISTORY_TOOL_WINDOW_ID = "DevEco Code"
    }
}
