package org.deveco.code.toolwindow

import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.impl.content.ToolWindowContentUi
import org.deveco.code.DevEcoIcons
import org.deveco.code.action.OpenGlobalSearchAction
import org.deveco.code.settings.ToolImprovementConsentMigrator

class DevEcoToolWindowFactory :
    ToolWindowFactory,
    DumbAware {
    override fun shouldBeAvailable(project: Project): Boolean = true

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        DevEcoIcons.preloadFirstScreen()
        ToolImprovementConsentMigrator.migrateAsync()
        toolWindow.addDevEcoComposeTab(project)
        toolWindow.setTitleActions(listOf(OpenGlobalSearchAction()))
        toolWindow.installAnimatedHideAction()
        toolWindow.installAnchorMoveActivationRestore()
        toolWindow.component.putClientProperty(ToolWindowContentUi.DONT_HIDE_TOOLBAR_IN_HEADER, true)
        val content = toolWindow.contentManager.contents.firstOrNull() ?: return
        content.displayName = null
    }
}
