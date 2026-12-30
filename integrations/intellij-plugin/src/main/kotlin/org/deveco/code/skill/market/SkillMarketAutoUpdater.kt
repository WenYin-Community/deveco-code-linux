package org.deveco.code.skill.market

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import org.deveco.code.MyMessageBundle
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Background auto-update chain (design §5): check, download, notify — gated by
 * the toggle on this producer side only (decision P2).
 */
internal object SkillMarketAutoUpdater {
    private const val NOTIFICATION_GROUP = "DevEco Code Notifications"

    private val log = Logger.getInstance(SkillMarketAutoUpdater::class.java)

    /** App-level once-per-session flag; reconnects never re-run the chain (throttle is the backstop). */
    private val once = AtomicBoolean(false)

    /** enNames with an in-flight background download (the market tab hints instead of erroring). */
    private val downloading = java.util.Collections.newSetFromMap(
        java.util.concurrent.ConcurrentHashMap<String, Boolean>(),
    )

    /** Whether a background download is currently running for [enName]. */
    fun isDownloading(enName: String): Boolean = enName in downloading

    /** Called by AcpClientService.connect() on the first successful connect of the session. */
    fun onFirstBackendReady(project: Project) {
        if (!once.compareAndSet(false, true)) return
        ApplicationManager.getApplication().executeOnPooledThread { runChain(project) }
    }

    private fun runChain(project: Project) {
        try {
            // Every early exit below leaves a trace: a silent no-op looks like a dead chain.
            if (SkillMarketStateService.getInstance().all().isEmpty()) {
                log.info("Skill market background check skipped: no market skills installed")
                return
            }
            if (!SkillMarketSettings.getInstance().autoUpdate) {
                log.info("Skill market background check skipped: auto-update disabled")
                return
            }
            if (!SkillMarketPendingStore.shouldCheck()) {
                log.info("Skill market background check throttled (checked within the last 12h)")
                return
            }
            val liveRoot = SkillMarketManager.resolveSkillsRootForUpdater(project) ?: return
            SkillMarketPendingStore.rememberRoot(liveRoot)
            SkillMarketPendingStore.dropStaleRooted(liveRoot)
            SkillMarketManager.refreshBuiltinNames(project)
            SkillMarketPendingStore.saveBuiltinSnapshot(SkillMarketManager.currentBuiltinNames())
            SkillMarketManager.refreshLocalState(project)
            SkillMarketManager.notifyPendingChanged()
            val downloaded = downloadUpdatables(liveRoot)
            log.info("Skill market background check done: ${downloaded.size} package(s) downloaded")
            // The notification re-reads the toggle (P3): a toggle switched off mid-chain stays quiet.
            if (downloaded.isNotEmpty() && SkillMarketSettings.getInstance().autoUpdate) {
                notifyUpdateReady(project, downloaded)
            }
        } catch (e: Exception) {
            log.warn("Skill market background update chain failed", e)
        }
    }

    /**
     * Walks the catalog pages and downloads every updatable skill; records the
     * check only when the market was actually consulted (retries otherwise).
     */
    private fun downloadUpdatables(liveRoot: Path): List<PendingMeta> {
        val downloaded = mutableListOf<PendingMeta>()
        var catalogConsulted = false
        var page = 1
        while (page <= SkillMarketConfig.MAX_PAGES_PER_TAG) {
            val result = try {
                SkillMarketManager.loadCatalog(MarketQuery("", MarketTagFilter.ALL, page))
            } catch (e: Exception) {
                log.warn("Skill market background catalog load failed (page $page)", e)
                break
            }
            catalogConsulted = true
            for (skill in result.skills) {
                downloadIfUpdatable(skill, liveRoot)?.let { downloaded.add(it) }
            }
            if (!result.hasMore) break
            page++
        }
        if (catalogConsulted) SkillMarketPendingStore.markChecked()
        return downloaded
    }

    /**
     * Downloads [skill] into the pending cache when updatable, non-builtin and
     * within the cap; the pre-write recheck drops packages raced by the UI.
     */
    private fun downloadIfUpdatable(skill: MarketSkill, liveRoot: Path): PendingMeta? {
        if (SkillMarketManager.isBuiltinSkill(skill.enName)) return null
        if (skill.latestVersion.isNullOrBlank()) return null
        val record = SkillMarketStateService.getInstance().recordOf(skill.enName) ?: return null
        if (record.version == skill.latestVersion) return null
        if (!SkillMarketManager.tryBeginOp(skill.enName)) return null
        downloading.add(skill.enName)
        try {
            // Inside the try: an illegal name must not skip the finally and leak the op slot.
            val slot = SkillMarketPendingStore.downloadSlot(skill.enName)
            val meta = SkillMarketInstaller.download(
                skill,
                liveRoot,
                slot,
                maxBytes = SkillMarketConfig.AUTO_DOWNLOAD_MAX_BYTES,
            ) ?: return null
            val fresh = SkillMarketStateService.getInstance().recordOf(skill.enName)
            if (fresh == null || fresh.version == meta.version) {
                runCatching { Files.deleteIfExists(slot) }
                return null
            }
            SkillMarketPendingStore.commit(skill.enName, meta)
            SkillMarketManager.notifyPendingChanged()
            log.info("Skill market downloaded '${skill.enName}' ${meta.version} for auto-update")
            return meta
        } catch (e: Exception) {
            log.warn("Skill market background download failed for '${skill.enName}'", e)
            runCatching { Files.deleteIfExists(SkillMarketPendingStore.downloadSlot(skill.enName)) }
                .onFailure { log.warn("Could not clean up the download slot for '${skill.enName}'", it) }
            return null
        } finally {
            downloading.remove(skill.enName)
            SkillMarketManager.endOp(skill.enName)
        }
    }

    /** One aggregated balloon; 【Install】 runs the guards per package (link C of the design). */
    private fun notifyUpdateReady(project: Project, metas: List<PendingMeta>) {
        try {
            val notification = NotificationGroupManager.getInstance()
                .getNotificationGroup(NOTIFICATION_GROUP)
                .createNotification(
                    MyMessageBundle.message("skill.market.update.ready.title"),
                    MyMessageBundle.message("skill.market.update.ready.body", metas.size),
                    NotificationType.INFORMATION,
                )
            notification.addAction(object : AnAction(MyMessageBundle.message("skill.market.update.install")) {
                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

                override fun actionPerformed(e: AnActionEvent) {
                    notification.expire()
                    ApplicationManager.getApplication().executeOnPooledThread {
                        for (meta in metas) {
                            if (project.isDisposed) return@executeOnPooledThread
                            when (val result = SkillMarketManager.installPending(project, meta)) {
                                is SkillOpResult.Success -> Unit

                                is SkillOpResult.Failure ->
                                    // Guard rejections stay silent; a real failure deserves a balloon.
                                    if (result.kind != SkillOpError.SKIPPED) {
                                        log.warn(
                                            "Skill market install-from-notification failed for '${meta.enName}': ${result.message}",
                                        )
                                        showInstallFailed(project, meta, result)
                                    }
                            }
                        }
                    }
                }
            })
            notification.notify(project)
        } catch (e: Exception) {
            log.warn("Skill market update notification failed", e)
        }
    }

    private fun showInstallFailed(project: Project, meta: PendingMeta, failure: SkillOpResult.Failure) {
        runCatching {
            NotificationGroupManager.getInstance()
                .getNotificationGroup(NOTIFICATION_GROUP)
                .createNotification(
                    MyMessageBundle.message("skill.market.update.ready.title"),
                    MyMessageBundle.message("skill.market.update.failed", meta.enName, failure.message),
                    NotificationType.WARNING,
                )
                .notify(project)
        }.onFailure { log.warn("Skill market install-failure notification failed", it) }
    }
}
