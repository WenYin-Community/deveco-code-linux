package org.deveco.code.skill.market

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import org.deveco.code.MyMessageBundle
import org.deveco.code.acp.AcpClientService
import org.deveco.code.acp.DevEcoHttpApi
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.time.OffsetDateTime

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

    /** Test seam: overrides the skillEntries lookup used by [refreshBuiltinNames]. */
    internal var skillEntriesForTest: ((Project?) -> List<DevEcoHttpApi.SkillEntry>)? = null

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

    /**
     * Re-fetches the built-in deny-list and re-runs the guard; the snapshot may
     * predate a reconnect (an empty deny-list would let installs hit built-ins).
     */
    internal fun builtinGuardAfterReconnect(project: Project?, enName: String): SkillOpResult.Failure? {
        refreshBuiltinNames(project)
        return builtinGuard(enName)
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
        }.ifEmpty { throw SkillMarketTagUnavailableException("No marketplace tags available") }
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
            refreshBuiltinNames(project)
            val root = resolveSkillsRoot(project, connect = false)
            if (root == null) return
            skillsRoot = root
            val names = mutableSetOf<String>()
            if (Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
                Files.list(root).use { stream ->
                    stream.filter {
                        Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS)
                    }.forEach {
                        val name = it.fileName.toString()
                        // Dot entries are swap backups/keepsakes, not installed skills.
                        if (!name.startsWith(".")) names.add(name)
                    }
                }
            }
            installedDirs = names
            reconcileRecords(names)
        } catch (e: Exception) {
            log.warn("Skill market local-state refresh failed; keeping the last snapshot", e)
        }
    }

    /**
     * Re-fetches the CLI-managed builtin deny-list; a failed fetch keeps the last
     * snapshot (overwriting with an empty list would let same-name installs through).
     */
    internal fun refreshBuiltinNames(project: Project?) {
        val entries = runCatching { skillEntriesForTest?.invoke(project) }.getOrNull()
            ?: project?.let { p ->
                runCatching { p.getService(AcpClientService::class.java).skillEntries() }.getOrNull()
            }
            ?: return
        builtinNames = entries
            .filter { it.bundled || it.scope == DevEcoHttpApi.SkillScope.BUILTIN }
            .map { it.name }
            .toSet()
        // Self-heal: a market skill the CLI later bundled is shadowed anyway; clear its record/pending.
        runCatching {
            for (enName in builtinNames) {
                if (stateService().recordOf(enName) != null) stateService().remove(enName)
                SkillMarketPendingStore.remove(enName)
            }
        }.onFailure { log.debug("Skill market builtin self-heal skipped", it) }
    }

    /** In-flight install/delete guard shared by every UI path AND the background chain; released in finally. */
    private val runningOps: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Op-guard accessors for the auto-update chain (it must serialize with UI ops per skill). */
    internal fun tryBeginOp(enName: String): Boolean = runningOps.add(enName)

    internal fun endOp(enName: String) {
        runningOps.remove(enName)
    }

    /** Whether an install/update/delete is in flight for [enName] (any path). */
    internal fun isRunningOp(enName: String): Boolean = enName in runningOps

    /** The current deny-list snapshot (persisted by the background chain for the pre-spawn apply). */
    internal fun currentBuiltinNames(): Set<String> = activeBuiltinNames()

    /** Broadcasts a market-state change (pending written/consumed) to the open market tab. */
    internal fun notifyPendingChanged() {
        runCatching {
            ApplicationManager.getApplication().messageBus
                .syncPublisher(SKILL_MARKET_TOPIC).onMarketStateChanged()
        }.onFailure { log.warn("Skill market change broadcast failed", it) }
    }

    /** Resolves the live skills root without connecting; null when the backend is not up. */
    internal fun resolveSkillsRootForUpdater(project: Project): Path? = resolveSkillsRoot(project, connect = false)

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
        // The connection just succeeded: the deny-list may be an empty pre-connect snapshot.
        builtinGuardAfterReconnect(project, skill.enName)?.let { return it }
        val recorded = stateService().recordOf(skill.enName) != null
        // Unregistered same-name directories were confirmed with the user in the UI.
        val replace = recorded || Files.isDirectory(root.resolve(skill.enName), LinkOption.NOFOLLOW_LINKS)
        tryInstallFromCache(skill, root, replace)?.let { return it }
        return installFresh(project, skill, root, replace)
    }

    /**
     * P5: a valid pending package at the market's CURRENT version installs without
     * re-downloading; anything else falls through to a fresh download.
     */
    private fun tryInstallFromCache(skill: MarketSkill, root: Path, replace: Boolean): SkillOpResult? {
        val cached = SkillMarketPendingStore.readMeta(skill.enName) ?: return null
        if (cached.version != (skill.latestVersion ?: "") || !SkillMarketPendingStore.verify(cached)) {
            // A corrupt cache must not fail the user's click — clear it, re-download.
            if (!SkillMarketPendingStore.verify(cached)) SkillMarketPendingStore.remove(skill.enName)
            return null
        }
        return try {
            val installed = SkillMarketInstaller.installFromPackage(
                cached,
                SkillMarketPendingStore.zipPath(skill.enName),
                root,
                replace,
            )
            stateService().record(skill.enName, installed.version, cached.sha256)
            SkillMarketPendingStore.remove(skill.enName)
            SkillMarketInstaller.refreshBackends()
            notifyPendingChanged()
            SkillOpResult.Success(skill.enName, installed.version, installed.skillDir.toString())
        } catch (e: Exception) {
            log.warn("Skill marketplace cached package unusable for '${skill.enName}', re-downloading", e)
            SkillMarketPendingStore.remove(skill.enName)
            null
        }
    }

    /** Manual path: download into a temp package, install, refresh the backend. */
    private fun installFresh(project: Project, skill: MarketSkill, root: Path, replace: Boolean): SkillOpResult {
        val temp = Files.createTempFile("deveco-skill-market-", ".zip")
        try {
            // No size cap on the manual path, so null is unreachable; degrade quietly anyway.
            val meta = SkillMarketInstaller.download(skill, root, temp)
                ?: return SkillOpResult.Failure(skill.enName, SkillOpError.SKIPPED, "Download skipped")
            // A manual install supersedes any cached pending BEFORE it starts: a crash
            // between the install and the record write must not leave an older package
            // to roll back to at the next restart (guard 3b only covers the window
            // AFTER the record write). Losing an older package is harmless — the
            // background chain re-downloads when the record still differs. STRICT:
            // if the old package cannot be removed, abort the install rather than
            // keep the rollback risk (a locked file surfaces as a clear IO error).
            SkillMarketPendingStore.removeStrict(skill.enName)
            val installed = SkillMarketInstaller.installFromPackage(meta, temp, root, replace)
            stateService().record(skill.enName, installed.version, meta.sha256)
            SkillMarketInstaller.refreshBackends()
            // Also drop a package a background download may have committed meanwhile.
            SkillMarketPendingStore.remove(skill.enName)
            return SkillOpResult.Success(skill.enName, installed.version, installed.skillDir.toString())
        } catch (e: SkillMarketInstaller.SkillMarketInstallException) {
            return failureOf(skill.enName, e.kind, e.message)
        } catch (e: Exception) {
            log.warn("Skill marketplace install failed for '${skill.enName}'", e)
            return failureOf(skill.enName, SkillOpError.IO, e.message ?: e.javaClass.simpleName)
        } finally {
            runCatching { Files.deleteIfExists(temp) }
                .onFailure { log.warn("Could not clean up the downloaded temp package", it) }
            refreshLocalState(project)
        }
    }

    /**
     * Consumes one pending package (shared by the notification click, the market
     * tab and the pre-spawn apply); guards run here — the single checkpoint.
     */
    fun installPending(project: Project?, meta: PendingMeta): SkillOpResult {
        if (!runningOps.add(meta.enName)) {
            return SkillOpResult.Failure(
                meta.enName,
                SkillOpError.IN_PROGRESS,
                MyMessageBundle.message("skill.market.error.inProgress"),
            )
        }
        try {
            val root = if (project != null) {
                skillsRoot ?: resolveSkillsRoot(project, connect = false) ?: Path.of(meta.skillsRoot)
            } else {
                Path.of(meta.skillsRoot)
            }
            pendingGuardRejection(meta, root, project)?.let { return it }
            if (!SkillMarketPendingStore.verify(meta)) {
                // Corrupt on disk: retrying is pointless, the next download cycle refetches.
                SkillMarketPendingStore.remove(meta.enName)
                notifyPendingChanged()
                return SkillOpResult.Failure(
                    meta.enName,
                    SkillOpError.VERIFY_FAILED,
                    MyMessageBundle.message("skill.market.error.verify"),
                )
            }
            val installed = SkillMarketInstaller.installFromPackage(
                meta,
                SkillMarketPendingStore.zipPath(meta.enName),
                root,
                replace = true,
            )
            stateService().record(meta.enName, installed.version, meta.sha256)
            SkillMarketPendingStore.remove(meta.enName)
            if (project != null) SkillMarketInstaller.refreshBackends()
            notifyPendingChanged()
            return SkillOpResult.Success(meta.enName, installed.version, installed.skillDir.toString())
        } catch (e: SkillMarketInstaller.SkillMarketInstallException) {
            // Non-guard failure: keep the package, retry at the next window.
            return failureOf(meta.enName, e.kind, e.message)
        } catch (e: Exception) {
            log.warn("Skill marketplace pending install failed for '${meta.enName}'", e)
            return failureOf(meta.enName, SkillOpError.IO, e.message ?: e.javaClass.simpleName)
        } finally {
            if (project != null) refreshLocalState(project)
            runningOps.remove(meta.enName)
        }
    }

    /** The three (plus deny-list) guards; a rejection deletes the package (state table). */
    private fun pendingGuardRejection(meta: PendingMeta, root: Path, project: Project?): SkillOpResult? {
        val record = stateService().recordOf(meta.enName)
            ?: return skipped(meta, "the skill is no longer installed")
        // Guard 2: covers manual deletes outside the IDE.
        if (!Files.isDirectory(root.resolve(meta.enName), LinkOption.NOFOLLOW_LINKS)) {
            return skipped(meta, "the skill directory is gone")
        }
        // Guard 3: ≠, not ordering — a server-side rollback must propagate through this channel.
        if (record.version == meta.version) {
            return skipped(meta, "already at the package version")
        }
        // Guard 3b: a pending downloaded BEFORE the current install is a superseded
        // leftover (crash window or failed cleanup after a manual update) — installing
        // it would roll the skill back. A pending downloaded after the install is
        // the normal channel and still propagates (e.g. a server-side rollback).
        if (installedAfterDownloaded(record, meta)) {
            return skipped(meta, "a newer version was installed after this package was downloaded")
        }
        // Guard 4: the pre-spawn path has no backend, so the offline snapshot decides.
        val denyList = if (project != null) activeBuiltinNames() else SkillMarketPendingStore.builtinSnapshot()
        if (meta.enName in denyList) {
            return skipped(meta, "the skill became a CLI-managed built-in")
        }
        return null
    }

    /** Guard rejection: no install, delete the package (SKIPPED failures stay silent in every consumer). */
    private fun skipped(meta: PendingMeta, reason: String): SkillOpResult {
        SkillMarketPendingStore.remove(meta.enName)
        notifyPendingChanged()
        log.info("Skill market pending '${meta.enName}' skipped: $reason")
        return SkillOpResult.Failure(meta.enName, SkillOpError.SKIPPED, reason)
    }

    /** True when the install postdates the pending download; unparsable stamps never reject. */
    private fun installedAfterDownloaded(record: InstalledSkillRecord, meta: PendingMeta): Boolean = runCatching {
        OffsetDateTime.parse(record.installedAt).isAfter(OffsetDateTime.parse(meta.downloadedAt))
    }.getOrDefault(false)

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
        // The root resolution may have reconnected: re-guard against a stale deny-list.
        builtinGuardAfterReconnect(project, enName)?.let { return it }
        return try {
            SkillMarketInstaller.deleteInstalled(project, enName, root)
            SkillMarketStateService.getInstance().remove(enName)
            // An uninstall must not leave a downloaded package or a rollback keepsake behind.
            SkillMarketPendingStore.remove(enName)
            SkillMarketPendingStore.removeRollback(enName)
            notifyPendingChanged()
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
        SkillMarketPendingStore.remove(enName)
        SkillMarketPendingStore.removeRollback(enName)
        // Same bus invariant as every other pending mutation (an open tab refreshes from it).
        notifyPendingChanged()
    }

    private fun reconcileRecords(dirs: Set<String>) {
        val records = SkillMarketStateService.getInstance().all()
        for (enName in records.keys) {
            // An in-flight install/rename window must not read as "uninstalled".
            if (isRunningOp(enName)) continue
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

    /** Raised when the marketplace tags are reachable but HMOS/DevEco are missing. */
    class SkillMarketTagUnavailableException(message: String) : Exception(message)

    class SkillMarketClientException(message: String) : Exception(message)
}
