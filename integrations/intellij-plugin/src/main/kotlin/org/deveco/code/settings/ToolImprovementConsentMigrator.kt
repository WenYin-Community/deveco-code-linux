package org.deveco.code.settings

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import org.deveco.code.util.devecoStorageRoot
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One-time migration of the legacy IDE consent property into the account-scoped
 * improvement consent the backend reads (`state/improvement-consent.json`).
 *
 * The legacy device-level kv key is no longer written: the switch is fully
 * account-scoped now. The host installer records the login-panel checkbox in
 * [CONSENT_KEY]; this migrator force-writes that choice (the login checkbox is an
 * explicit user intent) and retires the property unless the write failed, so a stale
 * value can never survive a restart and reverse a newer settings choice.
 */
object ToolImprovementConsentMigrator {
    private val log = Logger.getInstance(ToolImprovementConsentMigrator::class.java)
    private const val CONSENT_KEY = "deveco.code.data.toolImprovement.enabled"

    // Guards against a duplicate stale submission: if a prior migration timed out but
    // its writer callback has not run yet, a second caller must not re-enqueue the same
    // property (which could land after a newer settings change). See review P1-B.
    private val migrationInFlight = AtomicBoolean(false)

    /**
     * The migration writes the consent file, so it runs off the EDT instead of inside
     * `createToolWindowContent`. Tool window content can be created for several projects
     * within one startup; [migrate] serializes those callers, and its legacy-key check is
     * idempotent, so the second caller finds the key unset and returns without writing.
     */
    @JvmStatic
    fun migrateAsync() {
        ApplicationManager.getApplication().executeOnPooledThread { migrate() }
    }

    @JvmStatic
    @Synchronized
    fun migrate() = migrate(devecoStorageRoot)

    internal fun migrate(root: Path) {
        val props = PropertiesComponent.getInstance()
        val value = props.getValue(CONSENT_KEY) ?: return
        if (!migrationInFlight.compareAndSet(false, true)) return
        val enabled = value == "true"
        // Force-write the login-checkbox choice, serialized latest-wins with settings
        // changes (a later settings toggle still wins). Retire the property only when the
        // choice is durably recorded; on FAILED keep it so the next launch retries. A
        // signed-out choice is persisted as pending and applied on connect.
        val done = CountDownLatch(1)
        ImprovementConsentSync.pushMigrated(enabled, root) { result ->
            if (result != ImprovementConsentSync.PushResult.FAILED) {
                props.unsetValue(CONSENT_KEY)
            }
            migrationInFlight.set(false)
            log.info("Migrated tool improvement consent (enabled=$enabled, result=$result)")
            done.countDown()
        }
        done.await(10, TimeUnit.SECONDS)
    }
}
