package org.deveco.code.skill.market

import com.intellij.openapi.diagnostic.Logger
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.TimeUnit

/**
 * Restart silent apply: installs pending packages BEFORE the backend spawns
 * (interface doc §4: pure disk + app-level services, zero network, 2s budget).
 */
internal object SkillMarketStartupApply {
    private val log = Logger.getInstance(SkillMarketStartupApply::class.java)

    /** Applies every valid pending package; returns how many installed. */
    fun applyPendingBeforeSpawn(): Int {
        // Sweep first: stale tmp files, half-committed entries and interrupted
        // swap backups settle BEFORE anything reads the skills directories.
        val roots = SkillMarketPendingStore.knownRoots()
        SkillMarketPendingStore.sweep(
            roots,
            isBusy = { SkillMarketManager.isRunningOp(it) },
            // Orphaned = neither market-managed (record) nor on disk; the disk check
            // closes the CLI-uninstall gap at THIS restart.
            isSkillAlive = { enName ->
                SkillMarketStateService.getInstance().recordOf(enName) != null ||
                    roots.any { Files.isDirectory(it.resolve(enName), LinkOption.NOFOLLOW_LINKS) }
            },
        )
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SkillMarketConfig.APPLY_BUDGET_MS)
        var applied = 0
        for (meta in SkillMarketPendingStore.list()) {
            if (System.nanoTime() > deadline) {
                log.info("Skill market pre-spawn apply hit the budget; remaining packages retry next start")
                break
            }
            if (SkillMarketManager.isRunningOp(meta.enName)) continue
            // No deny-list pre-check here: installPending's guard 4 owns it and
            // deletes the package — a silent continue would strand it.
            val result = SkillMarketManager.installPending(null, meta)
            if (result is SkillOpResult.Success) {
                applied++
                log.info("Skill market pre-spawn applied '${meta.enName}' ${meta.version}")
            }
        }
        return applied
    }
}
