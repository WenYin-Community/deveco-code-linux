package org.deveco.code.migration

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import org.deveco.code.util.devecoStorageRoot
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Cross-IDE-version data inheritance (phase 1).
 *
 * The storage root is per IDE version, so a major upgrade (6.1 → 26.0 → 26.1 →
 * 27.x) starts the new version on an empty root: sessions, login and config
 * stay in the old version's directory, invisible. This object performs the
 * missing platform step — on the new version's first run, copy the newest
 * strictly-older version root's user data in before anything opens it.
 *
 * Timing is dictated by one hard invariant: the backend CLI opens the
 * channel-tagged session DB (`data/deveco-stable.db` on the stable release
 * channel) and runs forward schema migrations the moment it spawns.
 * [ensureDone] therefore settles inheritance BEFORE the first spawn:
 *  - trigger: [VersionInheritanceStartup] kicks it off at first project open;
 *  - backstop: `SharedAcpBackend.connectLocked()` calls [ensureDone] before
 *    spawning — whichever path reaches the spawn first is gated.
 *
 * Failure semantics: anything transient (locked source, torn DB, waiter
 * timeout) degrades to "no inheritance this launch" and retries on the next
 * start; a null return means the target state is UNCERTAIN (move-phase failure
 * or another IDE window still settling) and the caller must not spawn yet.
 */
object VersionInheritance {

    private val LOG = com.intellij.openapi.diagnostic.Logger.getInstance("deveco-migration")

    private val futureRef = AtomicReference<CompletableFuture<InheritanceMarker.State?>?>()
    private val attempts = AtomicInteger()

    @Volatile private var abortRequested = false

    /** Kicked off at first project open; never blocks the caller. */
    fun ensureStartedAsync() {
        if (futureRef.get() != null) return
        ApplicationManager.getApplication().executeOnPooledThread { ensureDone() }
    }

    /**
     * Idempotent, blocking entry. The first caller runs the migration inline on
     * its own (background) thread; later callers join the same future. Waiters
     * time out after [WAITER_TIMEOUT_MS], request an abort, wait for the runner
     * to reach a safe state and take the runner's outcome — never a guess: a
     * null return always means "do not spawn the backend yet".
     */
    fun ensureDone(): InheritanceMarker.State? {
        while (true) {
            val mine = CompletableFuture<InheritanceMarker.State?>()
            if (futureRef.compareAndSet(null, mine)) {
                // The abort flag targets the attempt a waiter gave up on; a
                // fresh runner must start clean, else a stale flag would
                // short-circuit runOnce into a false "deferred" and let the
                // gate spawn on an uncertain target.
                abortRequested = false
                attempts.incrementAndGet()
                val result = try {
                    runOnce(
                        devecoStorageRoot,
                        Path.of(PathManager.getSystemPath()),
                    )
                } catch (t: Throwable) {
                    LOG.error("version inheritance run failed; treating target as uncertain", t)
                    null
                }
                mine.complete(result)
                // An uncertain outcome may be retried once in this process (the
                // other IDE window may have finished by then); bounded so a
                // wedged source cannot loop the backstop forever.
                if (result == null && attempts.get() < MAX_ATTEMPTS) {
                    futureRef.compareAndSet(mine, null)
                }
                return result
            }
            val current = futureRef.get() ?: continue
            return try {
                current.get(WAITER_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (e: TimeoutException) {
                // The runner honors the flag between 64KB chunks and before the
                // move phase, so settlement (aborted-clean or completed) follows
                // within one chunk; a hung settle only happens on wedged I/O.
                abortRequested = true
                settleQuietly(current)
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun settleQuietly(future: CompletableFuture<InheritanceMarker.State?>): InheritanceMarker.State? = try {
        future.get(ABORT_SETTLE_MS, TimeUnit.MILLISECONDS)
    } catch (_: Exception) {
        null
    }

    /**
     * Testable core: discovers sources, guards the target, copies and writes
     * the marker. Reads only [systemPath] from the IDE — every other path
     * derives from the arguments.
     */
    internal fun runOnce(targetRoot: Path, systemPath: Path): InheritanceMarker.State? {
        if (abortRequested) return InheritanceMarker.State("deferred")
        val marker = InheritanceMarker(targetRoot.resolve(MARKER_REL))
        marker.read()?.let { return it }

        val currentVersion = versionNameOf(systemPath)
        val vendorRoot = systemPath.parent ?: systemPath
        if (currentVersion == null) {
            // Fail-safe: without a recognizable version dir the strictly-older
            // rule cannot be evaluated, and inheriting blindly could feed a
            // newer-schema DB to this CLI.
            LOG.warn("version inheritance: system path ${systemPath.fileName} is not a DevEcoStudio* dir; skipping")
            val state = InheritanceMarker.State("noop")
            marker.write(state)
            return state
        }

        val lease = try {
            FlockKit.acquire(
                targetRoot.resolve("state/locks"),
                LOCK_KEY,
                staleMs = 60_000,
                timeoutMs = FLOCK_TIMEOUT_MS,
            )
        } catch (_: FlockKit.LockTimeoutException) {
            // Another IDE window of THIS version is still settling; spawning
            // now could race its move phase.
            LOG.warn("version inheritance: another IDE window is still settling; failing this connection attempt")
            return null
        }
        try {
            // Re-check under the lock: the other window may have just finished.
            marker.read()?.let { return it }
            val selection = InheritanceSources(vendorRoot, currentVersion).select()
            if (!selection.hasCandidate) {
                val state = InheritanceMarker.State("noop", toVersion = currentVersion)
                marker.write(state)
                return state
            }
            // Target guard — session presence, not file presence: a DB created
            // but never used does not block inheritance, and kv.json-style
            // plugin state written by early startup does not count either.
            if (!selection.loginOnly && SessionDataProbe().hasSessions(targetRoot.resolve("data"))) {
                val state = InheritanceMarker.State("skipped-nonempty", toVersion = currentVersion)
                marker.write(state)
                LOG.info(
                    "version inheritance: target already carries sessions; skipping " +
                        "(candidates=${selection.allCandidates.joinToString { it.version }})",
                )
                return state
            }

            val winner = selection.winner ?: return InheritanceMarker.State("noop", toVersion = currentVersion)
            val copier = InheritanceCopier(
                sourceRoot = winner.storageRoot,
                targetRoot = targetRoot,
                // Login-only fallback inherits auth/config/state only — never a
                // session DB (the source root has none worth taking).
                sourceDbFile = winner.dbFile.takeIf { !selection.loginOnly },
                expectSessions = winner.sessions,
                loginOnly = selection.loginOnly,
                abortCheck = { abortRequested },
                deadlineMs = System.currentTimeMillis() + COPY_DEADLINE_MS,
            )
            try {
                copier.run()
            } catch (e: InheritanceCopier.CopyFailedException) {
                return when (e.phase) {
                    // Copy/validate failures leave the target untouched —
                    // transient (locked source, torn DB, aborted), retry next
                    // launch. Deliberately NO marker.
                    InheritanceCopier.CopyFailedException.Phase.COPY,
                    InheritanceCopier.CopyFailedException.Phase.VALIDATE,
                    -> {
                        LOG.warn("version inheritance deferred: ${e.message}")
                        InheritanceMarker.State("deferred", fromVersion = winner.version, toVersion = currentVersion)
                    }

                    // Mid-move: the target may be partially populated; the
                    // caller must not spawn on it this attempt.
                    InheritanceCopier.CopyFailedException.Phase.MOVE -> {
                        LOG.error("version inheritance failed during move; target uncertain", e)
                        null
                    }
                }
            }

            val state = InheritanceMarker.State(
                status = "migrated",
                fromVersion = winner.version,
                toVersion = currentVersion,
                sourceRoot = winner.storageRoot.toString(),
                sessions = winner.sessions,
                loginOnly = selection.loginOnly,
            )
            marker.write(state)
            LOG.info(
                "version inheritance: migrated ${winner.sessions} sessions from DevEcoStudio${winner.version} " +
                    "(db=${InheritanceCopier.TARGET_DB}, loginOnly=${selection.loginOnly}, " +
                    "runnersUp=${selection.runnersUp.joinToString { it.version }})",
            )
            return state
        } finally {
            lease.close()
        }
    }

    internal fun versionNameOf(systemPath: Path): String? {
        val name = systemPath.fileName?.toString() ?: return null
        if (name == "Huawei") return null
        return name.removePrefix("DevEcoStudio").takeIf { it != name && it.isNotEmpty() }
    }

    private const val MARKER_REL = "state/ide-version-inheritance.json"
    private const val LOCK_KEY = "version-inheritance"
    private const val WAITER_TIMEOUT_MS = 60_000L
    private const val ABORT_SETTLE_MS = 10_000L
    private const val FLOCK_TIMEOUT_MS = 75_000L
    private const val COPY_DEADLINE_MS = 60_000L
    private const val MAX_ATTEMPTS = 2
}

/** Triggers inheritance settlement at first project open, off the caller thread. */
class VersionInheritanceStartup : ProjectActivity {
    override suspend fun execute(project: Project) {
        VersionInheritance.ensureStartedAsync()
    }
}
