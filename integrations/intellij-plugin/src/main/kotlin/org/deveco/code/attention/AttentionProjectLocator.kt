package org.deveco.code.attention

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import org.deveco.code.acp.SharedAcpBackend
import java.nio.file.Path

private val log = logger<AttentionProjectLocator>()

/**
 * Resolves the project that owns a notification target.
 *
 * The payload carries the project path when the notification was raised, which
 * is the cheapest and most reliable lookup while the IDE is running. The
 * session id is a second chance for cases where the path changed (for example
 * a project was reopened from another location).
 */
internal object AttentionProjectLocator {
    fun find(projectPath: String?, sessionId: String): Project? {
        val projects =
            runCatching { ProjectManager.getInstance().openProjects }
                .onFailure { log.warn("attention project lookup failed to read open projects", it) }
                .getOrElse { emptyArray() }
        log.info(
            "attention project lookup session=$sessionId projectPath=${shortPath(projectPath)} " +
                "openProjects=${projects.size}",
        )
        log.debug(
            "attention project lookup requested=$projectPath open=${projects.map { it.basePath }}",
        )
        if (!projectPath.isNullOrBlank()) {
            projects.firstOrNull { samePath(it.basePath, projectPath) }?.let {
                log.info("attention project lookup matched by path project=${it.name}")
                log.debug("attention project lookup matched path=${it.basePath}")
                return it
            }
            log.info("attention project lookup path did not match any open project")
        }
        val project =
            runCatching {
                ApplicationManager.getApplication()
                    .getService(SharedAcpBackend::class.java)
                    .projectForSession(sessionId)
            }.onFailure { log.warn("attention project lookup session route failed session=$sessionId", it) }
                .getOrNull()
        log.info("attention project lookup by session result=${project?.name ?: "none"}")
        log.debug("attention project lookup by session path=${project?.basePath}")
        return project
    }

    private fun samePath(left: String?, right: String): Boolean {
        if (left == null) return false
        return runCatching {
            Path.of(left).toAbsolutePath().normalize().toString()
                .equals(Path.of(right).toAbsolutePath().normalize().toString(), ignoreCase = true)
        }.getOrDefault(left.equals(right, ignoreCase = true))
    }
}
