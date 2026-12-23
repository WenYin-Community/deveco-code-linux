package org.deveco.code.skill.market

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Semantics of the per-project migration future: exactly-once get-or-create,
 * marker short-circuit, settled-even-on-failure, bounded fail-open await.
 */
class ProjectSkillMigrationStateTest {

    @Test
    fun `get-or-create runs the migration exactly once under concurrency`() {
        val state = ProjectSkillMigrationState()
        val starts = AtomicInteger()
        val release = CountDownLatch(1)
        val joiners = (1..16).map {
            CompletableFuture.supplyAsync {
                state.migrationFuture { future ->
                    starts.incrementAndGet()
                    Thread {
                        release.await()
                        future.complete(Unit)
                    }.start()
                }
            }
        }
        val futures = joiners.map { it.get(5, TimeUnit.SECONDS) }
        // Every concurrent caller joined the SAME future and the runner started once.
        assertEquals(1, futures.toSet().size)
        assertEquals(1, starts.get())
        // A later caller (e.g. the prompt gate's backstop trigger) joins too.
        assertSame(futures.first(), state.migrationFuture { fail("must not run again") })
        release.countDown()
        futures.forEach { assertEquals(Unit, it.get(5, TimeUnit.SECONDS)) }
    }

    @Test
    fun `a settled failure still counts as settled so the gate releases`() {
        val state = ProjectSkillMigrationState()
        // e.g. a failed pass settles the future without setting the marker.
        state.migrationFuture { it.complete(Unit) }
        assertFalse(state.isMigrated)
        assertTrue(state.isSettled())
        // The next get-or-create joins the settled future instead of re-running.
        assertTrue(state.migrationFuture { fail("must not re-run a settled attempt") }.isDone)
    }

    @Test
    fun `marker short-circuits without running and reports settled`() {
        val state = ProjectSkillMigrationState()
        state.isMigrated = true
        val future = state.migrationFuture { fail("marker must short-circuit") }
        assertTrue(future.isDone)
        assertTrue(state.isSettled())
    }

    @Test
    fun `await times out on a hung migration - the fail-open primitive`() {
        val state = ProjectSkillMigrationState()
        // The runner never settles the future: a wedged migration (hung file IO).
        val hung = state.migrationFuture { }
        try {
            hung.get(50, TimeUnit.MILLISECONDS)
            fail("expected a timeout")
        } catch (expected: TimeoutException) {
            // The prompt gate catches exactly this and releases the conversation.
        }
        assertFalse(state.isSettled())
    }

    @Test
    fun `two state instances are independent - the multi-project shape`() {
        // One state instance per project (project service): each project's
        // migration runs and settles independently against the shared backend.
        val projectA = ProjectSkillMigrationState()
        val projectB = ProjectSkillMigrationState()
        val futureA = projectA.migrationFuture { }
        val futureB = projectB.migrationFuture { it.complete(Unit) }
        assertNotSame(futureA, futureB)
        assertTrue(projectB.isSettled())
        assertFalse(projectA.isSettled())
        // B settling never marks A migrated; A still looks unsettled to its gate.
        assertFalse(projectA.isMigrated)
        assertFalse(projectA.isSettled())
    }

    @Test
    fun `loadState carries the persisted flags and drops runtime state`() {
        val persisted = ProjectSkillMigrationState().apply {
            isMigrated = true
            failureNotified = true
        }
        val reloaded = ProjectSkillMigrationState()
        reloaded.loadState(persisted)
        assertTrue(reloaded.isMigrated)
        assertTrue(reloaded.failureNotified)
        // A migrated project is settled before any future exists.
        assertTrue(reloaded.isSettled())
    }
}
