package org.deveco.code.action

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.Presentation
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import org.deveco.code.session.model.ProfilerJumpLink

/**
 * Opens a `deveco-studio://profiler?...` link by invoking the Profiler
 * navigation action with the whole URL. The plugin owns no query parsing: the
 * Profiler action decides which lane to select.
 */
internal object ProfilerJump {
    private const val URL_KEY = "url"

    private val log = Logger.getInstance(ProfilerJump::class.java)

    fun open(project: Project, raw: String): Boolean {
        val target = ProfilerJumpLink.parse(raw) ?: return false
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            dispatch(project, target)
        }
        return true
    }

    private fun dispatch(project: Project, target: ProfilerJumpLink.Target) {
        val action = ActionManager.getInstance().getAction(ProfilerJumpLink.ACTION_ID)
        if (action == null) {
            log.info("Profiler action ${ProfilerJumpLink.ACTION_ID} is not registered; profiler link ignored")
            return
        }
        val context = SimpleDataContext.getSimpleContext(
            mapOf(
                CommonDataKeys.PROJECT.name to project,
                URL_KEY to target.url,
            ),
            null,
        )
        @Suppress("DEPRECATION")
        action.actionPerformed(AnActionEvent.createFromDataContext(ActionPlaces.UNKNOWN, Presentation(), context))
    }
}
