package org.deveco.code.skill.market

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.AcpClientService
import org.deveco.code.acp.DevEcoHttpApi
import org.deveco.code.skill.SkillStore
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * One-shot migration of legacy project-level skills into `<project-root>/.deveco/skills`,
 * triggered by connect and gated at the first prompt (bounded, fail-open).
 */
object ProjectSkillMigration {
    private val LOG = Logger.getInstance(ProjectSkillMigration::class.java)
    private const val NOTIFICATION_GROUP = "DevEco Code Migration"

    /** One bounded wait before the first prompt of a project; fail-open afterwards. */
    internal const val GATE_TIMEOUT_MS = 5_000L

    /** Backend path fetch retries — covers a crash/reconnect window right after connect. */
    private const val PATHS_ATTEMPTS = 3
    private const val PATHS_RETRY_DELAY_MS = 1_000L

    /** Starts (or joins) this project's one-shot migration; never blocks, never throws. */
    internal fun ensureStarted(project: Project) {
        val state = stateOf(project) ?: return
        runCatching { state.migrationFuture(kickOff(project, state)) }
            .onFailure { LOG.warn("Failed to start project skill migration", it) }
    }

    /** Cheap non-blocking check for the prompt fast path. */
    internal fun isSettled(project: Project): Boolean = stateOf(project)?.isSettled() ?: true

    /**
     * Blocks up to [GATE_TIMEOUT_MS] for the migration to settle, then releases
     * no matter what (chat availability outranks ordering); background threads only.
     */
    internal fun awaitBeforePrompt(project: Project) {
        val state = stateOf(project) ?: return
        if (state.isSettled()) return
        val service = runCatching { project.getService(AcpClientService::class.java) }.getOrNull() ?: return
        // Without a live connection the prompt itself is about to fail; no wait.
        if (!service.isConnected()) return
        try {
            state.migrationFuture(kickOff(project, state)).get(GATE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            LOG.info("Skill migration gate released before settlement (${e.javaClass.simpleName}); chat proceeds")
        }
    }

    private fun kickOff(project: Project, state: ProjectSkillMigrationState): (CompletableFuture<Unit>) -> Unit =
        { future ->
            ApplicationManager.getApplication().executeOnPooledThread { runMigration(project, state, future) }
        }

    private fun stateOf(project: Project): ProjectSkillMigrationState? =
        if (project.isDisposed) null else runCatching { ProjectSkillMigrationState.getInstance(project) }.getOrNull()

    /**
     * The migration pass, run at most once per project lifetime; [future] is
     * settled in `finally` on every path (completion ≠ success — marker tracks it).
     */
    private fun runMigration(project: Project, state: ProjectSkillMigrationState, future: CompletableFuture<Unit>) {
        try {
            if (project.isDisposed || state.isMigrated) return
            val base = project.basePath
            if (base == null) {
                state.isMigrated = true
                return
            }
            val service = project.getService(AcpClientService::class.java)
            // The backend owns the projectConfig derivation; fetch rather than
            // replicating its rules in the plugin and risking divergence.
            val paths = fetchPaths(service)
            if (paths == null) {
                // The backend died between connect() and here. Transient: settle
                // without the marker — it silently retries on the next project open.
                return
            }
            val target = Path.of(base, ".deveco", "skills")
            val sources = buildList {
                paths.projectConfig?.let { add(Path.of(it).resolve("skills")) }
                paths.worktree?.let { add(Path.of(it).resolve(".deveco").resolve("skills")) }
            }.filter { Files.isDirectory(it) }
            if (sources.isEmpty()) {
                state.isMigrated = true
                // Self-heal: a previous run may have moved the files but failed its
                // refresh; with nothing left to move, settle the backend cache now.
                refreshAfterSettled(project, service)
                return
            }
            val report = ProjectSkillMigrator.migrate(sources, target)
            reportOutcome(project, state, service, report)
        } catch (t: Throwable) {
            if (project.isDisposed) {
                LOG.debug("Project skill migration skipped a disposing project", t)
            } else {
                LOG.warn("Project skill migration failed; will retry on the next project open", t)
            }
        } finally {
            future.complete(Unit)
        }
    }

    /** Marks success / notifies failure, then lets the backend re-scan (logged, not fatal). */
    private fun reportOutcome(
        project: Project,
        state: ProjectSkillMigrationState,
        service: AcpClientService,
        report: ProjectSkillMigrator.MigrationReport,
    ) {
        if (report.allSucceeded) {
            state.isMigrated = true
            notifyMigrated(project, report)
        } else {
            notifyFailedOnce(project, state)
        }
        refreshAfterSettled(project, service)
    }

    private fun fetchPaths(service: AcpClientService): DevEcoHttpApi.CodePaths? {
        repeat(PATHS_ATTEMPTS) { attempt ->
            runCatching { service.skillPaths() }.getOrNull()?.let { return it }
            if (attempt < PATHS_ATTEMPTS - 1) Thread.sleep(PATHS_RETRY_DELAY_MS)
        }
        return null
    }

    private fun refreshAfterSettled(project: Project, service: AcpClientService) {
        runCatching { service.refreshInstanceConfig() }
            .onFailure { LOG.warn("Skill instance refresh failed after project skill migration", it) }
        runCatching { SkillStore.notifyChanged(project) }
            .onFailure { LOG.warn("Skill store refresh failed after project skill migration", it) }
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
        notify(project, MyMessageBundle.message("skill.migration.done.title"), body, NotificationType.INFORMATION)
    }

    /** Failure balloon at most once per project; the retries themselves stay silent. */
    private fun notifyFailedOnce(project: Project, state: ProjectSkillMigrationState) {
        synchronized(state) {
            if (state.failureNotified) return
            state.failureNotified = true
        }
        notify(
            project,
            MyMessageBundle.message("skill.migration.failed.title"),
            MyMessageBundle.message("skill.migration.failed.body"),
            NotificationType.WARNING,
        )
    }

    private fun notify(project: Project, title: String, body: String, type: NotificationType) {
        runCatching {
            NotificationGroupManager.getInstance()
                .getNotificationGroup(NOTIFICATION_GROUP)
                .createNotification(title, body, type)
                .notify(project)
        }.onFailure { LOG.warn("Skill migration notification failed", it) }
    }
}

/** Per-project one-shot marker and runtime future holder for [ProjectSkillMigration]. */
@State(name = "DevEcoProjectSkillMigration", storages = [Storage("deveco-skill-migration.xml")])
class ProjectSkillMigrationState : PersistentStateComponent<ProjectSkillMigrationState> {
    var isMigrated: Boolean = false

    /** Failure balloon shown at most once per project (persisted). */
    var failureNotified: Boolean = false

    /**
     * Runtime-only future (no bean accessor, so the XML serializer never persists
     * it); a closed and reopened project gets a fresh future and re-runs.
     */
    private var migrationFuture: CompletableFuture<Unit>? = null

    /** True when nothing is left to wait for: migrated, or the attempt settled (even failed). */
    fun isSettled(): Boolean = synchronized(this) {
        isMigrated || migrationFuture?.isDone == true
    }

    /**
     * Get-or-create: the marker short-circuits, the first caller's [runner]
     * starts the work (settling on every path), later callers join the future.
     */
    fun migrationFuture(runner: (CompletableFuture<Unit>) -> Unit): CompletableFuture<Unit> = synchronized(this) {
        if (isMigrated) return COMPLETED
        migrationFuture?.let { return it }
        val created = CompletableFuture<Unit>()
        migrationFuture = created
        try {
            runner(created)
        } catch (t: Throwable) {
            // Scheduling itself failed (never expected); settle rather than hang the gate.
            created.complete(Unit)
            throw t
        }
        created
    }

    override fun getState(): ProjectSkillMigrationState = this

    override fun loadState(loaded: ProjectSkillMigrationState) {
        isMigrated = loaded.isMigrated
        failureNotified = loaded.failureNotified
    }

    companion object {
        private val COMPLETED: CompletableFuture<Unit> = CompletableFuture.completedFuture(Unit)

        fun getInstance(project: Project): ProjectSkillMigrationState =
            project.getService(ProjectSkillMigrationState::class.java)
    }
}
