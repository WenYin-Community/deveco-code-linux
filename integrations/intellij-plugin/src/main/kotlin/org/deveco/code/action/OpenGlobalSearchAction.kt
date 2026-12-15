package org.deveco.code.action

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAware
import org.deveco.code.MyMessageBundle
import org.deveco.code.search.GlobalSearchDialog

class OpenGlobalSearchAction :
    AnAction(),
    DumbAware {
    init {
        templatePresentation.icon = AllIcons.Actions.Search
        templatePresentation.text = MyMessageBundle.message("search.global.action")
        templatePresentation.description = MyMessageBundle.message("search.global.action.description")
    }

    override fun actionPerformed(event: AnActionEvent) {
        event.project?.let(GlobalSearchDialog::open)
    }

    override fun update(event: AnActionEvent) {
        event.presentation.text = MyMessageBundle.message("search.global.action")
        event.presentation.description = MyMessageBundle.message("search.global.action.description")
        event.presentation.isEnabledAndVisible = event.project != null
    }
}
