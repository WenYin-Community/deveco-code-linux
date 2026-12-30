package org.deveco.code.skill.market

import com.intellij.openapi.diagnostic.Logger
import org.deveco.code.util.opencodeConfigDir
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Restart silent apply: installs pending packages BEFORE the backend spawns
 * (interface doc §4: pure disk + app-level services, zero network, 2s budget —
 * no NEW package starts past the budget; one already in flight still finishes).
 */
internal object SkillMarketStartupApply {
    private val log = Logger.getInstance(SkillMarketStartupApply::class.java)

    /**
     * Sweep once per process: reconnect sweeps race in-flight background
     * downloads; crash leftovers are a process-start concern.
     */
    private val swept = AtomicBoolean(false)

    /** Test seam: re-arms the per-process sweep latch. */
    internal fun resetForTest() {
        swept.set(false)
    }

    /** Test seam: overrides the IDE-derived current skills root. */
    internal var ideSkillsRootForTest: Path? = null

    /**
     * The IDE-side current skills root ([opencodeConfigDir]/skills): the one
     * root that never goes stale across an IDE upgrade, because the IDE derives
     * it from its own system path — no backend, no roots.json involved.
     */
    private fun ideSkillsRoot(): Path = ideSkillsRootForTest ?: opencodeConfigDir.resolve("skills")

    /** Applies every valid pending package; returns how many installed. */
    fun applyPendingBeforeSpawn(): Int {
        // The budget covers the sweep too: a slow cache directory means nothing
        // applies this start, and the remaining packages retry the next one.
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SkillMarketConfig.APPLY_BUDGET_MS)
        if (swept.compareAndSet(false, true)) {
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
        }
        var applied = 0
        // Root reconcile at the only cheap point: a pending recorded against a
        // root that has since been migrated away would install into a dead
        // directory. Two references, both backend-free:
        // - roots.json: the last root a download/install actually ran against;
        // - the IDE-derived current root: survives IDE upgrades (system dir
        //   rename), where BOTH the pending and roots.json predate the move —
        //   rememberedRoot can't see that case, the IDE-derived root can.
        // Residual: a backend that legitimately reports a custom root different
        // from the IDE-derived one would have its pendings dropped here (both
        // derive from the same IDE storage root in practice, so unreachable).
        SkillMarketPendingStore.rememberedRoot()?.let { SkillMarketPendingStore.dropStaleRooted(it) }
        SkillMarketPendingStore.dropStaleRooted(ideSkillsRoot())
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
