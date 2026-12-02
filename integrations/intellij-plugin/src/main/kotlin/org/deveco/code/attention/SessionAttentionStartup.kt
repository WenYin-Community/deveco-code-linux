package org.deveco.code.attention

import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity

/** Instantiates the notifier when a project opens, so it is listening before the first prompt. */
class SessionAttentionStartup : ProjectActivity {
    override suspend fun execute(project: Project) {
        project.getService(SessionAttentionService::class.java)
    }
}
