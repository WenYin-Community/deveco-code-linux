package org.deveco.code.skill.market

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.AcpClientService
import org.deveco.code.skill.SkillStore
import java.nio.file.Files
import java.nio.file.Path

/**
 * Runs the legacy project-skill migration once per project after this plugin version's
 * upgrade (marker in `.idea`, see [ProjectSkillMigrationState]); pooled file work, no UI.
 */
class ProjectSkillMigrationActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        if (ProjectSkillMigrationState.getInstance(project).isMigrated) return
        ApplicationManager.getApplication().executeOnPooledThread { runMigration(project) }
    }

    private fun runMigration(project: Project) {
        try {
            migrate(project)
        } catch (e: Exception) {
            // Never disturb the user at startup; retry-on-next-open covers transient failures.
            LOG.warn("Project skill migration failed; will retry on the next project open", e)
        }
    }

    private fun migrate(project: Project) {
        val base = project.basePath ?: return
        val target = Path.of(base, ".deveco", "skills")
        val paths = runCatching {
            project.getService(AcpClientService::class.java).skillPaths()
        }.getOrNull()
        // Without the backend's /path the projectConfig source is unknown — retry on the next startup.
        if (paths == null) return
        val sources = buildList {
            paths.projectConfig?.let { add(Path.of(it).resolve("skills")) }
            paths.worktree?.let { add(Path.of(it).resolve(".deveco").resolve("skills")) }
        }.filter { Files.isDirectory(it) }
        if (sources.isEmpty()) {
            ProjectSkillMigrationState.getInstance(project).isMigrated = true
            return
        }
        val report = ProjectSkillMigrator.migrate(sources, target)
        if (report.allSucceeded) {
            ProjectSkillMigrationState.getInstance(project).isMigrated = true
            notifyMigrated(project, report)
        }
        // Let the backend re-scan so the moved skills' scope settles.
        runCatching { project.getService(AcpClientService::class.java).refreshInstanceConfig() }
            .onFailure { LOG.warn("Skill instance refresh failed after project skill migration", it) }
        SkillStore.notifyChanged(project)
    }

    /** One-shot completion balloon; only when something actually moved (marker guarantees once). */
    private fun notifyMigrated(project: Project, report: ProjectSkillMigrator.MigrationReport) {
        val moved = report.items.count {
            it.outcome == ProjectSkillMigrator.MigrationOutcome.MOVED ||
                it.outcome == ProjectSkillMigrator.MigrationOutcome.MOVED_RENAMED
        }
        if (moved == 0) return
        val body = MyMessageBundle.message("skill.migration.done.body", moved) +
            if (report.reportFile != null) " " + MyMessageBundle.message("skill.migration.done.report") else ""
        runCatching {
            NotificationGroupManager.getInstance()
                .getNotificationGroup(NOTIFICATION_GROUP)
                .createNotification(
                    MyMessageBundle.message("skill.migration.done.title"),
                    body,
                    NotificationType.INFORMATION,
                )
                .notify(project)
        }.onFailure { LOG.warn("Skill migration completion notification failed", it) }
    }

    private companion object {
        val LOG = Logger.getInstance(ProjectSkillMigrationActivity::class.java)
        private const val NOTIFICATION_GROUP = "DevEco Code Migration"
    }
}

/** Per-project one-shot marker for [ProjectSkillMigrationActivity]. */
@State(name = "DevEcoProjectSkillMigration", storages = [Storage("deveco-skill-migration.xml")])
class ProjectSkillMigrationState : PersistentStateComponent<ProjectSkillMigrationState> {
    var isMigrated: Boolean = false

    override fun getState(): ProjectSkillMigrationState = this

    override fun loadState(loaded: ProjectSkillMigrationState) {
        isMigrated = loaded.isMigrated
    }

    companion object {
        fun getInstance(project: Project): ProjectSkillMigrationState =
            project.getService(ProjectSkillMigrationState::class.java)
    }
}
