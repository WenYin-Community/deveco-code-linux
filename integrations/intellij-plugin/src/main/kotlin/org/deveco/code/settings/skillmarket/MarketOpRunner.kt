package org.deveco.code.settings.skillmarket

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.ui.Messages
import org.deveco.code.MyMessageBundle
import org.deveco.code.skill.market.MarketBusyOp
import org.deveco.code.skill.market.SkillMarketConfig
import org.deveco.code.skill.market.SkillOpError
import org.deveco.code.skill.market.SkillOpResult
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Op dispatch for the market tab: busy tracking, watchdog, completion render.
 * [onOpsChanged] and [onMarketSkillsChanged] run on the EDT; [refreshState] on pooled.
 */
internal class MarketOpRunner(
    private val onOpsChanged: () -> Unit,
    private val onMarketSkillsChanged: () -> Unit,
    private val refreshState: () -> Unit = {},
) {
    private val log = Logger.getInstance(MarketOpRunner::class.java)

    /** The operation in flight per busy skill (drives the busy button labels); EDT-confined. */
    private val inFlight = mutableMapOf<String, MarketBusyOp>()

    fun busyOp(enName: String): MarketBusyOp? = inFlight[enName]

    fun hasOps(): Boolean = inFlight.isNotEmpty()

    /** Dispatches one install/update/delete; callers must be on the EDT. */
    fun run(enName: String, kind: MarketBusyOp, silent: Boolean = false, action: () -> SkillOpResult) {
        inFlight[enName] = kind
        // A render error must never swallow the dispatch (busy state with nothing running).
        runCatching { onOpsChanged() }.onFailure { log.warn("Skill card render failed at op start for '$enName'", it) }
        ApplicationManager.getApplication().executeOnPooledThread { execute(enName, silent, action) }
    }

    private fun execute(enName: String, silent: Boolean, action: () -> SkillOpResult) {
        // Watchdog: a stuck op must never leave the card busy forever; the
        // manager's runningOps guard still rejects duplicate retries.
        val settled = AtomicBoolean(false)
        scheduleWatchdog(enName, silent, settled)
        val result = try {
            action()
        } catch (e: Exception) {
            log.warn("Skill marketplace operation failed for '$enName'", e)
            SkillOpResult.Failure(enName, SkillOpError.IO, e.message ?: e.javaClass.simpleName)
        }
        runCatching { refreshState() }
        if (settled.compareAndSet(
                false,
                true,
            )
        ) {
            renderCompletion(enName, result, silent)
        } else {
            renderLateCompletion(result)
        }
    }

    /** Releases the UI after the op budget; runs off the EDT. */
    private fun scheduleWatchdog(enName: String, silent: Boolean, settled: AtomicBoolean) {
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                TimeUnit.SECONDS.sleep(SkillMarketConfig.OP_TIMEOUT_S)
            } catch (_: InterruptedException) {
            }
            if (settled.compareAndSet(false, true)) {
                log.warn("Skill marketplace operation timed out for '$enName' after ${SkillMarketConfig.OP_TIMEOUT_S}s")
                edtRender {
                    inFlight.remove(enName)
                    onOpsChanged()
                    // A silent (auto-update) op never disturbs the user with a modal.
                    if (!silent) {
                        Messages.showErrorDialog(
                            MyMessageBundle.message("skill.market.error.timeout"),
                            MyMessageBundle.message("skill.market.state.error.title"),
                        )
                    }
                }
            }
        }
    }

    private fun renderCompletion(enName: String, result: SkillOpResult, silent: Boolean) {
        edtRender {
            inFlight.remove(enName)
            onOpsChanged()
            if (result is SkillOpResult.Failure) {
                if (silent) {
                    // Auto-update failures stay quiet; the skill stays updatable.
                    log.warn("Skill marketplace silent op failed for '$enName': ${opFailureText(result)}")
                } else {
                    Messages.showErrorDialog(
                        opFailureText(result),
                        MyMessageBundle.message("skill.market.state.error.title"),
                    )
                }
            } else {
                onMarketSkillsChanged()
            }
        }
    }

    /** The watchdog already freed the UI; a late completion still refreshes statuses. */
    private fun renderLateCompletion(result: SkillOpResult) {
        edtRender {
            onOpsChanged()
            if (result is SkillOpResult.Success) onMarketSkillsChanged()
        }
    }

    /** Pooled→EDT handoff with the modal-Settings ModalityState rule. */
    private fun edtRender(block: () -> Unit) {
        ApplicationManager.getApplication().invokeLater(block, ModalityState.any())
    }

    private fun opFailureText(failure: SkillOpResult.Failure): String = when (failure.kind) {
        SkillOpError.NETWORK -> MyMessageBundle.message("skill.market.error.network")
        SkillOpError.VERIFY_FAILED -> MyMessageBundle.message("skill.market.error.verify")
        SkillOpError.NAME_MISMATCH -> MyMessageBundle.message("skill.market.error.nameMismatch")
        SkillOpError.INVALID_PACKAGE -> MyMessageBundle.message("skill.market.error.invalidPackage", failure.message)
        SkillOpError.NOT_CONNECTED -> MyMessageBundle.message("skill.market.error.notConnected")
        SkillOpError.DUPLICATE_UNMANAGED -> MyMessageBundle.message("skill.market.error.duplicate")
        SkillOpError.BUILTIN_CONFLICT -> MyMessageBundle.message("skill.market.error.builtin", failure.enName)
        SkillOpError.DELETE_FAILED -> MyMessageBundle.message("skill.market.error.delete")
        SkillOpError.IN_PROGRESS -> MyMessageBundle.message("skill.market.error.inProgress")
        SkillOpError.SKIPPED -> MyMessageBundle.message("skill.market.pending.skipped")
        SkillOpError.IO -> MyMessageBundle.message("skill.market.error.io", failure.message)
    }
}
