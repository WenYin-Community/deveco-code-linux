package org.deveco.code.skill.market

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.AcpClientService
import org.deveco.code.acp.DevEcoHttpApi
import org.deveco.code.skill.SkillStore
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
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

    /**
     * One gate per project session, keyed by the project path; the entry is
     * dropped when the project is disposed, so a reopened project whose
     * marker never landed (transient failure) gets a fresh future and re-runs.
     */
    private val states = ConcurrentHashMap<String, ProjectSkillMigrationState>()

    private fun stateOf(project: Project): ProjectSkillMigrationState? = if (project.isDisposed) {
        null
    } else {
        runCatching {
            val projectKey = project.basePath ?: project.name
            states.computeIfAbsent(projectKey) { key ->
                Disposer.register(project, Disposable { states.remove(key) })
                ProjectSkillMigrationState(ProjectSkillMigrationRegistry.getInstance(), key)
            }
        }.getOrNull()
    }

    /**
     * The migration pass, run at most once per project lifetime; [future] is
     * settled in `finally` on every path (completion ≠ success — marker tracks it).
     */
    private fun runMigration(project: Project, state: ProjectSkillMigrationState, future: CompletableFuture<Unit>) {
        try {
            if (project.isDisposed || state.isMigrated()) return
            val base = project.basePath
            if (base == null) {
                state.markMigrated()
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
            val sources = buildSources(paths, base)
            if (sources.isEmpty()) {
                state.markMigrated()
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
            state.markMigrated()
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

    /**
     * Legacy skill sources for [base]: the backend's projectConfig, plus the
     * worktree-based location only while the project IS the worktree root (its
     * skills then equal the migration target already and resolve to a same-dir
     * skip). A repository-root `.deveco/skills` is the shared discovery location:
     * when a subdirectory is open it must stay in place — every project in the
     * repo keeps finding it by walking up to the worktree root.
     *
     * Known limitation: clones of the same remote share one backend projectConfig
     * (the projectID hashes the git remote), so the first clone to migrate moves the
     * shared skills into its own repository; siblings pick them up through git.
     */
    internal fun buildSources(paths: DevEcoHttpApi.CodePaths, base: String): List<Path> = buildList {
        paths.projectConfig?.let { add(Path.of(it).resolve("skills")) }
        paths.worktree?.let { worktree ->
            if (ProjectSkillMigrator.isSameDirectory(Path.of(worktree), Path.of(base))) {
                add(Path.of(worktree).resolve(".deveco").resolve("skills"))
            }
        }
    }.filter { Files.isDirectory(it) }

    private fun refreshAfterSettled(project: Project, service: AcpClientService) {
        runCatching { service.refreshInstanceConfig() }
            .onFailure { LOG.warn("Skill instance refresh failed after project skill migration", it) }
        runCatching { SkillStore.notifyChanged(project) }
            .onFailure { LOG.warn("Skill store refresh failed after project skill migration", it) }
    }

    /** One-shot completion balloon; fires when anything was moved or backed up. */
    private fun notifyMigrated(project: Project, report: ProjectSkillMigrator.MigrationReport) {
        val moved = report.items.count {
            it.outcome == ProjectSkillMigrator.MigrationOutcome.MOVED ||
                it.outcome == ProjectSkillMigrator.MigrationOutcome.MOVED_RENAMED
        }
        val backedUp = report.items.count { it.outcome == ProjectSkillMigrator.MigrationOutcome.SKIPPED_SYMLINK }
        if (moved == 0 && backedUp == 0) return
        val body = MyMessageBundle.message("skill.migration.done.body", moved) +
            (if (backedUp > 0) " " + MyMessageBundle.message("skill.migration.done.backedup", backedUp) else "") +
            (if (report.reportFile != null) " " + MyMessageBundle.message("skill.migration.done.report") else "")
        notify(project, MyMessageBundle.message("skill.migration.done.title"), body, NotificationType.INFORMATION)
    }

    /** Failure balloon at most once per project; the retries themselves stay silent. */
    private fun notifyFailedOnce(project: Project, state: ProjectSkillMigrationState) {
        if (!state.claimFailureNotification()) return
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

/**
 * Machine-local persisted markers for [ProjectSkillMigration], keyed by project path.
 *
 * The migration fact derives from per-IDE data (the backend derives its projectConfig
 * under `PathManager.getConfigPath()`), so the marker must never travel with a project
 * through VCS or IDE settings sync: storage stays at the application level with
 * roaming disabled, never under a project's `.idea/`.
 */
@State(
    name = "DevEcoProjectSkillMigration",
    storages = [Storage("deveco-skill-migration.xml", roamingType = RoamingType.DISABLED)],
)
internal class ProjectSkillMigrationRegistry : PersistentStateComponent<ProjectSkillMigrationRegistry.Persistent> {
    internal class Persistent {
        var migratedProjects: MutableMap<String, Boolean> = java.util.concurrent.ConcurrentHashMap()
        var failureNotifiedProjects: MutableMap<String, Boolean> = java.util.concurrent.ConcurrentHashMap()
    }

    private var state = Persistent()

    fun isMigrated(projectKey: String): Boolean = synchronized(state) { state.migratedProjects[projectKey] == true }

    fun markMigrated(projectKey: String) {
        synchronized(state) { state.migratedProjects[projectKey] = true }
    }

    /** Test-and-set: true only for the first caller, driving the once-per-project failure balloon. */
    fun claimFailureNotification(projectKey: String): Boolean = synchronized(state) {
        if (state.failureNotifiedProjects[projectKey] == true) return false
        state.failureNotifiedProjects[projectKey] = true
        true
    }

    override fun getState(): Persistent = state

    override fun loadState(loaded: Persistent) {
        state = loaded
    }

    companion object {
        fun getInstance(): ProjectSkillMigrationRegistry =
            ApplicationManager.getApplication().getService(ProjectSkillMigrationRegistry::class.java)
    }
}

/**
 * Per-project runtime gate for [ProjectSkillMigration]; persisted markers live in
 * [ProjectSkillMigrationRegistry]. Lives for one project session — a closed and
 * reopened project gets a fresh future and re-runs if the marker never landed.
 */
internal class ProjectSkillMigrationState(
    private val registry: ProjectSkillMigrationRegistry,
    private val projectKey: String,
) {
    private var migrationFuture: CompletableFuture<Unit>? = null

    fun isMigrated(): Boolean = registry.isMigrated(projectKey)

    fun markMigrated() = registry.markMigrated(projectKey)

    fun claimFailureNotification(): Boolean = registry.claimFailureNotification(projectKey)

    /** True when nothing is left to wait for: migrated, or the attempt settled (even failed). */
    fun isSettled(): Boolean = synchronized(this) {
        isMigrated() || migrationFuture?.isDone == true
    }

    /**
     * Get-or-create: the marker short-circuits, the first caller's [runner]
     * starts the work (settling on every path), later callers join the future.
     */
    fun migrationFuture(runner: (CompletableFuture<Unit>) -> Unit): CompletableFuture<Unit> = synchronized(this) {
        if (isMigrated()) return COMPLETED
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

    companion object {
        private val COMPLETED: CompletableFuture<Unit> = CompletableFuture.completedFuture(Unit)
    }
}
