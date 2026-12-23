package org.deveco.code.skill.market

import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.AcpClientService
import org.deveco.code.acp.DevEcoHttpApi
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * Marketplace orchestration: catalog loading, three-state, install/update/delete scheduling.
 * Blocking (pooled only) except [statusOf]/[hasInstalledDir], which are EDT-safe lookups.
 */
object SkillMarketManager {
    private val log = Logger.getInstance(SkillMarketManager::class.java)

    // Session-level caches, written only from pooled threads.
    @Volatile
    private var tagIds: Map<String, String> = emptyMap()

    @Volatile
    private var skillsRoot: Path? = null

    /** Names of skill directories currently under the global skills root. */
    @Volatile
    private var installedDirs: Set<String> = emptySet()

    /** CLI-managed built-in skill names (deny-list for install/delete). */
    @Volatile
    private var builtinNames: Set<String> = emptySet()

    /** Test seam: overrides the registry lookup used by [statusOf]. */
    internal var stateServiceForTest: SkillMarketStateService? = null

    /** Test seam: overrides the builtin deny-list used by [isBuiltinSkill]. */
    internal var builtinNamesForTest: Set<String>? = null

    private fun stateService(): SkillMarketStateService = stateServiceForTest ?: SkillMarketStateService.getInstance()

    private fun activeBuiltinNames(): Set<String> = builtinNamesForTest ?: builtinNames

    /** True when [enName] is a CLI-managed built-in (denied for install/delete). */
    fun isBuiltinSkill(enName: String): Boolean = activeBuiltinNames().contains(enName)

    /** deveco-cli parity: built-ins are CLI-managed — the market must not add/overwrite/remove them. */
    internal fun builtinGuard(enName: String): SkillOpResult.Failure? = if (isBuiltinSkill(enName)) {
        SkillOpResult.Failure(
            enName,
            SkillOpError.BUILTIN_CONFLICT,
            MyMessageBundle.message("skill.market.error.builtin", enName),
        )
    } else {
        null
    }

    /** Loads and caches the HMOS/DevEco tag ids (once per session). */
    fun ensureTags() {
        if (tagIds.isNotEmpty()) return
        tagIds = SkillMarketClient.fetchSkillTags().associate { it.name to it.id }
    }

    /** One merged catalog page; ALL/UPDATABLE fetch both tags and merge by id (multi-tag semantics unverified). */
    fun loadCatalog(query: MarketQuery): MarketPage {
        ensureTags()
        if (query.pageNum > SkillMarketConfig.MAX_PAGES_PER_TAG) return MarketPage(emptyList(), false)
        val ids = when (query.filter) {
            MarketTagFilter.HMOS -> tagId("HMOS")
            MarketTagFilter.DEVECO -> tagId("DevEco")
            MarketTagFilter.ALL, MarketTagFilter.UPDATABLE -> tagId("HMOS") + tagId("DevEco")
        }.ifEmpty { throw SkillMarketClientException("No marketplace tags available") }
        val keyword = query.keyword.trim().take(SkillMarketConfig.KEYWORD_MAX_LEN).ifBlank { null }
        var firstError: Exception? = null
        val merged = LinkedHashMap<String, MarketSkill>()
        var hasMore = false
        for (id in ids) {
            try {
                val page = SkillMarketClient.querySkills(id, keyword, query.pageNum)
                if (page.hasMore) hasMore = true
                for (skill in page.skills) merged.putIfAbsent(skill.id, skill)
            } catch (e: Exception) {
                firstError = firstError ?: e
                log.warn("Skill marketplace page fetch failed for tag $id (page ${query.pageNum})", e)
            }
        }
        // All tags failing means the page failed; a single tag failing is tolerated (logged above).
        if (merged.isEmpty() && firstError != null) throw firstError
        return MarketPage(merged.values.toList(), hasMore)
    }

    /** Three-state from the registry record vs latest version; a missing version never reports an update. */
    fun statusOf(enName: String, latestVersion: String?): SkillMarketStatus {
        val record = stateService().recordOf(enName) ?: return SkillMarketStatus.INSTALLABLE
        return when {
            latestVersion.isNullOrBlank() -> SkillMarketStatus.INSTALLED
            record.version.isNotBlank() && record.version != latestVersion -> SkillMarketStatus.UPDATABLE
            else -> SkillMarketStatus.INSTALLED
        }
    }

    /** Whether an unregistered skill directory of this name exists (overwrite-confirm path). */
    fun hasInstalledDir(enName: String): Boolean = installedDirs.contains(enName)

    /** Resolves the skills root, snapshots installed dir names, reconciles orphans; never connects. */
    fun refreshLocalState(project: Project) {
        try {
            // Deny-list snapshot: CLI-managed built-ins (deveco-cli parity —
            // the market must not add/overwrite/remove them).
            val service = project.getService(AcpClientService::class.java)
            val entries = runCatching { service.skillEntries() }.getOrElse { emptyList() }
            builtinNames = entries
                .filter { it.bundled || it.scope == DevEcoHttpApi.SkillScope.BUILTIN }
                .map { it.name }
                .toSet()
            val root = resolveSkillsRoot(project, connect = false)
            if (root == null) return
            skillsRoot = root
            val names = mutableSetOf<String>()
            if (Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
                Files.list(root).use { stream ->
                    stream.filter {
                        Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS)
                    }.forEach { names.add(it.fileName.toString()) }
                }
            }
            installedDirs = names
            reconcileRecords(names)
        } catch (e: Exception) {
            log.warn("Skill market local-state refresh failed; keeping the last snapshot", e)
        }
    }

    /** In-flight install/delete guard shared by every UI path; released in finally. */
    private val runningOps: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Installs or updates [skill] (immediate effect, never deferred to Apply). */
    fun installOrUpdate(project: Project, skill: MarketSkill): SkillOpResult {
        if (!runningOps.add(skill.enName)) {
            return SkillOpResult.Failure(
                skill.enName,
                SkillOpError.IN_PROGRESS,
                MyMessageBundle.message("skill.market.error.inProgress"),
            )
        }
        try {
            return installOrUpdateInternal(project, skill)
        } finally {
            runningOps.remove(skill.enName)
        }
    }

    private fun installOrUpdateInternal(project: Project, skill: MarketSkill): SkillOpResult {
        builtinGuard(skill.enName)?.let { return it }
        val root = try {
            resolveSkillsRoot(project, connect = true)
        } catch (e: Exception) {
            log.warn("Skill marketplace install could not resolve the skills root", e)
            null
        } ?: return SkillOpResult.Failure(
            skill.enName,
            SkillOpError.NOT_CONNECTED,
            MyMessageBundle.message("skill.market.error.notConnected"),
        )
        skillsRoot = root
        val recorded = stateService().recordOf(skill.enName) != null
        // Unregistered same-name directories were confirmed with the user in
        // the UI before this call; updates replace by definition.
        val replace = recorded || Files.isDirectory(root.resolve(skill.enName), LinkOption.NOFOLLOW_LINKS)
        return try {
            val installed = SkillMarketInstaller.install(skill, root, replace)
            SkillMarketInstaller.refreshBackends()
            SkillOpResult.Success(skill.enName, installed.version, installed.skillDir.toString())
        } catch (e: SkillMarketInstaller.SkillMarketInstallException) {
            failureOf(skill.enName, e.kind, e.message)
        } catch (e: Exception) {
            log.warn("Skill marketplace install failed for '${skill.enName}'", e)
            failureOf(skill.enName, SkillOpError.IO, e.message ?: e.javaClass.simpleName)
        } finally {
            refreshLocalState(project)
        }
    }

    /** Deletes an installed marketplace skill (confirm dialog handled by the UI). */
    fun removeSkill(project: Project, enName: String): SkillOpResult {
        if (!runningOps.add(enName)) {
            return SkillOpResult.Failure(
                enName,
                SkillOpError.IN_PROGRESS,
                MyMessageBundle.message("skill.market.error.inProgress"),
            )
        }
        try {
            return removeSkillInternal(project, enName)
        } finally {
            runningOps.remove(enName)
        }
    }

    private fun removeSkillInternal(project: Project, enName: String): SkillOpResult {
        builtinGuard(enName)?.let { return it }
        val root = skillsRoot
            ?: resolveSkillsRoot(project, connect = true)
            ?: return SkillOpResult.Failure(
                enName,
                SkillOpError.NOT_CONNECTED,
                MyMessageBundle.message("skill.market.error.notConnected"),
            )
        return try {
            SkillMarketInstaller.deleteInstalled(project, enName, root)
            SkillMarketStateService.getInstance().remove(enName)
            SkillOpResult.Success(enName, null, null)
        } catch (e: SkillMarketInstaller.SkillMarketInstallException) {
            failureOf(enName, e.kind, e.message)
        } catch (e: Exception) {
            log.warn("Skill marketplace delete failed for '$enName'", e)
            failureOf(enName, SkillOpError.DELETE_FAILED, e.message ?: e.javaClass.simpleName)
        } finally {
            refreshLocalState(project)
        }
    }

    /** "My"-tab deletion hook: drop the registry record so the market shows "Install" again. */
    fun onLocalSkillDeleted(enName: String) {
        SkillMarketStateService.getInstance().remove(enName)
    }

    private fun reconcileRecords(dirs: Set<String>) {
        val records = SkillMarketStateService.getInstance().all()
        for (enName in records.keys) {
            if (enName !in dirs) SkillMarketStateService.getInstance().remove(enName)
        }
    }

    private fun resolveSkillsRoot(project: Project, connect: Boolean): Path? {
        val service = project.getService(AcpClientService::class.java)
        if (connect && !service.isConnected()) service.connect()
        val config = runCatching { service.skillPaths() }.getOrNull()?.config ?: return null
        return Path.of(config).resolve("skills").toAbsolutePath().normalize()
    }

    private fun tagId(name: String): List<String> = tagIds[name]?.let { listOf(it) } ?: emptyList()

    private fun failureOf(enName: String, kind: SkillOpError, detail: String?): SkillOpResult.Failure =
        SkillOpResult.Failure(enName, kind, detail ?: kind.name)

    class SkillMarketClientException(message: String) : Exception(message)
}
